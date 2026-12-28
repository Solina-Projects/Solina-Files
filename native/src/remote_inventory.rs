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
    indexed_plan(base, rows, false)
}

// Mode 2 appends the parent of each non-root row in input order.
// Retain mode 1 for callers expecting only the reverse removal order.
fn indexed_plan(base: &[u16], rows: &[Row], include_parents: bool) -> Option<Vec<u8>> {
    if !checked_path(base) || base == [SLASH] || rows.first()?.path != base {
        return None;
    }
    let mut nodes = HashMap::<&[u16], (usize, usize)>::new();
    let mut bytes = 0i64;
    let mut files = 0u32;
    let mut parents = Vec::new();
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
            let &(depth, index) = nodes.get(p)?;
            if rows[index].flags & 1 == 0 {
                return None;
            }
            if include_parents {
                parents.push(index as u32);
            }
            depth + 1
        };
        if depth > MAX_DEPTH || nodes.insert(&r.path, (depth, i)).is_some() {
            return None;
        }
        if !directory {
            bytes = bytes.checked_add(r.size)?;
            files = files.checked_add(1)?;
        }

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
    for id in parents {
        out.extend_from_slice(&id.to_be_bytes());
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
        2 => indexed_plan(&base, &rows, true).unwrap_or_else(|| vec![0]),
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
    fn indexed_plan_supports_interleaved_siblings() {
        let base: Vec<u16> = "/r".encode_utf16().collect();
        let rows = [
            row("/r", "r", 1, 0),
            row("/r/a", "a", 1, 0),
            row("/r/b", "b", 1, 0),
            row("/r/b/x", "x", 0, 4),
            row("/r/a/x", "x", 0, 3),
            row("/r/z", "z", 0, 5),
        ];
        let old = plan(&base, &rows).unwrap();
        let result = indexed_plan(&base, &rows, true).unwrap();
        assert_eq!(&result[..old.len()], old);
        assert_eq!(
            &result[old.len()..],
            [0u32, 0, 2, 1, 0].map(u32::to_be_bytes).concat()
        );
        assert_eq!(
            indexed_plan(&base, &rows[..1], true),
            plan(&base, &rows[..1])
        );
    }
    #[test]
    fn indexed_plan_rejects_file_parent_and_duplicate() {
        let base: Vec<u16> = "/r".encode_utf16().collect();
        for child in [row("/r/f/g", "g", 0, 1), row("/r/f", "f", 1, 0)] {
            let rows = [row("/r", "r", 1, 0), row("/r/f", "f", 0, 1), child];
            assert!(indexed_plan(&base, &rows, true).is_none());
        }
    }
    #[test]
    fn indexed_depth_boundary_keeps_each_immediate_parent() {
        let base: Vec<u16> = "/r".encode_utf16().collect();
        let mut path = String::from("/r");
        let mut rows = vec![row(&path, "r", 1, 0)];
        for _ in 0..MAX_DEPTH {
            path.push_str("/d");
            rows.push(row(&path, "d", 1, 0));
        }
        let packet = indexed_plan(&base, &rows, true).unwrap();
        let parents = &packet[17 + 4 * rows.len()..];
        assert_eq!(parents.len(), MAX_DEPTH * 4);
        for (i, id) in parents.chunks_exact(4).enumerate() {
            assert_eq!(id, (i as u32).to_be_bytes());
        }
        path.push_str("/x");
        rows.push(row(&path, "x", 0, 1));
        assert!(indexed_plan(&base, &rows, true).is_none());
    }

    #[test]
    fn indexed_totals_never_wrap() {
        let base: Vec<u16> = "/r".encode_utf16().collect();
        let mut rows = vec![row("/r", "r", 1, 0), row("/r/a", "a", 0, i64::MAX)];
        let packet = indexed_plan(&base, &rows, true).unwrap();
        assert_eq!(&packet[1..9], &i64::MAX.to_be_bytes());
        rows.push(row("/r/b", "b", 0, 1));
        assert!(indexed_plan(&base, &rows, true).is_none());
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

// Destination decisions are made against a single checked listing. They
// are advisory: publication still needs a non-replacing server operation
// when the adapter supports one.
mod conflicts {
    use super::*;
    const OVERWRITE: i32 = 0;
    const SKIP: i32 = 1;
    const BOTH: i32 = 2;
    const MAX_FILENAME: usize = 4096;

    #[derive(Debug, PartialEq)]
    enum Decision {
        Create,
        Replace,
        Skip,
        Suffix(u32),
    }

    struct Stem<'a> {
        base: &'a [u16],
        extension: &'a [u16],
    }
    impl<'a> Stem<'a> {
        fn of(name: &'a [u16], folder: bool) -> Self {
            let dot = if folder {
                None
            } else {
                name.iter().rposition(|&c| c == DOT).filter(|&i| i > 0)
            };
            let (base, extension) = name.split_at(dot.unwrap_or(name.len()));
            Self { base, extension }
        }

        // Match only the canonical decimal suffixes produced by FsUtil.
        // A server entry named "a (001).txt" must not consume slot 1.
        fn occupied(&self, name: &[u16], limit: usize) -> Option<usize> {
            let tail = name.strip_prefix(self.base)?.strip_suffix(self.extension)?;
            let digits = tail.strip_prefix(&[32, 40])?.strip_suffix(&[41])?;
            if digits.is_empty() || digits[0] == 48 {
                return None;
            }
            let mut n = 0usize;
            for &digit in digits {
                if !(48..=57).contains(&digit) {
                    return None;
                }
                n = n.checked_mul(10)?.checked_add((digit - 48) as usize)?;
                if n > limit {
                    return None;
                }
            }
            Some(n)
        }

        fn free(&self, rows: &[Row]) -> Option<u32> {
            // At most listing size candidates can be taken.
            let mut used = vec![false; rows.len() + 2];
            for row in rows {
                if let Some(slot) = self.occupied(&row.name, rows.len() + 1) {
                    used[slot] = true;
                }
            }
            let n = (1..used.len()).find(|&n| !used[n])?;
            let size = self.base.len() + self.extension.len() + 3 + n.to_string().len();
            if size > MAX_FILENAME {
                return None;
            }
            u32::try_from(n).ok()
        }
    }

    fn decide(
        base: &[u16],
        rows: &[Row],
        name: &[u16],
        folder: bool,
        policy: i32,
    ) -> Option<Decision> {
        if !matches!(policy, OVERWRITE | SKIP | BOTH)
            || !component(name)
            || !checked_path(base)
            || !listing(base, rows)
        {
            return None;
        }
        let Some(existing) = rows.iter().find(|r| r.name == name) else {
            return Some(Decision::Create);
        };
        match policy {
            SKIP => Some(Decision::Skip),
            BOTH => Some(Decision::Suffix(Stem::of(name, folder).free(rows)?)),
            OVERWRITE if existing.flags == u8::from(folder) => Some(Decision::Replace),
            _ => None,
        }
    }

    pub(super) fn process(data: &[u8], policy: i32, folder: i32) -> Option<Vec<u8>> {
        if !matches!(folder, 0 | 1) {
            return None;
        }
        let mut reader = Reader(data);
        let name = reader.string()?;
        let (base, rows) = read(reader.0)?;
        let (kind, number) = match decide(&base, &rows, &name, folder == 1, policy)? {
            Decision::Create => (1, 0),
            Decision::Replace => (2, 0),
            Decision::Skip => (3, 0),
            Decision::Suffix(n) => (4, n),
        };
        let mut out = vec![kind];
        out.extend_from_slice(&number.to_be_bytes());
        Some(out)
    }

    #[cfg(test)]
    mod tests {
        use super::*;
        fn u(value: &str) -> Vec<u16> {
            value.encode_utf16().collect()
        }
        fn row(name: &str, flags: u8) -> Row {
            Row {
                path: u(&format!("/dst/{name}")),
                name: u(name),
                flags,
                size: 1,
                modified: 0,
            }
        }
        #[test]
        fn decision_matrix() {
            for flags in 0..=7 {
                let rows = [row("a", flags)];
                for folder in [true, false] {
                    let test =
                        |name: &str, policy| decide(&u("/dst"), &rows, &u(name), folder, policy);
                    assert_eq!(test("b", SKIP), Some(Decision::Create));
                    assert_eq!(test("a", SKIP), Some(Decision::Skip));
                    assert_eq!(test("a", BOTH), Some(Decision::Suffix(1)));
                    assert_eq!(
                        test("a", OVERWRITE),
                        if flags == u8::from(folder) {
                            Some(Decision::Replace)
                        } else {
                            None
                        }
                    );
                }
            }
        }
        #[test]
        fn dot_files_folders_and_compound_extensions() {
            for (file, folder, first) in [
                (".profile", false, ".profile (1)"),
                ("archive.tar.gz", false, "archive.tar (1).gz"),
                ("بایگانی.۱۴۰۵", true, "بایگانی.۱۴۰۵ (1)"),
                ("😀.", false, "😀 (1)."),
            ] {
                let rows = [row(first, 0), row(file, 0)];
                assert_eq!(
                    decide(&u("/dst"), &rows, &u(file), folder, BOTH),
                    Some(Decision::Suffix(2))
                );
            }
        }
        #[test]
        fn holes_and_noncanonical_indices() {
            let names = [
                "a.txt",
                "a (1).txt",
                "a (3).txt",
                "a (02).txt",
                "a (-2).txt",
                "a (2).TXT",
                "a (99999999999).txt",
            ];
            let rows = names.map(|name| row(name, 0));
            assert_eq!(
                decide(&u("/dst"), &rows, &u("a.txt"), false, BOTH),
                Some(Decision::Suffix(2))
            );
        }
        #[test]
        fn reject_inconsistent_directory_before_picking() {
            let mut rows = [row("a", 0), row("b", 0)];
            let base = u("/dst");
            for name in ["..", ".", "a/b", "a\\b", "a\r", "a\n", ""] {
                assert!(decide(&base, &rows, &u(name), false, BOTH).is_none());
            }
            rows[1].path = u("/wrong/b");
            assert!(decide(&base, &rows, &u("free"), false, BOTH).is_none());
            rows[1] = row("a", 0);
            assert!(decide(&base, &rows, &u("free"), false, BOTH).is_none());
        }
        #[test]
        fn dense_sibling_set() {
            let mut rows = vec![row("doc.txt", 0)];
            rows.extend((1..10_000).rev().map(|i| row(&format!("doc ({i}).txt"), 0)));
            assert_eq!(
                decide(&u("/dst"), &rows, &u("doc.txt"), false, BOTH),
                Some(Decision::Suffix(10_000))
            );
        }
    }
}

pub fn destination(data: &[u8], policy: i32, folder: i32) -> Vec<u8> {
    conflicts::process(data, policy, folder).unwrap_or_else(|| vec![0])
}
