//! Analyze a batch without touching the filesystem. Names are borrowed UTF-16BE
//! slices. Android supplies lowercase keys so its Unicode tables remain authoritative.
use std::collections::{HashMap, HashSet};
type Name<'a> = &'a [u8];
struct Reader<'a>(Name<'a>);
impl<'a> Reader<'a> {
    fn take(&mut self, n: usize) -> Option<Name<'a>> {
        let part = self.0.get(..n)?;
        self.0 = &self.0[n..];
        Some(part)
    }
    fn count(&mut self, max: usize) -> Option<usize> {
        let n = u32::from_be_bytes(self.take(4)?.try_into().ok()?) as usize;
        (n <= max).then_some(n)
    }
    fn name(&mut self) -> Option<Name<'a>> {
        let n = self.count(65535)?;
        self.take(n * 2)
    }
}
const DUPLICATE: u8 = 1;
const EXISTS: u8 = 2;
const CYCLE: u8 = 3;
struct Row<'a> {
    source: Name<'a>,
    target: Option<Name<'a>>,
}

// Visit each connected component once. A chain ending at a free name
// must not be presented as a swap. Equal endpoint sets imply a cycle.
fn mark_cycles(rows: &[Row], status: &mut [u8]) {
    let mut owners: HashMap<Name, Vec<usize>> = HashMap::new();
    for (i, row) in rows.iter().enumerate() {
        if status[i] != 0 {
            continue;
        }
        if let Some(target) = row.target {
            owners.entry(row.source).or_default().push(i);
            owners.entry(target).or_default().push(i);
        }
    }
    let mut seen = vec![false; rows.len()];
    let mut pending = Vec::new();
    let mut group = Vec::new();
    for start in 0..rows.len() {
        if seen[start] || status[start] != 0 || rows[start].target.is_none() {
            continue;
        }
        pending.push(start);
        group.clear();
        let mut sources = HashSet::new();
        let mut targets = HashSet::new();
        while let Some(i) = pending.pop() {
            if std::mem::replace(&mut seen[i], true) {
                continue;
            }
            let row = &rows[i];
            let Some(target) = row.target else { continue };
            group.push(i);
            sources.insert(row.source);
            targets.insert(target);
            for name in [row.source, target] {
                if let Some(indices) = owners.remove(name) {
                    pending.extend(indices)
                }
            }
        }
        if group.len() > 1 && sources == targets {
            for &i in &group {
                status[i] = CYCLE
            }
        }
    }
}

pub fn analyze(data: &[u8]) -> Option<Vec<u8>> {
    if data.len() > 32 * 1024 * 1024 {
        return None;
    }
    let mut r = Reader(data);
    let n = r.count(250_000)?;
    let m = r.count(250_000)?;
    if r.0.len() < n * 9 + m * 8 {
        return None;
    }
    let mut vacated = HashSet::new();
    let mut occupied = HashSet::new();
    let mut counts = HashMap::new();
    let mut rows = Vec::with_capacity(n);
    for _ in 0..n {
        let raw = r.name()?;
        let source = r.name()?;
        let target = match r.take(1)?[0] {
            0 => {
                occupied.insert(source);
                None
            }
            1 => {
                vacated.insert(raw);
                let name = r.name()?;
                *counts.entry(name).or_insert(0usize) += 1;
                Some(name)
            }
            _ => return None,
        };
        rows.push(Row { source, target });
    }
    for _ in 0..m {
        let raw = r.name()?;
        let folded = r.name()?;
        // Exact spelling is important on case-sensitive storage.
        if !vacated.contains(raw) {
            occupied.insert(folded);
        }
    }
    if !r.0.is_empty() {
        return None;
    }
    let mut status = vec![0; n];
    for (i, row) in rows.iter().enumerate() {
        if let Some(target) = row.target {
            status[i] = if counts.get(target).copied()? > 1 {
                DUPLICATE
            } else if occupied.contains(target) {
                EXISTS
            } else {
                0
            };
        }
    }
    drop(counts);
    drop(occupied);
    drop(vacated);
    mark_cycles(&rows, &mut status);
    Some(status)
}

#[cfg(test)]
mod tests {
    use super::*;
    fn name(d: &mut Vec<u8>, s: &str) {
        d.extend_from_slice(&(s.encode_utf16().count() as u32).to_be_bytes());
        for c in s.encode_utf16() {
            d.extend_from_slice(&c.to_be_bytes())
        }
    }
    fn packet(rows: &[(&str, Option<&str>)], existing: &[&str]) -> Vec<u8> {
        let mut d = (rows.len() as u32).to_be_bytes().to_vec();
        d.extend_from_slice(&(existing.len() as u32).to_be_bytes());
        for (src, dst) in rows {
            name(&mut d, src);
            name(&mut d, &src.to_lowercase());
            d.push(dst.is_some() as u8);
            if let Some(t) = dst {
                name(&mut d, &t.to_lowercase())
            }
        }
        for item in existing {
            name(&mut d, item);
            name(&mut d, &item.to_lowercase())
        }
        d
    }
    #[test]
    fn swaps_chains_and_case_only_changes() {
        let d = packet(
            &[
                ("a", Some("B")),
                ("b", Some("c")),
                ("c", Some("a")),
                ("d", Some("e")),
                ("e", Some("f")),
                ("x", Some("X")),
            ],
            &["a", "b", "c", "d", "e", "x"],
        );
        assert_eq!(analyze(&d).unwrap(), [3, 3, 3, 0, 0, 0]);
    }
    #[test]
    fn duplicate_precedes_occupied_and_exact_vacancy() {
        let d = packet(
            &[
                ("a", Some("y")),
                ("b", Some("Y")),
                ("c", Some("A")),
                ("d", None),
                ("e", Some("D")),
            ],
            &["y", "a", "A"],
        );
        assert_eq!(analyze(&d).unwrap(), [1, 1, 2, 0, 2]);
    }
    #[test]
    fn malformed_packet_never_returns_partial_decisions() {
        let mut d = packet(&[("a", Some("نام"))], &["b"]);
        for end in 0..d.len() {
            assert!(analyze(&d[..end]).is_none())
        }
        d.push(0);
        assert!(analyze(&d).is_none());
        d.pop();
        d[20] = 2;
        assert!(analyze(&d).is_none());
        assert!(analyze(&[255; 8]).is_none());
    }
}
