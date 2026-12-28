//! Archive-browser tree and selections. Preserve Java UTF-16 code units and
//! first-insertion order. This models paths for display, not extraction safety.
use std::collections::HashMap;
const MAX_ITEMS: usize = 250_000;
const MAX_ROWS: usize = 500_000;
const MAX_UNITS: usize = 12 * 1024 * 1024;

struct Reader<'a> {
    data: &'a [u8],
    at: usize,
}
impl<'a> Reader<'a> {
    fn take(&mut self, n: usize) -> Option<&'a [u8]> {
        let end = self.at.checked_add(n)?;
        let b = self.data.get(self.at..end)?;
        self.at = end;
        Some(b)
    }
    fn count(&mut self, max: usize) -> Option<usize> {
        let n = u32::from_be_bytes(self.take(4)?.try_into().ok()?) as usize;
        (n <= max).then_some(n)
    }
    fn path(&mut self) -> Option<Vec<u16>> {
        let n = self.count(65535)?;
        Some(
            self.take(n.checked_mul(2)?)?
                .chunks_exact(2)
                .map(|p| u16::from_be_bytes([p[0], p[1]]))
                .collect(),
        )
    }
    fn boolean(&mut self) -> Option<bool> {
        match self.take(1)?[0] {
            0 => Some(false),
            1 => Some(true),
            _ => None,
        }
    }
    fn end(&self) -> bool {
        self.at == self.data.len()
    }
}
fn write_path(out: &mut Vec<u8>, p: &[u16]) {
    out.extend_from_slice(&(p.len() as u32).to_be_bytes());
    for c in p {
        out.extend_from_slice(&c.to_be_bytes());
    }
}
fn normalize(input: &[u16]) -> Vec<u16> {
    let mut out = Vec::new();
    for p in input.split(|&v| v == 47 || v == 92) {
        if p.is_empty() || p == [46] {
            continue;
        }
        if !out.is_empty() {
            out.push(47);
        }
        out.extend_from_slice(p);
    }
    out
}
fn parent(p: &[u16]) -> &[u16] {
    p.iter().rposition(|&v| v == 47).map_or(&[], |i| &p[..i])
}
// Keys are lowercased once by the JVM using its Unicode tables. Comparing
// big-endian byte slices gives Java UTF-16 order without allocating strings.
pub fn order(data: &[u8]) -> Option<Vec<u8>> {
    order_keys(data)
}

// ASCII network listings use Java's case-insensitive ordering. Fold in
// place in a private packet so no per-name String allocation is needed.
pub fn network_order(data: &[u8], mode: i32) -> Option<Vec<u8>> {
    if data.len() > 32 * 1024 * 1024 {
        return None;
    }
    match mode {
        0 => order_keys(data),
        1 => {
            let mut packet = data.to_vec();
            let mut reader = Reader { data, at: 0 };
            let count = reader.count(MAX_ITEMS)?;
            for _ in 0..count {
                let units = reader.count(65535)?;
                let start = reader.at;
                reader.take(units * 2)?;
                for unit in packet[start..reader.at].chunks_exact_mut(2) {
                    if unit[0] != 0 || !unit[1].is_ascii() {
                        return None;
                    }
                    unit[1].make_ascii_lowercase();
                }
                reader.boolean()?;
            }
            if !reader.end() {
                return None;
            }
            order_keys(&packet)
        }
        _ => None,
    }
}

fn order_keys(data: &[u8]) -> Option<Vec<u8>> {
    let mut r = Reader { data, at: 0 };
    let n = r.count(MAX_ITEMS)?;
    if n > data.len() / 5 {
        return None;
    }
    let mut keys = Vec::with_capacity(n);
    for i in 0..n {
        let units = r.count(65535)?;
        let name = r.take(units * 2)?;
        keys.push((!r.boolean()?, name, i as u32));
    }
    if !r.end() {
        return None;
    }
    // The original position breaks ties, preserving archive order.
    keys.sort_unstable();
    let mut out = Vec::with_capacity(n * 4);
    for (_, _, i) in keys {
        out.extend_from_slice(&i.to_be_bytes());
    }
    Some(out)
}
#[derive(Debug, PartialEq, Eq)]
struct Row {
    path: Vec<u16>,
    source: Option<usize>,
    dir: bool,
}
struct Tree {
    index: HashMap<Vec<u16>, usize>,
    rows: Vec<Row>,
    chars: usize,
}
impl Tree {
    fn new() -> Self {
        Self {
            index: HashMap::new(),
            rows: Vec::new(),
            chars: 0,
        }
    }
    fn insert(&mut self, path: &[u16], source: Option<usize>, dir: bool) -> Option<()> {
        if let Some(&i) = self.index.get(path) {
            let existing = &mut self.rows[i];
            if existing.source.is_none() || existing.dir && !dir {
                existing.source = source;
                existing.dir = dir;
            }
        } else {
            self.chars = self.chars.checked_add(path.len())?;
            if self.rows.len() >= MAX_ROWS || self.chars > MAX_UNITS {
                return None;
            }
            self.index.insert(path.to_vec(), self.rows.len());
            self.rows.push(Row {
                path: path.to_vec(),
                source,
                dir,
            });
        }
        Some(())
    }
    fn add(&mut self, path: &[u16], source: usize, dir: bool) -> Option<()> {
        let p = normalize(path);
        if p.is_empty() {
            return Some(());
        }
        self.insert(&p, Some(source), dir)?;
        let mut ancestor = parent(&p);
        while !ancestor.is_empty() && !self.index.contains_key(ancestor) {
            self.insert(ancestor, None, true)?;
            ancestor = parent(ancestor);
        }
        Some(())
    }
    fn packet(self) -> Vec<u8> {
        let mut out = Vec::with_capacity(4 + self.chars * 2 + self.rows.len() * 8);
        out.extend_from_slice(&(self.rows.len() as u32).to_be_bytes());
        for row in self.rows {
            write_path(&mut out, &row.path);
            out.extend_from_slice(&row.source.map_or(-1, |i| i as i32).to_be_bytes());
        }
        out
    }
}
pub fn tree(data: &[u8]) -> Option<Vec<u8>> {
    let mut r = Reader { data, at: 0 };
    let n = r.count(MAX_ITEMS)?;
    let mut tree = Tree::new();
    for i in 0..n {
        let p = r.path()?;
        let dir = r.boolean()?;
        tree.add(&p, i, dir)?;
    }
    if !r.end() {
        return None;
    }
    Some(tree.packet())
}
/// Matching archive records for delete (or batch search). Return indices in
/// input order, including repeated original names. Do not select empty names.
pub fn selection(data: &[u8]) -> Option<Vec<u8>> {
    let mut r = Reader { data, at: 0 };
    let n = r.count(MAX_ITEMS)?;
    let mut selected = Vec::with_capacity(n);
    for _ in 0..n {
        let mut path = normalize(&r.path()?);
        if !path.is_empty() {
            path.push(47);
            selected.push(path);
        }
    }
    // A trailing slash makes exact and descendant queries equivalent.
    // Collapse nested prefixes so only the nearest predecessor can match.
    selected.sort_unstable();
    selected.dedup_by(|next, prev| next.starts_with(prev));
    let count = r.count(MAX_ITEMS)?;
    let mut hits = Vec::new();
    for i in 0..count {
        let mut p = normalize(&r.path()?);
        p.push(47);
        let end = selected.partition_point(|key| key <= &p);
        if end > 0 && p.starts_with(&selected[end - 1]) {
            hits.push(i);
        }
    }
    if !r.end() {
        return None;
    }
    let mut out = Vec::with_capacity(hits.len() * 4 + 4);
    out.extend_from_slice(&(hits.len() as u32).to_be_bytes());
    for i in hits {
        out.extend_from_slice(&(i as u32).to_be_bytes());
    }
    Some(out)
}
#[cfg(test)]
mod tests {
    use super::*;
    fn u(s: &str) -> Vec<u16> {
        s.encode_utf16().collect()
    }
    #[test]
    fn synth_and_explicit_keep_insertion_order() {
        let mut t = Tree::new();
        t.add(&u("a\\b//./c"), 0, false).unwrap();
        t.add(&u("a/b/"), 1, true).unwrap();
        t.add(&u("a/b"), 2, false).unwrap();
        t.add(&u("a/b"), 3, true).unwrap();
        assert_eq!(
            t.rows,
            [
                Row {
                    path: u("a/b/c"),
                    source: Some(0),
                    dir: false
                },
                Row {
                    path: u("a/b"),
                    source: Some(2),
                    dir: false
                },
                Row {
                    path: u("a"),
                    source: None,
                    dir: true
                },
            ]
        );
    }
    #[test]
    fn network_folder_priority_case_and_raw_upload_order() {
        let mut d = 5u32.to_be_bytes().to_vec();
        for (name, dir) in [("b", 0), ("A", 0), ("a", 0), ("z", 1), ("B", 0)] {
            write_path(&mut d, &u(name));
            d.push(dir);
        }
        assert_eq!(
            network_order(&d, 1).unwrap(),
            [3u32, 1, 2, 0, 4].map(u32::to_be_bytes).concat()
        );
        assert_eq!(
            network_order(&d, 0).unwrap(),
            [3u32, 1, 4, 2, 0].map(u32::to_be_bytes).concat()
        );
        assert!(network_order(&d, 2).is_none());
        for i in 0..d.len() {
            assert!(network_order(&d[..i], 1).is_none())
        }
        d.push(0);
        assert!(network_order(&d, 1).is_none());
    }
    #[test]
    fn network_ascii_mode_rejects_non_ascii_keys() {
        let mut d = 1u32.to_be_bytes().to_vec();
        write_path(&mut d, &u("سلام"));
        d.push(0);
        assert!(network_order(&d, 1).is_none());
        assert_eq!(network_order(&d, 0).unwrap(), [0; 4]);
    }
    #[test]
    fn ordering_validates_and_preserves_ties() {
        let mut d = 4u32.to_be_bytes().to_vec();
        for (name, dir) in [("b", 0), ("a", 0), ("a", 0), ("z", 1)] {
            write_path(&mut d, &u(name));
            d.push(dir);
        }
        assert_eq!(
            order(&d).unwrap(),
            [3u32, 1, 2, 0].map(u32::to_be_bytes).concat()
        );
        for i in 0..d.len() {
            assert!(order(&d[..i]).is_none());
        }
        d.push(0);
        assert!(order(&d).is_none());
    }
    #[test]
    fn overlapping_selection() {
        let mut d = 4u32.to_be_bytes().to_vec();
        for s in ["a/b", "a", "a", "ab/c"] {
            write_path(&mut d, &u(s));
        }
        d.extend_from_slice(&5u32.to_be_bytes());
        for s in ["a/c", "a/b/d", "ab", "ab/c", "ab/cd"] {
            write_path(&mut d, &u(s));
        }
        assert_eq!(
            selection(&d).unwrap(),
            [3u32, 0, 1, 3].map(u32::to_be_bytes).concat()
        );
    }
    #[test]
    fn selection_is_component_based() {
        let mut data = 1u32.to_be_bytes().to_vec();
        write_path(&mut data, &u("a"));
        data.extend_from_slice(&4u32.to_be_bytes());
        for s in ["a", "a/b", "ab", "/a/./سلام"] {
            write_path(&mut data, &u(s));
        }
        assert_eq!(
            selection(&data).unwrap(),
            [0, 0, 0, 3, 0, 0, 0, 0, 0, 0, 0, 1, 0, 0, 0, 3]
        );
        assert!(selection(&data[..data.len() - 1]).is_none());
    }
    #[test]
    fn preserve_utf16_and_parent_segments() {
        let mut t = Tree::new();
        t.add(&[0xd800, 47, 46, 46, 47, 65], 0, false).unwrap();
        assert_eq!(t.rows[0].path, [0xd800, 47, 46, 46, 47, 65]);
        assert_eq!(t.rows[2].path, [0xd800]);
        // Display normalization is not a permission check.
        assert_eq!(normalize(&u("/a/../b")), u("a/../b"));
    }
}
