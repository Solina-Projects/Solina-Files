//! Metadata-only ZIP comparison. Never extracts or interprets entry paths.
//! Unsupported encodings, encryption, ZIP64 and malformed central directories
//! fall back to the existing Java reader. CRC+size equality is not a byte proof.
use std::collections::{BTreeMap, BTreeSet};
use std::fs::OpenOptions;
use std::os::unix::fs::OpenOptionsExt;
use std::path::Path;
use zip::{CompressionMethod, ZipArchive};
type Meta = (u64, u32);
const MAX_OUTPUT: usize = 32 * 1024 * 1024;

fn entries(path: &Path) -> Option<BTreeMap<String, Meta>> {
    let mut file = OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
        .open(path)
        .ok()?;
    let metadata = file.metadata().ok()?;
    if !metadata.is_file() {
        return None;
    }
    let stamp = crate::copy::stamp(&metadata);
    let count = crate::unpack::zip_count(&mut file).ok()?;
    let mut archive = ZipArchive::new(&mut file).ok()?;
    if archive.len() != count {
        return None;
    }
    let mut map = BTreeMap::new();
    let mut names = BTreeSet::new();
    let mut budget = 0usize;
    for i in 0..count {
        let entry = archive.by_index_raw(i).ok()?;
        let name = std::str::from_utf8(entry.name_raw()).ok()?;
        // Java ZIP uses the UTF-8 central directory name. Do not silently
        // change it using CP437 or a Unicode path extra field.
        if name != entry.name()
            || name.contains('\0')
            || entry.encrypted()
            || !matches!(
                entry.compression(),
                CompressionMethod::Stored | CompressionMethod::Deflated
            )
            || entry.size() > i64::MAX as u64
        {
            return None;
        }
        budget = budget.checked_add(name.len())?;
        if budget > 16 * 1024 * 1024 || !names.insert(name.to_owned()) {
            return None;
        }
        if !name.ends_with('/') {
            map.insert(name.to_owned(), (entry.size(), entry.crc32()));
        }
    }
    drop(archive);
    if stamp != crate::copy::stamp(&file.metadata().ok()?) {
        return None;
    }
    Some(map)
}

pub fn compare(left: &Path, right: &Path) -> Option<Vec<u8>> {
    let a = entries(left)?;
    let b = entries(right)?;
    let names: BTreeSet<_> = a.keys().chain(b.keys()).collect();
    let mut out = Vec::new();
    out.extend_from_slice(&(names.len() as u32).to_le_bytes());
    for name in names {
        let l = a.get(name);
        let r = b.get(name);
        let kind = match (l, r) {
            (None, Some(_)) => 0u8, // ADDED
            (Some(_), None) => 1,
            (Some(l), Some(r)) if l == r => 3,
            (Some(_), Some(_)) => 2,
            _ => return None,
        };
        if out.len().checked_add(21)?.checked_add(name.len())? > MAX_OUTPUT {
            return None;
        }
        out.extend_from_slice(&(name.len() as u32).to_le_bytes());
        out.extend_from_slice(name.as_bytes());
        out.push(kind);
        out.extend_from_slice(&l.map_or(-1, |x| x.0 as i64).to_le_bytes());
        out.extend_from_slice(&r.map_or(-1, |x| x.0 as i64).to_le_bytes());
    }
    Some(out)
}
