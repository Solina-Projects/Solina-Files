//! Merge two directory listings and recursive comparison results. Big-endian
//! UTF-16 byte slices sort exactly like Java strings, including lone surrogates.
use std::collections::BTreeMap;
const LIMIT: usize = 200_000;
struct Reader<'a>(&'a [u8]);
impl<'a> Reader<'a> {
    fn take(&mut self, n: usize) -> Option<&'a [u8]> {
        let (head, tail) = self.0.split_at_checked(n)?;
        self.0 = tail;
        Some(head)
    }
    fn byte(&mut self) -> Option<u8> {
        Some(self.take(1)?[0])
    }
    fn count(&mut self, max: usize) -> Option<usize> {
        let n = u32::from_be_bytes(self.take(4)?.try_into().ok()?) as usize;
        (n <= max).then_some(n)
    }
    fn string(&mut self) -> Option<&'a [u8]> {
        let n = self.count(4_000_000)?;
        self.take(n * 2)
    }
}
#[derive(Clone, Copy)]
struct Item {
    index: u32,
    flags: u8,
    time: i64,
}
impl Item {
    fn hidden(self) -> bool {
        self.flags & 1 != 0
    }
    fn blocked(self) -> bool {
        self.flags & 2 != 0
    }
    fn directory(self) -> bool {
        self.flags & 4 != 0
    }
}
#[derive(Default)]
struct Row {
    left: Option<Item>,
    right: Option<Item>,
    diff: Option<u8>,
}
const ADDED: u8 = 0;
const REMOVED: u8 = 1;
const CHANGED: u8 = 2;
const SAME: u8 = 3;
const ERROR: u8 = 4;
#[repr(u8)]
#[derive(Debug, PartialEq, Eq)]
enum Status {
    SourceOnly,
    TargetOnly,
    Equal,
    Different,
    SourceNewer,
    TargetNewer,
    Pending,
    Unreadable,
}
impl Row {
    fn reduce(&mut self, d: u8) {
        if self.diff != Some(ERROR) && (d != SAME || self.diff.is_none()) {
            self.diff = Some(d);
        }
    }
    fn status(&self, failed: bool, pending: bool) -> Status {
        use Status::*;
        if failed
            || self.diff == Some(ERROR)
            || self.left.is_some_and(Item::blocked)
            || self.right.is_some_and(Item::blocked)
        {
            return Unreadable;
        }
        if pending {
            return Pending;
        }
        match (self.left, self.right, self.diff) {
            (None, Some(_), Some(ADDED)) => TargetOnly,
            (Some(_), None, Some(REMOVED)) => SourceOnly,
            (Some(a), Some(b), d) if a.directory() && b.directory() => {
                if matches!(d, None | Some(SAME)) {
                    Equal
                } else {
                    Different
                }
            }
            (Some(_), Some(_), Some(SAME)) => Equal,
            (Some(a), Some(b), Some(CHANGED)) => {
                if a.directory() || b.directory() || a.time <= 0 || b.time <= 0 || a.time == b.time
                {
                    Different
                } else if a.time > b.time {
                    SourceNewer
                } else {
                    TargetNewer
                }
            }
            _ => Unreadable,
        }
    }
}
pub fn plan(bytes: &[u8]) -> Option<Vec<u8>> {
    let mut r = Reader(bytes);
    let mode = r.byte()?;
    if mode > 3 {
        return None;
    }
    let pending = mode & 2 != 0;
    let mut rows: BTreeMap<&[u8], Row> = BTreeMap::new();
    let mut budget = LIMIT;
    for side in 0..2 {
        let count = r.count(budget)?;
        budget -= count;
        for i in 0..count {
            let name = r.string()?;
            let flags = r.byte()?;
            if flags > 7 {
                return None;
            }
            let time = i64::from_be_bytes(r.take(8)?.try_into().ok()?);
            let item = Some(Item {
                index: i as u32,
                flags,
                time,
            });
            let row = rows.entry(name).or_default();
            if side == 0 {
                row.left = item;
            } else {
                row.right = item;
            }
        }
    }
    let count = r.count(if pending { 0 } else { LIMIT })?;
    let mut failed = false;
    for _ in 0..count {
        let path = r.string()?;
        let d = r.byte()?;
        if d > ERROR {
            return None;
        }
        if path == [0, b'.'] {
            failed = true;
        }
        let end = path
            .chunks_exact(2)
            .position(|c| c == [0, b'/'])
            .map_or(path.len(), |i| i * 2);
        if let Some(row) = rows.get_mut(&path[..end]) {
            row.reduce(d);
        }
    }
    if !r.0.is_empty() {
        return None;
    }
    let mut out = Vec::with_capacity(rows.len() * 9);
    for row in rows.into_values() {
        if mode & 1 == 0
            && (row.left.is_some_and(Item::hidden) || row.right.is_some_and(Item::hidden))
        {
            continue;
        }
        for item in [row.left, row.right] {
            out.extend_from_slice(&item.map_or(u32::MAX, |v| v.index).to_be_bytes());
        }
        out.push(row.status(failed, pending) as u8);
    }
    Some(out)
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn errors_dominate_and_pending_blocks_transfer() {
        let mut row = Row {
            left: Some(Item {
                index: 0,
                flags: 0,
                time: 9,
            }),
            right: Some(Item {
                index: 0,
                flags: 0,
                time: 1,
            }),
            diff: None,
        };
        row.reduce(CHANGED);
        row.reduce(SAME);
        assert_eq!(row.status(false, false), Status::SourceNewer);
        assert_eq!(row.status(false, true), Status::Pending);
        assert_eq!(row.status(true, false), Status::Unreadable);
        row.reduce(ERROR);
        row.reduce(REMOVED);
        assert_eq!(row.status(false, false), Status::Unreadable);
    }
    #[test]
    fn rejects_incomplete_packets() {
        let b = [0; 13];
        assert_eq!(plan(&b), Some(vec![]));
        for n in 0..13 {
            assert!(plan(&b[..n]).is_none());
        }
        assert!(plan(&[0; 14]).is_none());
    }
}
