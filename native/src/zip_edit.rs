//! Transactional edits for ordinary ZIP32 archives. Retained local records and
//! their compressed bytes are copied verbatim; central records change only
//! name/offset when needed. Unfamiliar layouts return Unsupported *before*
//! creating a sibling. This is not an APK signer or an extractor.
use crate::copy::{stamp, Stamp};
use flate2::{write::DeflateEncoder, Compression};
use std::collections::{HashMap, HashSet};
use std::fs::{self, File, Metadata, OpenOptions};
use std::io::{self, Read, Seek, SeekFrom, Write};
use std::os::unix::fs::{MetadataExt, OpenOptionsExt, PermissionsExt};
use std::path::{Path, PathBuf};

const MAX_CENTRAL: u64 = 16 * 1024 * 1024;
const MAX_LOCAL: usize = 16 * 1024 * 1024;
const MAX_ENTRIES: usize = 50_000;
const MAX_NAME: usize = 4096;
const MAX_32: u64 = u32::MAX as u64;
const LOCAL: &[u8] = b"PK\x03\x04";
const CENTRAL: &[u8] = b"PK\x01\x02";
const END: &[u8] = b"PK\x05\x06";
const DESC: &[u8] = b"PK\x07\x08";
const UNSUPPORTED: i32 = -1;
const FAILED: i32 = -2;
const CONFLICT: i32 = -3;
const NOT_FOUND: i32 = -4;

fn unsupported() -> io::Error {
    io::ErrorKind::Unsupported.into()
}
fn invalid() -> io::Error {
    io::ErrorKind::InvalidData.into()
}
fn require(ok: bool) -> io::Result<()> {
    if ok {
        Ok(())
    } else {
        Err(unsupported())
    }
}
fn u16at(b: &[u8], at: usize) -> io::Result<u16> {
    Ok(u16::from_le_bytes(
        b.get(at..at + 2).ok_or_else(invalid)?.try_into().unwrap(),
    ))
}
fn u32at(b: &[u8], at: usize) -> io::Result<u32> {
    Ok(u32::from_le_bytes(
        b.get(at..at + 4).ok_or_else(invalid)?.try_into().unwrap(),
    ))
}
fn set16(b: &mut [u8], at: usize, n: u16) {
    b[at..at + 2].copy_from_slice(&n.to_le_bytes());
}
fn set32(b: &mut [u8], at: usize, n: u32) {
    b[at..at + 4].copy_from_slice(&n.to_le_bytes());
}
fn as32(n: u64) -> io::Result<u32> {
    if n < MAX_32 {
        Ok(n as u32)
    } else {
        Err(unsupported())
    }
}
fn at(file: &mut File, offset: u64, len: usize) -> io::Result<Vec<u8>> {
    file.seek(SeekFrom::Start(offset))?;
    let mut b = vec![0; len];
    file.read_exact(&mut b)?;
    Ok(b)
}
fn safe_name(s: &str) -> bool {
    let clean = s.strip_suffix('/').unwrap_or(s);
    !clean.is_empty()
        && s.len() <= MAX_NAME
        && !s.contains(['\\', '\0', '\r', '\n'])
        && clean
            .split('/')
            .all(|c| !c.is_empty() && c != "." && c != ".." && !c.contains(':'))
}
fn normalized(s: &str) -> &str {
    s.strip_suffix('/').unwrap_or(s)
}
fn in_subtree(name: &str, root: &str) -> bool {
    let n = normalized(name);
    n == root || n.strip_prefix(root).is_some_and(|s| s.starts_with('/'))
}
fn extras(data: &[u8]) -> io::Result<()> {
    let mut p = 0;
    while p < data.len() {
        require(data.len() - p >= 4)?;
        let tag = u16at(data, p)?;
        let n = u16at(data, p + 2)? as usize;
        // Only location- and filename-independent extra records.
        require(matches!(tag, 0x5455 | 0x000a | 0x7875 | 0x5855 | 0x7855))?;
        p = p.checked_add(4 + n).ok_or_else(invalid)?;
        require(p <= data.len())?;
    }
    Ok(())
}
#[derive(Clone)]
struct Entry {
    name: String,
    central: Vec<u8>,
    local: Vec<u8>,
    offset: u64,
    body: u64,
    end: u64,
    method: u16,
    flags: u16,
}
struct Archive {
    entries: Vec<Entry>,
    comment: Vec<u8>,
}
fn inventory(file: &mut File, mut check: impl FnMut() -> io::Result<()>) -> io::Result<Archive> {
    let len = file.metadata()?.len();
    require((22..MAX_32).contains(&len))?;
    let tail_len = len.min(65557) as usize;
    let tail = at(file, len - tail_len as u64, tail_len)?;
    let positions = tail
        .windows(4)
        .enumerate()
        .filter(|(p, s)| *s == END && tail.len() - p >= 22)
        .filter(|(p, _)| u16at(&tail, p + 20).is_ok_and(|n| *p + 22 + n as usize == tail.len()))
        .map(|(p, _)| p)
        .collect::<Vec<_>>();
    require(positions.len() == 1)?;
    let e = &tail[positions[0]..];
    let count = u16at(e, 10)? as usize;
    let cd_len = u32at(e, 12)? as u64;
    let cd_start = u32at(e, 16)? as u64;
    require(
        u16at(e, 4)? == 0
            && u16at(e, 6)? == 0
            && u16at(e, 8)? as usize == count
            && count <= MAX_ENTRIES
            && cd_len <= MAX_CENTRAL
            && cd_start.checked_add(cd_len) == Some(len - tail_len as u64 + positions[0] as u64),
    )?;
    let data = at(file, cd_start, cd_len as usize)?;
    let mut p = 0;
    let mut rows = Vec::with_capacity(count);
    let mut names = HashSet::new();
    let mut local_budget = 0usize;
    for _ in 0..count {
        check()?;
        let h = data.get(p..p + 46).ok_or_else(invalid)?;
        require(&h[..4] == CENTRAL && u16at(h, 34)? == 0)?;
        let flags = u16at(h, 8)?;
        let method = u16at(h, 10)?;
        require(flags & !0x080e == 0 && matches!(method, 0 | 8))?;
        let name_len = u16at(h, 28)? as usize;
        let extra_len = u16at(h, 30)? as usize;
        let comment = u16at(h, 32)? as usize;
        let size = u32at(h, 24)?;
        let packed = u32at(h, 20)?;
        let off = u32at(h, 42)? as u64;
        require(
            size != u32::MAX
                && packed != u32::MAX
                && off < cd_start
                && (method != 0 || size == packed),
        )?;
        let end = p
            .checked_add(46 + name_len + extra_len + comment)
            .ok_or_else(invalid)?;
        let central = data.get(p..end).ok_or_else(invalid)?.to_vec();
        let name = std::str::from_utf8(&central[46..46 + name_len])
            .map_err(|_| unsupported())?
            .to_owned();
        require(
            safe_name(&name)
                && (name.is_ascii() || flags & 0x800 != 0)
                && names.insert(name.clone()),
        )?;
        // Never reinterpret signed containers as ordinary archives.
        let upper = name.to_ascii_uppercase();
        require(
            upper != "ANDROIDMANIFEST.XML" && !upper.starts_with("META-INF/")
                || !(upper.ends_with(".RSA")
                    || upper.ends_with(".DSA")
                    || upper.ends_with(".EC")
                    || upper.ends_with(".SF")
                    || upper == "ANDROIDMANIFEST.XML"),
        )?;
        let mode = u32at(h, 38)? >> 16;
        require(
            mode & 0o170000 == 0 || mode & 0o170000 == 0o100000 || mode & 0o170000 == 0o040000,
        )?;
        extras(&central[46 + name_len..46 + name_len + extra_len])?;
        let local = at(file, off, 30)?;
        require(
            &local[..4] == LOCAL
                && u16at(&local, 6)? == flags
                && u16at(&local, 8)? == method
                && u16at(&local, 26)? as usize == name_len,
        )?;
        let extra = u16at(&local, 28)? as usize;
        local_budget = local_budget
            .checked_add(30 + name_len + extra)
            .ok_or_else(invalid)?;
        require(local_budget <= MAX_LOCAL)?;
        let ext = at(file, off + 30, name_len + extra)?;
        require(ext[..name_len] == *name.as_bytes())?;
        extras(&ext[name_len..])?;
        let mut local = local;
        local.extend_from_slice(&ext);
        let body = off + local.len() as u64;
        let end_body = body.checked_add(packed as u64).ok_or_else(invalid)?;
        require(end_body <= cd_start)?;
        let crc = u32at(h, 16)?;
        let end = if flags & 8 != 0 {
            // Data descriptors may have an optional signature; compare every
            // field rather than searching for a magic byte pattern.
            let d = at(file, end_body, (cd_start - end_body).min(16) as usize)?;
            let matches = |pos: usize| {
                u32at(&d, pos).ok() == Some(crc)
                    && u32at(&d, pos + 4).ok() == Some(packed)
                    && u32at(&d, pos + 8).ok() == Some(size)
            };
            if d.starts_with(DESC) && matches(4) {
                end_body + 16
            } else if matches(0) {
                end_body + 12
            } else {
                return Err(unsupported());
            }
        } else {
            require(
                u32at(&local, 14)? == crc
                    && u32at(&local, 18)? == packed
                    && u32at(&local, 22)? == size,
            )?;
            end_body
        };
        rows.push(Entry {
            name,
            central,
            local,
            offset: off,
            body,
            end,
            method,
            flags,
        });
        p = p
            .checked_add(46 + name_len + extra_len + comment)
            .ok_or_else(invalid)?;
    }
    require(p == data.len())?;
    let mut extents = rows.iter().map(|r| (r.offset, r.end)).collect::<Vec<_>>();
    extents.sort_unstable();
    let mut previous = 0;
    for (start, end) in extents {
        require(start == previous && end > start && end <= cd_start)?;
        previous = end;
    }
    require(previous == cd_start)?; // rejects SFX prefixes/signing blocks/gaps
    Ok(Archive {
        entries: rows,
        comment: e[22..].to_vec(),
    })
}
struct Source {
    name: String,
    path: PathBuf,
    meta: Metadata,
}
enum Operation {
    Delete(Vec<String>),
    Rename(String, String),
    Put(Vec<(String, PathBuf)>),
}
struct Plan {
    rows: Vec<(Entry, String)>,
    sources: Vec<Source>,
    count: usize,
}
enum PlanError {
    Unsupported,
    Conflict,
    Missing,
    Io,
}
fn plan(archive: Archive, op: Operation) -> Result<(Plan, Vec<u8>), PlanError> {
    let Archive { entries, comment } = archive;
    let mut rows = Vec::new();
    let mut sources = Vec::new();
    let mut count = 0;
    match op {
        Operation::Delete(names) => {
            if names.iter().any(|n| !safe_name(n) || n.ends_with('/')) {
                return Err(PlanError::Unsupported);
            }
            let wanted: HashSet<_> = names.iter().map(String::as_str).collect();
            for entry in entries {
                let mut n = normalized(&entry.name);
                let mut matched = wanted.contains(n);
                while !matched {
                    if let Some((parent, _)) = n.rsplit_once('/') {
                        n = parent;
                        matched = wanted.contains(n);
                    } else {
                        break;
                    }
                }
                if matched {
                    count += 1
                } else {
                    let name = entry.name.clone();
                    rows.push((entry, name));
                }
            }
        }
        Operation::Rename(from, to) => {
            if !safe_name(&from)
                || !safe_name(&to)
                || from.ends_with('/')
                || to.ends_with('/')
                || from == to
            {
                return Err(PlanError::Unsupported);
            }
            if in_subtree(&to, &from) || entries.iter().any(|e| in_subtree(&e.name, &to)) {
                return Err(PlanError::Conflict);
            }
            for entry in entries {
                let name = if in_subtree(&entry.name, &from) {
                    count += 1;
                    format!("{}{}", to, &entry.name[from.len()..])
                } else {
                    entry.name.clone()
                };
                if !safe_name(&name) {
                    return Err(PlanError::Unsupported);
                }
                rows.push((entry, name));
            }
            if count == 0 {
                return Err(PlanError::Missing);
            }
        }
        Operation::Put(input) => {
            let mut names = HashSet::new();
            for (name, path) in input {
                if !safe_name(&name) || name.ends_with('/') || !names.insert(name.clone()) {
                    return Err(PlanError::Unsupported);
                }
                let meta = fs::symlink_metadata(&path).map_err(|_| PlanError::Io)?;
                if !meta.is_file() || meta.len() >= MAX_32 {
                    return Err(PlanError::Unsupported);
                }
                sources.push(Source { name, path, meta });
            }
            for entry in entries {
                if names.contains(&entry.name) {
                    continue;
                }
                let name = entry.name.clone();
                rows.push((entry, name));
            }
            count = sources.len();
        }
    }
    if rows.len() + sources.len() > MAX_ENTRIES {
        return Err(PlanError::Unsupported);
    }
    // Check resulting name hierarchy, including implicit directories. A
    // regular file must not also be the ancestor of another entry.
    let mut result = HashMap::new();
    for name in rows
        .iter()
        .map(|(_, n)| n)
        .chain(sources.iter().map(|s| &s.name))
    {
        if result
            .insert(normalized(name), name.ends_with('/'))
            .is_some()
        {
            return Err(PlanError::Conflict);
        }
    }
    for name in result.keys() {
        let mut p = *name;
        while let Some((parent, _)) = p.rsplit_once('/') {
            if result.get(parent) == Some(&false) {
                return Err(PlanError::Conflict);
            }
            p = parent;
        }
    }
    Ok((
        Plan {
            rows,
            sources,
            count,
        },
        comment,
    ))
}
fn copy_range(
    input: &mut File,
    out: &mut File,
    offset: u64,
    len: u64,
    check: &mut impl FnMut() -> io::Result<()>,
) -> io::Result<()> {
    input.seek(SeekFrom::Start(offset))?;
    let mut left = len;
    let mut buf = [0; 128 * 1024];
    while left > 0 {
        check()?;
        let n = left.min(buf.len() as u64) as usize;
        input.read_exact(&mut buf[..n])?;
        out.write_all(&buf[..n])?;
        left -= n as u64;
    }
    Ok(())
}
fn copy_entry(
    input: &mut File,
    out: &mut File,
    entry: &Entry,
    name: &str,
    check: &mut impl FnMut() -> io::Result<()>,
) -> io::Result<Vec<u8>> {
    let offset = as32(out.stream_position()?)?;
    let mut l = entry.local.clone();
    let mut c = entry.central.clone();
    if name != entry.name {
        let old = entry.name.len();
        let flags = entry.flags | 0x800;
        set16(&mut l, 6, flags);
        set16(&mut c, 8, flags);
        set16(&mut l, 26, name.len() as u16);
        set16(&mut c, 28, name.len() as u16);
        l.splice(30..30 + old, name.bytes());
        c.splice(46..46 + old, name.bytes());
    }
    set32(&mut c, 42, offset);
    out.write_all(&l)?;
    copy_range(input, out, entry.body, entry.end - entry.body, check)?;
    Ok(c)
}
fn write_source(
    out: &mut File,
    source: &Source,
    old_method: Option<u16>,
    check: &mut impl FnMut() -> io::Result<()>,
) -> io::Result<Vec<u8>> {
    let path = &source.path;
    let mut file = OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
        .open(path)?;
    if !file.metadata()?.is_file() || stamp(&file.metadata()?) != stamp(&source.meta) {
        return Err(invalid());
    }
    let offset = as32(out.stream_position()?)?;
    let method = old_method.unwrap_or(
        if source.name == "resources.arsc" || source.name.ends_with(".so") {
            0
        } else {
            8
        },
    );
    let time = crate::pack::zip_time(&source.meta);
    let time = (time.timepart(), time.datepart());
    let mut local = vec![0; 30];
    local[..4].copy_from_slice(LOCAL);
    set16(&mut local, 4, 20);
    set16(&mut local, 6, 0x800);
    set16(&mut local, 8, method);
    set16(&mut local, 10, time.0);
    set16(&mut local, 12, time.1);
    set16(&mut local, 26, source.name.len() as u16);
    out.write_all(&local)?;
    out.write_all(source.name.as_bytes())?;
    let body = out.stream_position()?;
    let mut crc = crc32fast::Hasher::new();
    let mut size = 0u64;
    let mut buffer = [0; 128 * 1024];
    fn transfer(
        file: &mut File,
        out: &mut impl Write,
        crc: &mut crc32fast::Hasher,
        size: &mut u64,
        buffer: &mut [u8],
        expected: u64,
        check: &mut impl FnMut() -> io::Result<()>,
    ) -> io::Result<()> {
        loop {
            check()?;
            let n = file.read(buffer)?;
            if n == 0 {
                break;
            }
            *size = size.checked_add(n as u64).ok_or_else(invalid)?;
            if *size > expected {
                return Err(invalid());
            }
            let b = &buffer[..n];
            crc.update(b);
            out.write_all(b)?;
        }
        if *size != expected {
            return Err(invalid());
        }
        Ok(())
    }
    if method == 0 {
        transfer(
            &mut file,
            out,
            &mut crc,
            &mut size,
            &mut buffer,
            source.meta.len(),
            check,
        )?;
    } else {
        let mut encoder = DeflateEncoder::new(&mut *out, Compression::default());
        transfer(
            &mut file,
            &mut encoder,
            &mut crc,
            &mut size,
            &mut buffer,
            source.meta.len(),
            check,
        )?;
        encoder.finish()?;
    }
    if stamp(&file.metadata()?) != stamp(&source.meta)
        || stamp(&fs::symlink_metadata(path)?) != stamp(&source.meta)
    {
        return Err(invalid());
    }
    let end = out.stream_position()?;
    let packed = as32(end - body)?;
    let size = as32(size)?;
    let crc = crc.finalize();
    set32(&mut local, 14, crc);
    set32(&mut local, 18, packed);
    set32(&mut local, 22, size);
    out.seek(SeekFrom::Start(offset as u64))?;
    out.write_all(&local)?;
    out.seek(SeekFrom::Start(end))?;
    let mut c = vec![0; 46];
    c[..4].copy_from_slice(CENTRAL);
    set16(&mut c, 4, 0x314);
    set16(&mut c, 6, 20);
    set16(&mut c, 8, 0x800);
    set16(&mut c, 10, method);
    set16(&mut c, 12, time.0);
    set16(&mut c, 14, time.1);
    set32(&mut c, 16, crc);
    set32(&mut c, 20, packed);
    set32(&mut c, 24, size);
    set16(&mut c, 28, source.name.len() as u16);
    set32(&mut c, 38, (0o100000 | (source.meta.mode() & 0o777)) << 16);
    set32(&mut c, 42, offset);
    c.extend_from_slice(source.name.as_bytes());
    Ok(c)
}
fn finish(out: &mut File, central: &[Vec<u8>], comment: &[u8]) -> io::Result<()> {
    let start = as32(out.stream_position()?)?;
    let mut len = 0u64;
    for c in central {
        len += c.len() as u64;
        if len > MAX_CENTRAL {
            return Err(invalid());
        }
        out.write_all(c)?;
    }
    let mut e = vec![0; 22];
    e[..4].copy_from_slice(END);
    set16(&mut e, 8, central.len() as u16);
    set16(&mut e, 10, central.len() as u16);
    set32(&mut e, 12, as32(len)?);
    set32(&mut e, 16, start);
    set16(&mut e, 20, comment.len() as u16);
    out.write_all(&e)?;
    out.write_all(comment)?;
    as32(out.stream_position()?)?;
    Ok(())
}
struct Stage {
    path: PathBuf,
    device: u64,
    inode: u64,
}
impl Drop for Stage {
    fn drop(&mut self) {
        if fs::symlink_metadata(&self.path)
            .is_ok_and(|m| m.dev() == self.device && m.ino() == self.inode)
        {
            let _ = fs::remove_file(&self.path);
        }
    }
}
fn unchanged(path: &Path, meta: Stamp) -> bool {
    fs::symlink_metadata(path).is_ok_and(|m| stamp(&m) == meta)
}
fn run(path: &Path, temp: &str, op: Operation, mut check: impl FnMut() -> io::Result<()>) -> i32 {
    // Reject unsupported file type/layout before writing anything.
    if path
        .extension()
        .and_then(|v| v.to_str())
        .is_none_or(|v| !v.eq_ignore_ascii_case("zip"))
        || !temp.starts_with(".solina-")
        || !temp.ends_with(".part")
        || Path::new(temp).file_name().is_none_or(|v| v != temp)
    {
        return UNSUPPORTED;
    }
    let Ok(meta) = fs::symlink_metadata(path) else {
        return UNSUPPORTED;
    };
    if !meta.is_file() {
        return UNSUPPORTED;
    }
    let Ok(path) = path.canonicalize() else {
        return UNSUPPORTED;
    };
    let Some(parent) = path.parent() else {
        return UNSUPPORTED;
    };
    let Ok(parent_meta) = fs::metadata(parent) else {
        return UNSUPPORTED;
    };
    let Ok(mut input) = OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
        .open(&path)
    else {
        return UNSUPPORTED;
    };
    let expected = stamp(&meta);
    if !input.metadata().is_ok_and(|m| stamp(&m) == expected) {
        return FAILED;
    }
    let archive = match inventory(&mut input, &mut check) {
        Ok(a) => a,
        Err(e)
            if matches!(
                e.kind(),
                io::ErrorKind::InvalidData
                    | io::ErrorKind::Unsupported
                    | io::ErrorKind::UnexpectedEof
            ) =>
        {
            return UNSUPPORTED
        }
        Err(_) => return FAILED,
    };
    let old: HashMap<_, _> = archive
        .entries
        .iter()
        .map(|e| (e.name.clone(), e.method))
        .collect();
    let (plan, comment) = match plan(archive, op) {
        Ok(p) => p,
        Err(PlanError::Unsupported) => return UNSUPPORTED,
        Err(PlanError::Conflict) => return CONFLICT,
        Err(PlanError::Missing) => return NOT_FOUND,
        Err(PlanError::Io) => return FAILED,
    };
    if plan.count == 0 {
        return 0;
    }
    let result = (|| -> io::Result<()> {
        check()?;
        let stage_path = parent.join(temp);
        let mut out = OpenOptions::new()
            .read(true)
            .write(true)
            .create_new(true)
            .mode(0o600)
            .open(&stage_path)?;
        let m = out.metadata()?;
        let stage = Stage {
            path: stage_path,
            device: m.dev(),
            inode: m.ino(),
        };
        let mut central = Vec::with_capacity(plan.rows.len() + plan.sources.len());
        let mut central_bytes = 0usize;
        for (entry, name) in &plan.rows {
            check()?;
            let c = copy_entry(&mut input, &mut out, entry, name, &mut check)?;
            central_bytes = central_bytes.checked_add(c.len()).ok_or_else(invalid)?;
            if central_bytes > MAX_CENTRAL as usize {
                return Err(invalid());
            }
            central.push(c);
        }
        for source in &plan.sources {
            check()?;
            let c = write_source(&mut out, source, old.get(&source.name).copied(), &mut check)?;
            central_bytes = central_bytes.checked_add(c.len()).ok_or_else(invalid)?;
            if central_bytes > MAX_CENTRAL as usize {
                return Err(invalid());
            }
            central.push(c);
        }
        finish(&mut out, &central, &comment)?;
        // Validate the new complete local/central layout before publication.
        let verified = inventory(&mut out, &mut check)?;
        if verified.entries.len() != central.len() || verified.comment != comment {
            return Err(invalid());
        }
        out.set_permissions(fs::Permissions::from_mode(meta.mode() & 0o777))?;
        out.sync_all()?;
        check()?;
        let now = fs::metadata(parent)?;
        if now.dev() != parent_meta.dev()
            || now.ino() != parent_meta.ino()
            || !unchanged(&path, expected)
            || stamp(&input.metadata()?) != expected
            || !fs::symlink_metadata(&stage.path)
                .is_ok_and(|m| m.dev() == stage.device && m.ino() == stage.inode)
        {
            return Err(invalid());
        }
        fs::rename(&stage.path, &path)?;
        // Publication already succeeded; a directory fsync failure is not
        // safe to retry as if the mutation were not committed.
        if let Ok(dir) = File::open(parent) {
            let _ = dir.sync_all();
        }
        Ok(())
    })();
    if result.is_ok() {
        plan.count as i32
    } else {
        FAILED
    }
}
pub fn edit(path: &Path, temp: &str, mode: i32, names: Vec<String>, files: Vec<String>) -> i32 {
    if names.len() > MAX_ENTRIES
        || names.iter().map(|s| s.len()).sum::<usize>() > MAX_CENTRAL as usize
    {
        return UNSUPPORTED;
    }
    let op = match mode {
        0 if files.is_empty() => Operation::Delete(names),
        1 if files.is_empty() && names.len() == 2 => {
            Operation::Rename(names[0].clone(), names[1].clone())
        }
        2 if files.len() == names.len() => Operation::Put(
            names
                .into_iter()
                .zip(files.into_iter().map(PathBuf::from))
                .collect(),
        ),
        _ => return UNSUPPORTED,
    };
    run(path, temp, op, || Ok(()))
}
#[cfg(test)]
mod tests {
    use super::*;
    use zip::write::SimpleFileOptions;
    struct Temp(PathBuf);
    impl Temp {
        fn new(name: &str) -> Self {
            let p =
                std::env::temp_dir().join(format!("solina-zip-edit-{}-{name}", std::process::id()));
            fs::create_dir(&p).unwrap();
            Self(p)
        }
    }
    impl Drop for Temp {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.0);
        }
    }
    fn fixture(path: &Path) {
        let mut writer = zip::ZipWriter::new(File::create(path).unwrap());
        writer.set_comment("سلام");
        for (name, data, method) in [
            ("dir/a", b"old".as_slice(), zip::CompressionMethod::Deflated),
            ("b.so", b"binary".as_slice(), zip::CompressionMethod::Stored),
            (
                "dir/inner/c",
                b"c".as_slice(),
                zip::CompressionMethod::Deflated,
            ),
        ] {
            writer
                .start_file(
                    name,
                    SimpleFileOptions::default().compression_method(method),
                )
                .unwrap();
            writer.write_all(data).unwrap();
        }
        writer.finish().unwrap();
    }
    fn content(path: &Path) -> HashMap<String, Vec<u8>> {
        let mut a = zip::ZipArchive::new(File::open(path).unwrap()).unwrap();
        let mut map = HashMap::new();
        for i in 0..a.len() {
            let mut f = a.by_index(i).unwrap();
            let name = f.name().to_owned();
            let mut data = Vec::new();
            f.read_to_end(&mut data).unwrap();
            map.insert(name, data);
        }
        map
    }
    #[test]
    fn edit_preserves_raw_data_and_comments() {
        let t = Temp::new("edit");
        let path = t.0.join("data.zip");
        fixture(&path);
        let original = inventory(&mut File::open(&path).unwrap(), || Ok(())).unwrap();
        let b = original.entries.iter().find(|e| e.name == "b.so").unwrap();
        let raw = at(
            &mut File::open(&path).unwrap(),
            b.body,
            (b.end - b.body) as usize,
        )
        .unwrap();
        assert_eq!(
            edit(
                &path,
                ".solina-edit.part",
                1,
                vec!["dir".into(), "سلام".into()],
                vec![]
            ),
            2
        );
        let mut got = content(&path);
        assert_eq!(got.remove("سلام/a").unwrap(), b"old");
        assert_eq!(got.remove("سلام/inner/c").unwrap(), b"c");
        let p = t.0.join("new");
        fs::write(&p, b"replacement").unwrap();
        assert_eq!(
            edit(
                &path,
                ".solina-edit.part",
                2,
                vec!["سلام/a".into(), "another.so".into()],
                vec![p.to_str().unwrap().into(), p.to_str().unwrap().into()]
            ),
            2
        );
        assert_eq!(content(&path)["سلام/a"], b"replacement");
        assert_eq!(
            edit(&path, ".solina-edit.part", 0, vec!["سلام".into()], vec![]),
            2
        );
        let a = inventory(&mut File::open(&path).unwrap(), || Ok(())).unwrap();
        let b = a.entries.iter().find(|e| e.name == "b.so").unwrap();
        assert_eq!(
            at(
                &mut File::open(&path).unwrap(),
                b.body,
                (b.end - b.body) as usize
            )
            .unwrap(),
            raw
        );
        assert_eq!(a.comment, "سلام".as_bytes());
        assert_eq!(content(&path).len(), 2);
    }
    #[test]
    fn conflict_unsupported_and_failed_write_never_modify_source() {
        let t = Temp::new("failure");
        let path = t.0.join("a.zip");
        fixture(&path);
        let before = fs::read(&path).unwrap();
        assert_eq!(
            edit(
                &path,
                ".solina-edit.part",
                1,
                vec!["dir".into(), "b.so".into()],
                vec![]
            ),
            CONFLICT
        );
        assert_eq!(
            edit(
                &path,
                ".solina-edit.part",
                1,
                vec!["missing".into(), "new".into()],
                vec![]
            ),
            NOT_FOUND
        );
        fs::write(t.0.join(".solina-edit.part"), b"occupied").unwrap();
        assert_eq!(
            edit(&path, ".solina-edit.part", 0, vec!["dir".into()], vec![]),
            FAILED
        );
        assert_eq!(fs::read(&path).unwrap(), before);
        assert_eq!(
            fs::read(t.0.join(".solina-edit.part")).unwrap(),
            b"occupied"
        );
        let mut corrupt = before.clone();
        corrupt[0] = 0;
        fs::write(&path, &corrupt).unwrap();
        assert_eq!(
            edit(&path, ".solina-other.part", 0, vec!["dir".into()], vec![]),
            UNSUPPORTED
        );
        assert_eq!(fs::read(&path).unwrap(), corrupt);
    }
}
