//! Version-one transfer journals. Keep Java DataOutputStream's on-disk
//! format (big-endian primitives, modified UTF-8, unsigned CRC32 in a long).
//! The JNI packet instead carries exact UTF-16 units. No lossy string roundtrip.
use std::collections::HashSet;
use std::fs;
use std::os::unix::ffi::OsStrExt;
use std::os::unix::fs::MetadataExt;
use std::path::{Component, Path};

const MAX_BYTES: usize = 32 * 1024 * 1024;
const MAX_ITEMS: usize = 250_000;
const MAX_UNITS: usize = 65_535;

#[derive(Clone, Debug, PartialEq, Eq)]
struct Item {
    path: Vec<u16>,
    directory: bool,
    size: i64,
    modified: i64,
}
#[derive(Clone, Debug, PartialEq, Eq)]
struct Job {
    source: Vec<u16>,
    destination: Vec<u16>,
    move_files: bool,
    conflict: Vec<u16>,
    keep_time: bool,
    items: Vec<Item>,
}
#[derive(Clone, Copy)]
pub(crate) enum Format {
    Disk,
    Packet,
}
pub(crate) struct Reader<'a> {
    data: &'a [u8],
    at: usize,
}
impl<'a> Reader<'a> {
    pub(crate) fn new(data: &'a [u8]) -> Self {
        Self { data, at: 0 }
    }
    pub(crate) fn take(&mut self, n: usize) -> Option<&'a [u8]> {
        let end = self.at.checked_add(n)?;
        let bytes = self.data.get(self.at..end)?;
        self.at = end;
        Some(bytes)
    }
    fn u16(&mut self) -> Option<u16> {
        Some(u16::from_be_bytes(self.take(2)?.try_into().ok()?))
    }
    pub(crate) fn u32(&mut self) -> Option<u32> {
        Some(u32::from_be_bytes(self.take(4)?.try_into().ok()?))
    }
    pub(crate) fn i64(&mut self) -> Option<i64> {
        Some(i64::from_be_bytes(self.take(8)?.try_into().ok()?))
    }
    pub(crate) fn boolean(&mut self) -> Option<bool> {
        match self.take(1)?[0] {
            0 => Some(false),
            1 => Some(true),
            _ => None,
        }
    }
    pub(crate) fn string(&mut self, format: Format) -> Option<Vec<u16>> {
        match format {
            Format::Disk => {
                let n = self.u16()? as usize;
                decode_modified(self.take(n)?)
            }
            Format::Packet => {
                let n = self.u32()? as usize;
                if n > MAX_UNITS {
                    return None;
                }
                Some(
                    self.take(n.checked_mul(2)?)?
                        .chunks_exact(2)
                        .map(|pair| u16::from_be_bytes([pair[0], pair[1]]))
                        .collect(),
                )
            }
        }
    }
    pub(crate) fn end(&self) -> bool {
        self.at == self.data.len()
    }
}

// Java encodes NUL as C0 80 and supplementary characters as two surrogate
// code units (six bytes). Do not combine surrogates, including lone ones.
pub(crate) fn decode_modified(bytes: &[u8]) -> Option<Vec<u16>> {
    let mut at = 0;
    let mut units = Vec::with_capacity(bytes.len());
    while at < bytes.len() {
        let b = bytes[at];
        let tail = |i: usize| {
            let v = *bytes.get(i)?;
            (v & 0xc0 == 0x80).then_some((v & 63) as u16)
        };
        let (unit, n) = match b {
            1..=0x7f => (b as u16, 1),
            0xc0..=0xdf => {
                let v = (((b & 31) as u16) << 6) | tail(at + 1)?;
                if v != 0 && v < 0x80 {
                    return None;
                }
                (v, 2)
            }
            0xe0..=0xef => {
                let v = (((b & 15) as u16) << 12) | (tail(at + 1)? << 6) | tail(at + 2)?;
                if v < 0x800 {
                    return None;
                }
                (v, 3)
            }
            _ => return None,
        };
        units.push(unit);
        at += n;
    }
    Some(units)
}
pub(crate) fn encode_modified(units: &[u16], out: &mut Vec<u8>) -> Option<()> {
    let size = units.iter().try_fold(0usize, |sum, &v| {
        sum.checked_add(match v {
            1..=0x7f => 1,
            0..=0x7ff => 2,
            _ => 3,
        })
    })?;
    let len = u16::try_from(size).ok()?;
    out.extend_from_slice(&len.to_be_bytes());
    for &v in units {
        match v {
            1..=0x7f => out.push(v as u8),
            0..=0x7ff => {
                out.push((0xc0 | (v >> 6)) as u8);
                out.push((0x80 | (v & 63)) as u8);
            }
            _ => {
                out.push((0xe0 | (v >> 12)) as u8);
                out.push((0x80 | ((v >> 6) & 63)) as u8);
                out.push((0x80 | (v & 63)) as u8);
            }
        }
    }
    Some(())
}
fn string(out: &mut Vec<u8>, units: &[u16], format: Format) -> Option<()> {
    if units.len() > MAX_UNITS {
        return None;
    }
    match format {
        Format::Disk => encode_modified(units, out)?,
        Format::Packet => {
            out.extend_from_slice(&(units.len() as u32).to_be_bytes());
            for v in units {
                out.extend_from_slice(&v.to_be_bytes());
            }
        }
    }
    (out.len() <= MAX_BYTES).then_some(())
}
fn valid_conflict(c: &[u16]) -> bool {
    ["OVERWRITE", "SKIP", "KEEP_BOTH"]
        .iter()
        .any(|name| name.encode_utf16().eq(c.iter().copied()))
}
fn read_job(bytes: &[u8], format: Format) -> Option<Job> {
    if bytes.len() > MAX_BYTES {
        return None;
    }
    let mut r = Reader::new(bytes);
    if r.u32()? != 1 {
        return None;
    }
    let source = r.string(format)?;
    let destination = r.string(format)?;
    let move_files = r.boolean()?;
    let conflict = r.string(format)?;
    if !valid_conflict(&conflict) {
        return None;
    }
    let keep_time = r.boolean()?;
    let count = r.u32()? as usize;
    if !(1..=MAX_ITEMS).contains(&count) {
        return None;
    }
    let mut items = Vec::with_capacity(count.min(bytes.len() / 19));
    for _ in 0..count {
        let path = r.string(format)?;
        let directory = r.boolean()?;
        let size = r.i64()?;
        let modified = r.i64()?;
        if size < 0 {
            return None;
        }
        items.push(Item {
            path,
            directory,
            size,
            modified,
        });
    }
    r.end().then_some(Job {
        source,
        destination,
        move_files,
        conflict,
        keep_time,
        items,
    })
}
fn write_job(job: &Job, format: Format) -> Option<Vec<u8>> {
    let mut out = 1u32.to_be_bytes().to_vec();
    string(&mut out, &job.source, format)?;
    string(&mut out, &job.destination, format)?;
    out.push(u8::from(job.move_files));
    string(&mut out, &job.conflict, format)?;
    out.push(u8::from(job.keep_time));
    out.extend_from_slice(&(job.items.len() as u32).to_be_bytes());
    for item in &job.items {
        string(&mut out, &item.path, format)?;
        out.push(u8::from(item.directory));
        out.extend_from_slice(&item.size.to_be_bytes());
        out.extend_from_slice(&item.modified.to_be_bytes());
        if out.len() > MAX_BYTES {
            return None;
        }
    }
    Some(out)
}
fn seal(mut data: Vec<u8>) -> Option<Vec<u8>> {
    if data.len() > MAX_BYTES - 8 {
        return None;
    }
    let crc = crc32fast::hash(&data) as u64;
    data.extend_from_slice(&crc.to_be_bytes());
    Some(data)
}
fn unseal(data: &[u8]) -> Option<&[u8]> {
    if !(9..=MAX_BYTES).contains(&data.len()) {
        return None;
    }
    let (body, crc) = data.split_at(data.len() - 8);
    (crc32fast::hash(body) as u64 == u64::from_be_bytes(crc.try_into().ok()?)).then_some(body)
}
pub fn transcode(data: &[u8], op: i32) -> Option<Vec<u8>> {
    match op {
        0 => seal(write_job(&read_job(data, Format::Packet)?, Format::Disk)?),
        1 => write_job(&read_job(unseal(data)?, Format::Disk)?, Format::Packet),
        2 if data.len() == 4 => {
            if i32::from_be_bytes(data.try_into().ok()?) < 0 {
                return None;
            }
            seal(data.to_vec())
        }
        3 => {
            let body = unseal(data)?;
            if body.len() != 4 || i32::from_be_bytes(body.try_into().ok()?) < 0 {
                return None;
            }
            Some(body.to_vec())
        }
        _ => None,
    }
}

fn clean_absolute(units: &[u16]) -> Option<String> {
    let s = String::from_utf16(units).ok()?;
    if s.contains('\0')
        || !Path::new(&s).is_absolute()
        || s.split('/').any(|p| p == "." || p == "..")
    {
        return None;
    }
    Some(s)
}
fn access(path: &Path, mode: i32) -> bool {
    let Ok(c) = std::ffi::CString::new(path.as_os_str().as_bytes()) else {
        return false;
    };
    // SAFETY: NUL terminated pathname owned for duration of access.
    unsafe { libc::access(c.as_ptr(), mode) == 0 }
}

/// Candidate indices only; no permission escalation, no writes. v1 lacks
/// inode and nested inventory, so do not recover directory moves.
pub fn recovery(packet: &[u8]) -> Option<Vec<i32>> {
    let job = read_job(packet, Format::Packet)?;
    let base = clean_absolute(&job.source)?;
    let dest = clean_absolute(&job.destination)?;
    let base = Path::new(&base).canonicalize().ok()?;
    let dest = Path::new(&dest).canonicalize().ok()?;
    if base == dest || !base.is_dir() || !dest.is_dir() || !access(&dest, libc::W_OK) {
        return Some(vec![]);
    }
    let mut seen = HashSet::new();
    let mut out = Vec::new();
    for (i, item) in job.items.iter().enumerate() {
        if job.move_files && item.directory {
            continue;
        }
        let Some(path) = clean_absolute(&item.path) else {
            continue;
        };
        let path = Path::new(&path);
        // Bind a record to an immediate child of its recorded source folder.
        if path.parent().and_then(|p| p.canonicalize().ok()).as_ref() != Some(&base) {
            continue;
        }
        let Some(name) = path.file_name() else {
            continue;
        };
        if name.is_empty() || path.components().any(|c| matches!(c, Component::ParentDir)) {
            continue;
        }
        let src = base.join(name);
        let target = dest.join(name);
        if dest.starts_with(&src) || !access(&src, libc::R_OK) {
            continue;
        }
        if !matches!(fs::symlink_metadata(&target),Err(e) if e.kind()==std::io::ErrorKind::NotFound)
        {
            continue;
        }
        let Ok(m) = fs::symlink_metadata(&src) else {
            continue;
        };
        if if item.directory {
            !m.is_dir()
        } else {
            !m.is_file() || m.len() != item.size as u64
        } {
            continue;
        }
        let Some(ms) = m
            .mtime()
            .checked_mul(1000)
            .and_then(|s| s.checked_add(m.mtime_nsec() / 1_000_000))
        else {
            continue;
        };
        if ms != item.modified || !seen.insert(src) {
            continue;
        }
        out.push(i as i32);
    }
    Some(out)
}

#[cfg(test)]
mod tests {
    use super::*;
    fn job() -> Job {
        Job {
            source: "/a".encode_utf16().collect(),
            destination: "/b".encode_utf16().collect(),
            move_files: true,
            conflict: "SKIP".encode_utf16().collect(),
            keep_time: true,
            items: vec![Item {
                path: vec![47, 97, 47, 0, 0xd83d, 0xde00, 0xd800, 0x645],
                directory: false,
                size: i64::MAX,
                modified: -301,
            }],
        }
    }
    #[test]
    fn exact_java_modified_utf() {
        let mut out = vec![];
        let units = [0, 65, 0x7ff, 0x800, 0xd83d, 0xde00, 0xd800];
        encode_modified(&units, &mut out).unwrap();
        assert_eq!(
            &out,
            [
                0, 17, 0xc0, 0x80, 65, 0xdf, 0xbf, 0xe0, 0xa0, 0x80, 0xed, 0xa0, 0xbd, 0xed, 0xb8,
                0x80, 0xed, 0xa0, 0x80
            ]
            .as_slice()
        );
        assert_eq!(decode_modified(&out[2..]).unwrap(), units);
        assert!(decode_modified(&[0xf0, 0x9f, 0x98, 0x80]).is_none());
        assert!(decode_modified(&[0xe0, 0x80, 0x81]).is_none());
        assert!(encode_modified(&vec![0x800; 22000], &mut vec![]).is_none());
    }
    #[test]
    fn roundtrip_and_corruption() {
        let packet = write_job(&job(), Format::Packet).unwrap();
        let data = transcode(&packet, 0).unwrap();
        assert_eq!(transcode(&data, 1).unwrap(), packet);
        for i in 0..data.len() {
            let mut corrupted = data.clone();
            corrupted[i] ^= 1;
            assert!(transcode(&corrupted, 1).is_none());
        }
        let cursor = transcode(&123i32.to_be_bytes(), 2).unwrap();
        assert_eq!(transcode(&cursor, 3).unwrap(), 123i32.to_be_bytes());
        assert!(transcode(&(-1i32).to_be_bytes(), 2).is_none());
        assert!(transcode(&seal(vec![0; 5]).unwrap(), 3).is_none());
    }
    #[test]
    fn recovery_checks_scope_and_destination() {
        let dir = std::env::temp_dir().join(format!("solina-queue-recover-{}", std::process::id()));
        fs::create_dir(&dir).unwrap();
        let a = dir.join("a");
        let b = dir.join("b");
        fs::create_dir(&a).unwrap();
        fs::create_dir(&b).unwrap();
        let p = a.join("سلام😀");
        fs::write(&p, b"x").unwrap();
        let blocked = a.join("blocked");
        fs::write(&blocked, b"x").unwrap();
        fs::write(b.join("blocked"), b"keep").unwrap();
        let outside = dir.join("outside");
        fs::write(&outside, b"x").unwrap();
        let folder = a.join("folder");
        fs::create_dir(&folder).unwrap();
        let link = a.join("link");
        std::os::unix::fs::symlink(&p, &link).unwrap();
        let item = |p: &Path| {
            let m = fs::metadata(p).unwrap();
            Item {
                path: p.to_str().unwrap().encode_utf16().collect(),
                directory: m.is_dir(),
                size: m.len() as i64,
                modified: m.mtime() * 1000 + m.mtime_nsec() / 1_000_000,
            }
        };
        let mut j = job();
        j.source = a.to_str().unwrap().encode_utf16().collect();
        j.destination = b.to_str().unwrap().encode_utf16().collect();
        j.items = vec![
            item(&p),
            item(&blocked),
            item(&outside),
            item(&folder),
            item(&link),
            item(&p),
        ];
        assert_eq!(
            recovery(&write_job(&j, Format::Packet).unwrap()).unwrap(),
            [0]
        );
        j.move_files = false;
        assert_eq!(
            recovery(&write_job(&j, Format::Packet).unwrap()).unwrap(),
            [0, 3]
        );
        assert_eq!(fs::read(b.join("blocked")).unwrap(), b"keep");
        fs::remove_dir_all(dir).unwrap();
    }
}

/// Capture one stable token per original queue position. Paths are scoped
/// to the two directories that were visible when the request was accepted.
/// Parent mtimes change as siblings finish, so bind parents by device/inode
/// only. Child metadata additionally includes nanosecond mtime and ctime.
mod identity {
    use super::*;
    use sha2::{Digest, Sha256};
    use std::fs::Metadata;
    use std::path::PathBuf;

    struct Directory {
        path: PathBuf,
        device: u64,
        inode: u64,
    }

    impl Directory {
        fn open(units: &[u16]) -> Option<Self> {
            let path = PathBuf::from(clean_absolute(units)?).canonicalize().ok()?;
            let metadata = fs::symlink_metadata(&path).ok()?;
            if !metadata.is_dir() || metadata.ino() == 0 {
                return None;
            }
            Some(Self {
                path,
                device: metadata.dev(),
                inode: metadata.ino(),
            })
        }
        fn bind(&self, hash: &mut Sha256) {
            hash.update(self.device.to_be_bytes());
            hash.update(self.inode.to_be_bytes());
            let bytes = self.path.as_os_str().as_bytes();
            hash.update((bytes.len() as u64).to_be_bytes());
            hash.update(bytes);
        }
        fn still_current(&self) -> bool {
            fs::symlink_metadata(&self.path)
                .is_ok_and(|m| m.is_dir() && m.dev() == self.device && m.ino() == self.inode)
        }
    }

    fn eligible(m: &Metadata, item: &Item) -> bool {
        if m.ino() == 0 || m.is_dir() != item.directory || (!m.is_dir() && !m.is_file()) {
            return false;
        }
        let modified = m
            .mtime()
            .checked_mul(1000)
            .and_then(|v| v.checked_add(m.mtime_nsec() / 1_000_000));
        modified == Some(item.modified) && (item.directory || m.len() == item.size as u64)
    }

    fn token(
        source: &Directory,
        destination: &Directory,
        item: &Item,
        moving: bool,
    ) -> Option<[u8; 32]> {
        let text = clean_absolute(&item.path)?;
        let path = Path::new(&text);
        if path.parent()?.canonicalize().ok()? != source.path {
            return None;
        }
        let name = path.file_name()?;
        let child = source.path.join(name);
        let m = fs::symlink_metadata(&child).ok()?;
        if !eligible(&m, item) || destination.path.starts_with(&child) {
            return None;
        }
        let mut hash = Sha256::new();
        hash.update(b"Solina/queue/source/v2");
        source.bind(&mut hash);
        destination.bind(&mut hash);
        hash.update([u8::from(moving), u8::from(item.directory)]);
        hash.update(name.as_bytes());
        let (device, inode, len, ms, mns, cs, cns) = crate::copy::stamp(&m);
        for id in [device, inode, len] {
            hash.update(id.to_be_bytes())
        }
        for time in [ms, mns, cs, cns] {
            hash.update(time.to_be_bytes())
        }
        Some(hash.finalize().into())
    }

    pub(super) fn snapshot(job: &Job) -> Vec<u8> {
        let mut result = vec![0; job.items.len() * 32];
        let (Some(source), Some(destination)) = (
            Directory::open(&job.source),
            Directory::open(&job.destination),
        ) else {
            return result;
        };
        if (source.device, source.inode) == (destination.device, destination.inode) {
            return result;
        }
        for (item, slot) in job.items.iter().zip(result.chunks_exact_mut(32)) {
            if let Some(value) = token(&source, &destination, item, job.move_files) {
                slot.copy_from_slice(&value);
            }
        }
        if !source.still_current() || !destination.still_current() {
            result.fill(0)
        }
        result
    }
}

pub fn identities(record: &[u8]) -> Option<Vec<u8>> {
    let job = read_job(unseal(record)?, Format::Disk)?;
    Some(identity::snapshot(&job))
}

#[cfg(test)]
mod identity_tests {
    use super::*;
    use std::os::unix::fs::symlink;
    use std::path::PathBuf;
    struct Fixture(PathBuf);
    impl Fixture {
        fn new(tag: &str) -> Self {
            let path = std::env::temp_dir()
                .join(format!("solina-queue-bind-{}-{tag}", std::process::id()));
            fs::create_dir(&path).unwrap();
            fs::create_dir(path.join("src")).unwrap();
            fs::create_dir(path.join("dst")).unwrap();
            Self(path)
        }
        fn request(&self) -> Job {
            let src = self.0.join("src");
            let destination = self.0.join("dst");
            let items = ["alpha", "سند😀"]
                .iter()
                .map(|name| {
                    let p = src.join(name);
                    fs::write(&p, b"origin").unwrap();
                    let m = p.metadata().unwrap();
                    Item {
                        path: p.to_str().unwrap().encode_utf16().collect(),
                        directory: false,
                        size: 6,
                        modified: m.mtime() * 1000 + m.mtime_nsec() / 1_000_000,
                    }
                })
                .collect();
            Job {
                source: src.to_str().unwrap().encode_utf16().collect(),
                destination: destination.to_str().unwrap().encode_utf16().collect(),
                keep_time: true,
                move_files: true,
                conflict: "SKIP".encode_utf16().collect(),
                items,
            }
        }
    }
    impl Drop for Fixture {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.0);
        }
    }
    fn capture(job: &Job) -> Vec<u8> {
        let bytes = seal(write_job(job, Format::Disk).unwrap()).unwrap();
        identities(&bytes).unwrap()
    }
    #[test]
    fn changed_source_with_restored_timestamp() {
        let dir = Fixture::new("source");
        let job = dir.request();
        let old = capture(&job);
        assert_ne!(&old[..32], &[0; 32]);
        let path = dir.0.join("src/alpha");
        let modified = path.metadata().unwrap().modified().unwrap();
        fs::rename(&path, dir.0.join("original")).unwrap();
        fs::write(&path, b"change").unwrap();
        fs::File::open(&path)
            .unwrap()
            .set_modified(modified)
            .unwrap();
        let new = capture(&job);
        assert_ne!(&old[..32], &new[..32]);
        assert_eq!(&old[32..], &new[32..]);
        assert_ne!(&new[..32], &[0; 32]);
    }
    #[test]
    fn siblings_are_independent_but_destination_is_bound() {
        let dir = Fixture::new("destination");
        let job = dir.request();
        let old = capture(&job);
        let dst = dir.0.join("dst");
        fs::write(dst.join("sibling"), b"finished").unwrap();
        assert_eq!(old, capture(&job));
        fs::rename(&dst, dir.0.join("old-dst")).unwrap();
        fs::create_dir(&dst).unwrap();
        let changed = capture(&job);
        assert_ne!(&old[..32], &changed[..32]);
        assert_ne!(&old[32..], &changed[32..]);
    }
    #[test]
    fn never_bind_links_or_outside_children() {
        let dir = Fixture::new("links");
        let mut job = dir.request();
        let path = dir.0.join("src/alpha");
        fs::remove_file(&path).unwrap();
        symlink("سند😀", &path).unwrap();
        job.items[1].path = dir
            .0
            .join("src/../src/سند😀")
            .to_str()
            .unwrap()
            .encode_utf16()
            .collect();
        assert_eq!(capture(&job), vec![0; 64]);
        let mut bytes = seal(write_job(&job, Format::Disk).unwrap()).unwrap();
        bytes[4] ^= 1;
        assert!(identities(&bytes).is_none());
    }
}
