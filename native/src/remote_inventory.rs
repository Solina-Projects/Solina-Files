//! Checked remote path inventories. Protocol clients own credentials,
//! authentication and IO. Preserve exact JVM UTF-16 names, including surrogates.
use std::collections::{HashMap, HashSet};
const MAX_ROWS: usize = 50_000;
const MAX_UNITS: usize = 4_000_000;
const MAX_DEPTH: usize = 64;
const SLASH: u16 = b'/' as u16;
const BACK: u16 = b'\\' as u16;
const DOT: u16 = b'.' as u16;
type Units = Vec<u16>;
fn component(s: &[u16]) -> bool {
    !s.is_empty()
        && s.len() <= 4096
        && s != [DOT]
        && s != [DOT, DOT]
        && !s.iter().any(|&v| matches!(v, SLASH | BACK | 0 | 10 | 13))
}
fn normalized(s: &[u16]) -> Units {
    let mut stack = Vec::new();
    for p in s.split(|u| *u == SLASH || *u == BACK) {
        if p.is_empty() || p == [DOT] {
            continue;
        }
        if p == [DOT, DOT] {
            stack.pop();
        } else {
            stack.push(p);
        }
    }
    let mut out = vec![SLASH];
    for p in stack {
        if out.len() > 1 {
            out.push(SLASH);
        }
        out.extend_from_slice(p);
    }
    out
}
fn checked_path(s: &[u16]) -> bool {
    s.first() == Some(&SLASH) && (s.len() == 1 || s[1..].split(|u| *u == SLASH).all(component))
}
fn join(base: &[u16], name: &[u16]) -> Units {
    let mut out = base.to_vec();
    if out.len() > 1 {
        out.push(SLASH);
    }
    out.extend_from_slice(name);
    out
}
fn parent(s: &[u16]) -> Option<&[u16]> {
    let p = s.iter().rposition(|&x| x == SLASH)?;
    Some(&s[..p.max(1)])
}
struct Reader<'a>(&'a [u8]);
impl<'a> Reader<'a> {
    fn take(&mut self, n: usize) -> Option<&'a [u8]> {
        let (a, b) = self.0.split_at_checked(n)?;
        self.0 = b;
        Some(a)
    }
    fn i32(&mut self) -> Option<i32> {
        Some(i32::from_be_bytes(self.take(4)?.try_into().ok()?))
    }
    fn i64(&mut self) -> Option<i64> {
        Some(i64::from_be_bytes(self.take(8)?.try_into().ok()?))
    }
    fn string(&mut self) -> Option<Units> {
        let n = usize::try_from(self.i32()?).ok()?;
        if n > MAX_UNITS {
            return None;
        }
        Some(
            self.take(n.checked_mul(2)?)?
                .chunks_exact(2)
                .map(|p| u16::from_be_bytes([p[0], p[1]]))
                .collect(),
        )
    }
}
#[derive(Debug)]
struct Row {
    path: Units,
    name: Units,
    flags: u8,
    size: i64,
    modified: i64,
}
fn read(b: &[u8]) -> Option<(Units, Vec<Row>)> {
    let mut r = Reader(b);
    let base = r.string()?;
    let count = usize::try_from(r.i32()?).ok()?;
    if count > MAX_ROWS {
        return None;
    }
    let mut rows = Vec::with_capacity(count);
    let mut units = base.len();
    for _ in 0..count {
        let path = r.string()?;
        let name = r.string()?;
        units = units.checked_add(path.len())?.checked_add(name.len())?;
        if units > MAX_UNITS {
            return None;
        }
        let flags = r.take(1)?[0];
        let size = r.i64()?;
        let modified = r.i64()?;
        if flags & !7 != 0 || size < 0 {
            return None;
        }
        rows.push(Row {
            path,
            name,
            flags,
            size,
            modified,
        });
    }
    if !r.0.is_empty() {
        return None;
    }
    Some((base, rows))
}
fn listing(base: &[u16], rows: &[Row]) -> bool {
    let base = normalized(base);
    let mut seen = HashSet::with_capacity(rows.len());
    rows.iter().all(|r| {
        component(&r.name) && r.path == join(&base, &r.name) && seen.insert(r.path.as_slice())
    })
}
// A tree must include the root at index zero; parents precede children.
// The returned postorder uses only indices into the caller's original objects.
fn plan(base: &[u16], rows: &[Row]) -> Option<Vec<u8>> {
    if !checked_path(base) || base == [SLASH] || rows.first()?.path != base {
        return None;
    }
    let mut nodes = HashMap::<&[u16], (usize, bool)>::new();
    let mut bytes = 0i64;
    let mut files = 0u32;
    let mut depths = Vec::with_capacity(rows.len());
    for (i, r) in rows.iter().enumerate() {
        if r.flags & 6 != 0
            || !component(&r.name)
            || !checked_path(&r.path)
            || r.path.rsplit(|&x| x == SLASH).next()? != r.name
        {
            return None;
        }
        let directory = r.flags & 1 != 0;
        let depth = if i == 0 {
            0
        } else {
            let p = parent(&r.path)?;
            let &(depth, dir) = nodes.get(p)?;
            if !dir {
                return None;
            }
            depth + 1
        };
        if depth > MAX_DEPTH || nodes.insert(&r.path, (depth, directory)).is_some() {
            return None;
        }
        if !directory {
            bytes = bytes.checked_add(r.size)?;
            files = files.checked_add(1)?;
        }
        depths.push(depth);
        // modified timestamps are signed; unknown/zero remains valid metadata.
        let _ = r.modified;
    }
    let mut out = vec![1];
    out.extend_from_slice(&bytes.to_be_bytes());
    out.extend_from_slice(&files.to_be_bytes());
    out.extend_from_slice(&(rows.len() as u32).to_be_bytes());
    for i in (0..rows.len()).rev() {
        out.extend_from_slice(&(i as u32).to_be_bytes());
    }
    Some(out)
}
pub(crate) fn process(data: &[u8], mode: i32) -> Vec<u8> {
    let Some((base, rows)) = read(data) else {
        return vec![0];
    };
    match mode {
        0 => vec![listing(&base, &rows) as u8],
        1 => plan(&base, &rows).unwrap_or_else(|| vec![0]),
        _ => vec![0],
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    fn row(path: &str, name: &str, flags: u8, size: i64) -> Row {
        Row {
            path: path.encode_utf16().collect(),
            name: name.encode_utf16().collect(),
            flags,
            size,
            modified: 0,
        }
    }
    #[test]
    fn listing_rejects_escape_duplicate_and_delimiter() {
        let base = "/a/../سلام".encode_utf16().collect::<Vec<_>>();
        let ok = row("/سلام/x", "x", 0, 1);
        assert!(listing(&base, &[ok]));
        assert!(!listing(&base, &[row("/else/x", "x", 0, 1)]));
        assert!(!listing(&base, &[row("/سلام/x\n", "x\n", 0, 1)]));
        assert!(!listing(
            &base,
            &[row("/سلام/x", "x", 0, 1), row("/سلام/x", "x", 0, 1)]
        ));
        assert!(component(&[0xd800]));
    }
    #[test]
    fn tree_postorder_and_reject_bad_parents() {
        let base = "/root".encode_utf16().collect::<Vec<_>>();
        let rows = [
            row("/root", "root", 1, 0),
            row("/root/dir", "dir", 1, 0),
            row("/root/dir/file", "file", 0, 8),
            row("/root/other", "other", 0, 6),
        ];
        let packet = plan(&base, &rows).unwrap();
        assert_eq!(i64::from_be_bytes(packet[1..9].try_into().unwrap()), 14);
        assert_eq!(
            packet[17..]
                .chunks_exact(4)
                .map(|p| u32::from_be_bytes(p.try_into().unwrap()))
                .collect::<Vec<_>>(),
            [3, 2, 1, 0]
        );
        assert!(plan(
            &base,
            &[
                row("/root", "root", 1, 0),
                row("/root/missing/x", "x", 0, 1)
            ]
        )
        .is_none());
        assert!(plan(
            &base,
            &[row("/root", "root", 1, 0), row("/root/link", "link", 2, 1)]
        )
        .is_none());
    }
}
