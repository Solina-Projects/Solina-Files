//! Metadata-only ZIP comparison. Never extracts or interprets entry paths.
//! Unsupported encodings, encryption, ZIP64 and malformed central directories
//! fall back to the existing Java reader. CRC+size equality is not a byte proof.
use std::cmp::Ordering;
use std::fs::OpenOptions;
use std::os::unix::fs::OpenOptionsExt;
use std::path::Path;
use zip::{CompressionMethod, ZipArchive};
type Meta = (u64, u32);
const MAX_OUTPUT: usize = 32 * 1024 * 1024;

type Inventory = Vec<(String, Meta)>;

fn java_order(a: &str, b: &str) -> Ordering {
    a.encode_utf16().cmp(b.encode_utf16())
}

fn prepare(mut rows: Inventory) -> Option<Inventory> {
    rows.sort_unstable_by(|a, b| java_order(&a.0, &b.0));
    if rows.windows(2).any(|pair| pair[0].0 == pair[1].0) {
        return None;
    }
    rows.retain(|(name, _)| !name.ends_with('/'));
    Some(rows)
}

fn entries(path: &Path) -> Option<Inventory> {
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
    let mut rows = Vec::with_capacity(count);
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
        if budget > 16 * 1024 * 1024 || name.is_empty() {
            return None;
        }
        rows.push((name.to_owned(), (entry.size(), entry.crc32())));
    }
    drop(archive);
    if stamp != crate::copy::stamp(&file.metadata().ok()?) {
        return None;
    }
    prepare(rows)
}

pub fn compare(left: &Path, right: &Path) -> Option<Vec<u8>> {
    let a = entries(left)?;
    let b = entries(right)?;
    merge(&a, &b)
}

// Both inventories already use Java string order. Consume each name once;
// equal paths occupy one output slot, even when their metadata differs.
fn merge(a: &[(String, Meta)], b: &[(String, Meta)]) -> Option<Vec<u8>> {
    let mut out = vec![0; 4];
    let (mut i, mut j, mut count) = (0, 0, 0u32);
    loop {
        let ordering = match (a.get(i), b.get(j)) {
            (Some(x), Some(y)) => java_order(&x.0, &y.0),
            (Some(_), None) => Ordering::Less,
            (None, Some(_)) => Ordering::Greater,
            (None, None) => break,
        };
        if count == 100_000 {
            return None;
        }
        count += 1;
        let (name, l, r) = match ordering {
            Ordering::Less => {
                let row = &a[i];
                i += 1;
                (&row.0, Some(row.1), None)
            }
            Ordering::Greater => {
                let row = &b[j];
                j += 1;
                (&row.0, None, Some(row.1))
            }
            Ordering::Equal => {
                let x = &a[i];
                let y = &b[j];
                i += 1;
                j += 1;
                (&x.0, Some(x.1), Some(y.1))
            }
        };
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
    out[..4].copy_from_slice(&count.to_le_bytes());
    Some(out)
}

#[cfg(test)]
mod tests {
    use super::*;
    fn rows(names: &[&str]) -> Inventory {
        names
            .iter()
            .map(|name| (name.to_string(), (1, 2)))
            .collect()
    }
    #[test]
    fn java_order_handles_prefixes_and_supplementary_characters() {
        let sorted = prepare(rows(&["😀x", "a/", "\u{e000}", "😀", "ab", "a", "سلام"])).unwrap();
        assert_eq!(
            sorted.iter().map(|x| x.0.as_str()).collect::<Vec<_>>(),
            ["a", "ab", "سلام", "😀", "😀x", "\u{e000}"]
        );
        assert!(prepare(rows(&["a/", "a/"])).is_none());
        assert!(prepare(rows(&["a", "b", "a"])).is_none());
    }
    #[test]
    fn merge_interleaves_changes_and_drains_both_tails() {
        let a = rows(&["a", "c", "d", "f"]);
        let mut b = rows(&["b", "c", "d", "e"]);
        b[1].1 .1 = 5;
        for (left, right, expected) in [(&a, &b, [1, 0, 2, 3, 0, 1]), (&b, &a, [0, 1, 2, 3, 1, 0])]
        {
            let raw = merge(left, right).unwrap();
            assert_eq!(raw[..4], 6u32.to_le_bytes());
            assert_eq!(raw.len(), 4 + 6 * 22);
            for (i, row) in raw[4..].chunks_exact(22).enumerate() {
                assert_eq!(row[4], b'a' + i as u8);
                assert_eq!(row[5], expected[i]);
            }
        }
        assert_eq!(merge(&[], &[]).unwrap(), [0; 4]);
    }
}
