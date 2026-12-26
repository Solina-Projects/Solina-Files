//! Read-only edit plans. Offsets and undo ownership remain on the JVM so
//! the same editor works for local files and arbitrary seekable sources.
use memchr::memmem::Finder;

const MAX_MATCHES: usize = 1_000_000;
const MAX_CHANGES: usize = 1_000_000;

fn number(data: &[u8]) -> Option<u64> {
    Some(u64::from_le_bytes(data.try_into().ok()?))
}
fn put32(out: &mut Vec<u8>, value: usize) {
    out.extend_from_slice(&(value as u32).to_le_bytes());
}

/// Non-overlapping byte matches in the original snapshot, in edit order.
/// A negative or too-large count is rejected rather than silently truncated.
pub fn matches(data: &[u8], needle_len: i32, limit: i32) -> Option<Vec<u8>> {
    let n = usize::try_from(needle_len).ok()?;
    let limit = usize::try_from(limit).ok()?;
    if n == 0 || n > data.len() {
        return None;
    }
    let (needle, hay) = data.split_at(n);
    let finder = Finder::new(needle);
    let mut at = 0;
    let mut out = Vec::new();
    while out.len() / 4 < limit {
        let Some(i) = finder.find(&hay[at..]) else {
            break;
        };
        if out.len() / 4 == MAX_MATCHES {
            return None;
        }
        let offset = at.checked_add(i)?;
        put32(&mut out, offset);
        at = offset.checked_add(n)?;
    }
    Some(out)
}

/// Encode an ordered sparse overlay as maximal contiguous writes. The
/// packet is [offset: u64, byte: u8] repeated; result is records of
/// [offset: u64, length: u32, length bytes]. No ranges may overlap.
pub fn runs(data: &[u8]) -> Option<Vec<u8>> {
    if data.len() % 9 != 0 || data.len() / 9 > MAX_CHANGES {
        return None;
    }
    let mut out = Vec::with_capacity(data.len());
    let mut previous: Option<u64> = None;
    let mut head = 0usize;
    let mut len = 0usize;
    for entry in data.chunks_exact(9) {
        let offset = number(&entry[..8])?;
        if offset >= i64::MAX as u64 || previous.is_some_and(|p| p >= offset) {
            return None;
        }
        if previous.is_none_or(|p| p + 1 != offset) {
            if len > 0 {
                out[head..head + 4].copy_from_slice(&(len as u32).to_le_bytes());
            }
            out.extend_from_slice(&offset.to_le_bytes());
            head = out.len();
            out.extend_from_slice(&[0; 4]);
            len = 0;
        }
        out.push(entry[8]);
        len += 1;
        previous = Some(offset);
    }
    if len > 0 {
        out[head..head + 4].copy_from_slice(&(len as u32).to_le_bytes());
    }
    Some(out)
}

/// Bit per byte: set if replacement differs from the original source.
/// Allows a bulk edit to skip per-byte page-cache lookups.
pub fn delta(data: &[u8]) -> Option<Vec<u8>> {
    if data.len() % 2 != 0 {
        return None;
    }
    let n = data.len() / 2;
    let (base, edit) = data.split_at(n);
    let mut out = vec![0u8; n.div_ceil(8)];
    for (i, (a, b)) in base.iter().zip(edit).enumerate() {
        if a != b {
            out[i / 8] |= 1 << (i % 8);
        }
    }
    Some(out)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn exact_matches() {
        assert_eq!(
            matches(b"aa aaaaa", 2, 3).unwrap(),
            [1, 0, 0, 0, 3, 0, 0, 0]
        );
        assert_eq!(matches(b"abaabababa", 3, 1).unwrap(), [0, 0, 0, 0]);
        assert_eq!(matches(b"xaaaa", 1, 100).unwrap(), []);
        assert!(matches(b"", 0, 1).is_none());
        assert!(matches(b"abc", 1, -1).is_none());
    }
    #[test]
    fn sparse_runs_high_offsets() {
        let mut data = Vec::new();
        for (i, v) in [(0u64, 1), (1, 2), (4, 3), (i64::MAX as u64 - 1, 4)] {
            data.extend_from_slice(&i.to_le_bytes());
            data.push(v);
        }
        let output = runs(&data).unwrap();
        assert_eq!(output.len(), 12 * 3 + 4);
        assert_eq!(&output[..14], &[0, 0, 0, 0, 0, 0, 0, 0, 2, 0, 0, 0, 1, 2]);
        assert_eq!(number(&output[27..35]), Some(i64::MAX as u64 - 1));
        assert!(runs(&[0; 18]).is_none());
        assert_eq!(runs(&[]).unwrap(), []);
    }
    #[test]
    fn bitmask_exact() {
        let a = [0, 1, 2, 3, 4, 5, 6, 7, 8, 9];
        let b = [0, 2, 2, 4, 4, 5, 7, 7, 9, 9];
        assert_eq!(delta(&[a, b].concat()).unwrap(), [0x4a, 1]);
        assert!(delta(&[2]).is_none());
    }
}
