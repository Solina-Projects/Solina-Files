//! Read-only split APK container inventory and device selection. No APK
//! installation, signature verification, or rewriting is performed here.
use crate::copy::stamp;
use std::collections::{HashMap, HashSet};
use std::fs::{File, OpenOptions};
use std::io::{self, Read, Seek, SeekFrom};
use std::os::unix::fs::OpenOptionsExt;
use std::path::Path;
use zip::{CompressionMethod, ZipArchive};
const MAX_ENTRIES: usize = 50_000;
const MAX_CENTRAL: u64 = 16 * 1024 * 1024;
const MAX_OUTPUT: usize = 16 * 1024 * 1024;
const MAX_NAME: usize = 4096;
const MAX_JSON: usize = 1024 * 1024;
const MAX_MANIFEST: usize = 8 * 1024 * 1024;
type Result<T> = io::Result<T>;
fn invalid() -> io::Error {
    io::ErrorKind::InvalidData.into()
}
fn require(b: bool) -> Result<()> {
    if b {
        Ok(())
    } else {
        Err(invalid())
    }
}

fn count(reader: &mut (impl Read + Seek)) -> Result<usize> {
    let len = reader.seek(SeekFrom::End(0))?;
    let tail_len = len.min(65557) as usize;
    reader.seek(SeekFrom::End(-(tail_len as i64)))?;
    let mut tail = vec![0; tail_len];
    reader.read_exact(&mut tail)?;
    let positions = tail
        .windows(4)
        .enumerate()
        .filter(|(p, s)| *s == b"PK\x05\x06" && tail_len - *p >= 22)
        .filter(|(p, _)| {
            *p + 22 + u16::from_le_bytes(tail[*p + 20..*p + 22].try_into().unwrap()) as usize
                == tail_len
        })
        .map(|(p, _)| p)
        .collect::<Vec<_>>();
    require(positions.len() == 1)?;
    let p = positions[0];
    let e = &tail[p..];
    let u16at = |i| u16::from_le_bytes(e[i..i + 2].try_into().unwrap());
    let u32at = |i| u32::from_le_bytes(e[i..i + 4].try_into().unwrap()) as u64;
    let n = u16at(10) as usize;
    let bytes = u32at(12);
    let start = u32at(16);
    require(
        u16at(4) == 0
            && u16at(6) == 0
            && u16at(8) as usize == n
            && n <= MAX_ENTRIES
            && bytes <= MAX_CENTRAL
            && start.checked_add(bytes) == Some(len - tail_len as u64 + p as u64),
    )?;
    reader.rewind()?;
    Ok(n)
}
fn archive<R: Read + Seek>(mut r: R) -> Result<ZipArchive<R>> {
    let n = count(&mut r)?;
    let z = ZipArchive::new(r).map_err(|_| invalid())?;
    require(z.len() == n)?;
    Ok(z)
}
fn name<'a>(f: &'a zip::read::ZipFile<'_, impl Read>) -> Result<&'a str> {
    let raw = std::str::from_utf8(f.name_raw()).map_err(|_| invalid())?;
    require(raw == f.name() && raw.len() <= MAX_NAME && !raw.contains('\0'))?;
    Ok(raw)
}
fn suffix(name: &str, s: &str) -> bool {
    name.get(name.len().saturating_sub(s.len())..)
        .is_some_and(|x| x.eq_ignore_ascii_case(s))
}
fn safe_entry(name: &str) -> bool {
    !name.is_empty()
        && !name.contains(['\\', '\0', '\r', '\n'])
        && name
            .split('/')
            .all(|c| !c.is_empty() && c != "." && c != "..")
}
const ABIS: &[&str] = &[
    "arm64_v8a",
    "armeabi_v7a",
    "armeabi",
    "x86_64",
    "x86",
    "mips64",
    "mips",
];
fn density(s: &str) -> Option<i64> {
    Some(match s {
        "ldpi" => 120,
        "mdpi" => 160,
        "tvdpi" => 213,
        "hdpi" => 240,
        "xhdpi" => 320,
        "xxhdpi" => 480,
        "xxxhdpi" => 640,
        _ => return None,
    })
}
#[derive(Clone, Debug, PartialEq, Eq)]
struct Kind {
    tag: u8,
    value: String,
}
fn classify(entry: &str) -> Option<Kind> {
    let file = entry.rsplit('/').next()?;
    if !file.is_ascii() {
        return None;
    }
    let n = file.strip_suffix(".apk").unwrap_or(file);
    let n = n.strip_suffix(".APK").unwrap_or(n);
    let result = |tag, value: &str| {
        Some(Kind {
            tag,
            value: value.to_owned(),
        })
    };
    if matches!(n, "base" | "base-master") {
        return result(0, "");
    }
    let cfg = n.strip_prefix("split_").unwrap_or(n);
    let cfg = cfg
        .strip_prefix("config.")
        .or_else(|| cfg.strip_prefix("base-"));
    let Some(c) = cfg else {
        return if n.contains("config.") || n.starts_with("split_") {
            result(4, n)
        } else {
            result(0, "")
        };
    };
    if ABIS.contains(&c) {
        return result(1, c);
    }
    if density(c).is_some() {
        return result(2, c);
    }
    if (2..=3).contains(&c.len()) && c.bytes().all(|b| b.is_ascii_alphabetic()) {
        return result(3, &c.to_ascii_lowercase());
    }
    if let Some((a, b)) = c.split_once('_') {
        if (2..=3).contains(&a.len())
            && a.bytes().all(|b| b.is_ascii_lowercase())
            && (2..=4).contains(&b.len())
            && b.bytes().all(|b| b.is_ascii_alphabetic())
        {
            return result(3, a);
        }
    }
    result(4, c)
}
fn data(f: &mut zip::read::ZipFile<'_, impl Read>, limit: usize) -> Result<Vec<u8>> {
    require(f.size() <= limit as u64 && !f.encrypted())?;
    let mut bytes = Vec::with_capacity(f.size() as usize);
    f.take(limit as u64 + 1).read_to_end(&mut bytes)?;
    require(bytes.len() as u64 == f.size() && crc32fast::hash(&bytes) == f.crc32())?;
    Ok(bytes)
}
fn add(out: &mut Vec<u8>, b: &[u8]) -> Result<()> {
    require(b.len() <= MAX_OUTPUT.saturating_sub(out.len()))?;
    out.extend_from_slice(b);
    Ok(())
}
fn text(out: &mut Vec<u8>, s: &str) -> Result<()> {
    add(out, &(s.len() as u32).to_be_bytes())?;
    add(out, s.as_bytes())
}
fn inventory<R: Read + Seek>(mut zip: ZipArchive<R>) -> Result<Vec<u8>> {
    let mut seen = HashSet::with_capacity(zip.len());
    let mut apks = Vec::new();
    let mut obbs = Vec::new();
    let mut manifest = None;
    let mut budget = 0usize;
    for i in 0..zip.len() {
        let mut f = zip.by_index(i).map_err(|_| invalid())?;
        let n = name(&f)?.to_owned();
        budget = budget.checked_add(n.len()).ok_or_else(invalid)?;
        require(budget <= MAX_OUTPUT && seen.insert(n.clone()))?;
        if f.is_dir() {
            continue;
        }
        if suffix(&n, ".apk") {
            require(safe_entry(&n) && !f.encrypted() && f.size() <= i64::MAX as u64)?;
            let kind = classify(&n).ok_or_else(invalid)?;
            apks.push((n, f.size(), kind));
        } else if suffix(&n, ".obb") {
            require(safe_entry(&n) && !f.encrypted())?;
            obbs.push(n);
        } else if n == "manifest.json" {
            manifest = Some(data(&mut f, MAX_JSON)?);
        }
    }
    if apks.len() == 1 && apks[0].2.tag != 0 {
        apks[0].2 = Kind {
            tag: 0,
            value: String::new(),
        };
    }
    let mut out = b"APB1".to_vec();
    add(&mut out, &(apks.len() as u32).to_be_bytes())?;
    for (n, size, k) in apks {
        text(&mut out, &n)?;
        add(&mut out, &size.to_be_bytes())?;
        add(&mut out, &[k.tag])?;
        text(&mut out, &k.value)?;
    }
    add(&mut out, &(obbs.len() as u32).to_be_bytes())?;
    for n in obbs {
        text(&mut out, &n)?;
    }
    if let Some(m) = manifest {
        add(&mut out, &(m.len() as i32).to_be_bytes())?;
        add(&mut out, &m)?;
    } else {
        add(&mut out, &(-1i32).to_be_bytes())?;
    }
    Ok(out)
}
// Bounded seekable view for STORED nested APKs. No large APK allocation and
// no seek outside the entry's contiguous data region.
struct Window<'a> {
    file: &'a mut File,
    start: u64,
    len: u64,
    pos: u64,
}
impl Read for Window<'_> {
    fn read(&mut self, b: &mut [u8]) -> Result<usize> {
        let want = (self.len - self.pos).min(b.len() as u64) as usize;
        if want == 0 {
            return Ok(0);
        }
        self.file.seek(SeekFrom::Start(
            self.start.checked_add(self.pos).ok_or_else(invalid)?,
        ))?;
        let n = self.file.read(&mut b[..want])?;
        self.pos += n as u64;
        Ok(n)
    }
}
impl Seek for Window<'_> {
    fn seek(&mut self, p: SeekFrom) -> Result<u64> {
        let n = match p {
            SeekFrom::Start(n) => n as i128,
            SeekFrom::End(n) => self.len as i128 + n as i128,
            SeekFrom::Current(n) => self.pos as i128 + n as i128,
        };
        require(n >= 0 && n <= self.len as i128)?;
        self.pos = n as u64;
        Ok(self.pos)
    }
}
fn manifest<R: Read + Seek>(mut zip: ZipArchive<R>) -> Result<Vec<u8>> {
    let mut chosen = None;
    for i in 0..zip.len() {
        let f = zip.by_index(i).map_err(|_| invalid())?;
        if name(&f)? == "AndroidManifest.xml" {
            require(!f.is_dir() && !f.encrypted() && chosen.is_none())?;
            chosen = Some(i);
        }
    }
    let mut f = zip
        .by_index(chosen.ok_or_else(invalid)?)
        .map_err(|_| invalid())?;
    data(&mut f, MAX_MANIFEST)
}
fn base_manifest(file: &mut File, entry: &str) -> Result<Vec<u8>> {
    require(safe_entry(entry))?;
    let (start, len, compressed) = {
        let mut z = archive(&mut *file)?;
        let mut found = None;
        for i in 0..z.len() {
            let f = z.by_index(i).map_err(|_| invalid())?;
            if name(&f)? == entry {
                require(found.is_none() && !f.is_dir() && !f.encrypted())?;
                found = Some((
                    f.data_start(),
                    f.size(),
                    f.compression() != CompressionMethod::Stored || f.compressed_size() != f.size(),
                ));
            }
        }
        found.ok_or_else(invalid)?
    };
    require(
        start
            .checked_add(len)
            .is_some_and(|n| n <= file.metadata().map(|m| m.len()).unwrap_or(0))
            && !compressed,
    )?;
    manifest(archive(Window {
        file,
        start,
        len,
        pos: 0,
    })?)
}
pub fn read(path: &Path, entry: Option<&str>) -> Result<Vec<u8>> {
    let before = std::fs::symlink_metadata(path)?;
    require(before.is_file())?;
    let mut file = OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
        .open(path)?;
    require(stamp(&file.metadata()?) == stamp(&before))?;
    let data = if let Some(entry) = entry {
        base_manifest(&mut file, entry)?
    } else {
        inventory(archive(&mut file)?)?
    };
    require(
        stamp(&file.metadata()?) == stamp(&before)
            && stamp(&std::fs::symlink_metadata(path)?) == stamp(&before),
    )?;
    Ok(data)
}

struct Reader<'a>(&'a [u8]);
impl<'a> Reader<'a> {
    fn take(&mut self, n: usize) -> Option<&'a [u8]> {
        let (a, b) = self.0.split_at_checked(n)?;
        self.0 = b;
        Some(a)
    }
    fn count(&mut self, max: usize) -> Option<usize> {
        let n = u32::from_be_bytes(self.take(4)?.try_into().ok()?) as usize;
        (n <= max).then_some(n)
    }
    fn text(&mut self) -> Option<&'a str> {
        let n = self.count(MAX_NAME)?;
        let s = std::str::from_utf8(self.take(n)?).ok()?;
        s.is_ascii().then_some(s)
    }
}
fn choose(kinds: &[(u8, &str)], abis: &[&str], dpi: i64, languages: &[&str]) -> Option<Vec<u32>> {
    if !(1..=100_000).contains(&dpi) {
        return None;
    }
    let mut abi_indices = HashMap::new();
    let mut best_density = None;
    let wanted: HashSet<String> = languages
        .iter()
        .map(|s| {
            s.to_ascii_lowercase()
                .split(['-', '_'])
                .next()
                .unwrap_or("")
                .to_owned()
        })
        .collect();
    let mut lang_match = false;
    for (i, (tag, v)) in kinds.iter().enumerate() {
        match tag {
            0 | 4 => {}
            1 => {
                abi_indices.entry(*v).or_insert(i);
            }
            2 => {
                let d = density(v)?;
                let score = if d >= dpi { d - dpi } else { 10_000 + dpi - d };
                if best_density.is_none_or(|(s, _)| score < s) {
                    best_density = Some((score, i));
                }
            }
            3 => {
                lang_match |= wanted.contains(*v);
            }
            _ => return None,
        }
    }
    let best_abi = abis
        .iter()
        .find_map(|s| abi_indices.get(s.replace('-', "_").as_str()).copied());
    let mut out = Vec::new();
    for (i, (tag, v)) in kinds.iter().enumerate() {
        if matches!(tag, 0 | 4)
            || best_abi == Some(i)
            || best_density.is_some_and(|(_, n)| n == i)
            || *tag == 3
                && (if lang_match {
                    wanted.contains(*v)
                } else {
                    *v == "en"
                })
        {
            out.push(i as u32);
        }
    }
    Some(out)
}
pub(crate) fn select(packet: &[u8]) -> Option<Vec<u8>> {
    if packet.len() > MAX_OUTPUT {
        return None;
    }
    let mut r = Reader(packet);
    let n = r.count(MAX_ENTRIES)?;
    let mut kinds = Vec::with_capacity(n);
    for _ in 0..n {
        kinds.push((r.take(1)?[0], r.text()?));
    }
    let dpi = i32::from_be_bytes(r.take(4)?.try_into().ok()?) as i64;
    let mut abis = Vec::new();
    let mut langs = Vec::new();
    for _ in 0..r.count(512)? {
        abis.push(r.text()?);
    }
    for _ in 0..r.count(512)? {
        langs.push(r.text()?);
    }
    if !r.0.is_empty() {
        return None;
    }
    let picked = choose(&kinds, &abis, dpi, &langs)?;
    let mut out = (picked.len() as u32).to_be_bytes().to_vec();
    for i in picked {
        out.extend_from_slice(&i.to_be_bytes());
    }
    Some(out)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::{Cursor, Write};
    use zip::write::SimpleFileOptions;
    fn zipped(entries: &[(&str, &[u8])]) -> Vec<u8> {
        let mut z = zip::ZipWriter::new(Cursor::new(Vec::new()));
        for (n, b) in entries {
            z.start_file(
                *n,
                SimpleFileOptions::default().compression_method(CompressionMethod::Stored),
            )
            .unwrap();
            z.write_all(b).unwrap();
        }
        z.finish().unwrap().into_inner()
    }
    #[test]
    fn inventory_and_stored_inner_manifest() {
        let inner = zipped(&[("AndroidManifest.xml", b"manifest")]);
        let outer = zipped(&[
            ("base.apk", &inner),
            ("split_config.arm64_v8a.apk", b"abi"),
            ("Android/obb/app/main.obb", b"obb"),
            ("manifest.json", b"{\"package_name\":\"test\"}"),
        ]);
        let p = std::env::temp_dir().join(format!("solina-bundle-{}.zip", std::process::id()));
        std::fs::write(&p, &outer).unwrap();
        assert!(read(&p, None).unwrap().starts_with(b"APB1"));
        assert_eq!(read(&p, Some("base.apk")).unwrap(), b"manifest");
        assert!(read(&p, Some("../base.apk")).is_err());
        std::fs::remove_file(p).unwrap();
    }
    #[test]
    fn classification_and_selection() {
        for (n, tag, v) in [
            ("base.apk", 0, ""),
            ("split_config.arm64_v8a.apk", 1, "arm64_v8a"),
            ("base-xxhdpi.apk", 2, "xxhdpi"),
            ("config.fa_IR.apk", 3, "fa"),
            ("split_extra.apk", 4, "split_extra"),
        ] {
            assert_eq!(
                classify(n),
                Some(Kind {
                    tag,
                    value: v.into()
                })
            );
        }
        let k = [
            (0, ""),
            (1, "x86"),
            (1, "arm64_v8a"),
            (2, "hdpi"),
            (2, "xxhdpi"),
            (3, "fa"),
            (3, "en"),
            (4, "extra"),
        ];
        assert_eq!(
            choose(&k, &["arm64-v8a", "x86"], 320, &["fa-IR"]),
            Some(vec![0, 2, 4, 5, 7])
        );
        assert_eq!(
            choose(&k, &["x86"], 480, &["sv"]),
            Some(vec![0, 1, 4, 6, 7])
        );
        assert!(choose(&[(2, "unknown")], &[], 320, &[]).is_none());
    }
    #[test]
    fn malformed_archive_rejected() {
        let p = std::env::temp_dir().join(format!("solina-bundle-bad-{}.zip", std::process::id()));
        let z = zipped(&[("../base.apk", b"x")]);
        std::fs::write(&p, &z).unwrap();
        assert!(read(&p, None).is_err());
        std::fs::write(&p, &z[..z.len() - 2]).unwrap();
        assert!(read(&p, None).is_err());
        std::fs::remove_file(p).unwrap();
    }
}
