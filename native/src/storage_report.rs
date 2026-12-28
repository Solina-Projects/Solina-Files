//! Storage analysis over metadata only. Positions refer to the caller's
//! snapshot. Never reopen paths or follow links while building a report.
use std::cmp::Reverse;
const LIMIT: usize = 250_000;
const LARGE: i64 = 100 * 1024 * 1024;
struct Reader<'a>(&'a [u8]);
impl Reader<'_> {
    fn read<const N: usize>(&mut self) -> Option<[u8; N]> {
        let bytes = self.0.get(..N)?.try_into().ok()?;
        self.0 = &self.0[N..];
        Some(bytes)
    }
    fn long(&mut self) -> Option<i64> {
        Some(i64::from_be_bytes(self.read()?))
    }
    fn count(&mut self) -> Option<usize> {
        let n = u32::from_be_bytes(self.read()?) as usize;
        (n <= LIMIT).then_some(n)
    }
}
struct File {
    size: i64,
    time: i64,
    kind: u8,
    partial: bool,
}
#[derive(Default)]
struct Category {
    bytes: i64,
    members: Vec<usize>,
}
fn int(out: &mut Vec<u8>, n: usize) {
    out.extend_from_slice(&(n as u32).to_be_bytes())
}
fn positions(out: &mut Vec<u8>, ids: &[usize]) {
    int(out, ids.len());
    for &i in ids {
        int(out, i)
    }
}
pub fn report(data: &[u8]) -> Option<Vec<u8>> {
    let mut r = Reader(data);
    let n = r.count()?;
    let m = r.count()?;
    let cutoff = r.long()?;
    if n + m > LIMIT || r.0.len() != 18 * n + 8 * m {
        return None;
    }
    let mut files = Vec::with_capacity(n);
    for _ in 0..n {
        let size = r.long()?;
        let time = r.long()?;
        let [kind, flag] = r.read()?;
        if flag > 1 {
            return None;
        }
        files.push(File {
            size,
            time,
            kind,
            partial: flag == 1,
        });
    }
    let mut folders = Vec::with_capacity(m);
    for i in 0..m {
        folders.push((Reverse(r.long()?), i))
    }
    folders.sort_unstable();
    let mut order: Vec<_> = (0..n).collect();
    order.sort_unstable_by_key(|&i| (Reverse(files[i].size), i));
    let mut categories: Vec<Category> = Vec::new();
    let mut lookup = [None; 256];
    let mut total = 0i64;
    let mut large = 0;
    let mut old = Vec::new();
    let mut partial = Vec::new();
    for &i in &order {
        let f = &files[i];
        let size = f.size.max(0);
        total = total.checked_add(size)?;
        if size >= LARGE {
            large += 1
        }
        if (1..=cutoff).contains(&f.time) {
            old.push(i)
        }
        if f.partial {
            partial.push(i)
        }
        let group = *lookup[f.kind as usize].get_or_insert_with(|| {
            categories.push(Category::default());
            categories.len() - 1
        });
        let category = &mut categories[group];
        category.bytes += size;
        category.members.push(i);
    }
    // Stable ties retain size order for timestamps and first-seen category order.
    old.sort_by_key(|&i| files[i].time);
    categories.sort_by_key(|c| Reverse(c.bytes));
    let mut out = Vec::with_capacity(36 + 16 * n + 4 * m + 12 * categories.len());
    out.extend_from_slice(&total.to_be_bytes());
    int(&mut out, large);
    positions(&mut out, &order);
    int(&mut out, m);
    for (_, i) in folders {
        int(&mut out, i)
    }
    positions(&mut out, &old);
    positions(&mut out, &partial);
    int(&mut out, categories.len());
    for c in categories {
        out.extend_from_slice(&c.bytes.to_be_bytes());
        positions(&mut out, &c.members);
    }
    Some(out)
}
#[cfg(test)]
mod tests {
    use super::*;
    fn input(files: &[(i64, i64, u8, u8)], dirs: &[i64]) -> Vec<u8> {
        let mut d = Vec::new();
        int(&mut d, files.len());
        int(&mut d, dirs.len());
        d.extend_from_slice(&10i64.to_be_bytes());
        for &(s, t, k, p) in files {
            d.extend_from_slice(&s.to_be_bytes());
            d.extend_from_slice(&t.to_be_bytes());
            d.extend([k, p]);
        }
        for s in dirs {
            d.extend_from_slice(&s.to_be_bytes())
        }
        d
    }
    #[test]
    fn ordering_and_inclusive_boundaries() {
        let d = input(
            &[
                (1, 10, 1, 1),
                (LARGE, 10, 2, 1),
                (LARGE, 0, 1, 0),
                (-1, 11, 255, 1),
            ],
            &[4, 5, 4],
        );
        let raw = report(&d).unwrap();
        let mut expected = (LARGE * 2 + 1).to_be_bytes().to_vec();
        int(&mut expected, 2);
        positions(&mut expected, &[1, 2, 0, 3]);
        positions(&mut expected, &[1, 0, 2]);
        positions(&mut expected, &[1, 0]);
        positions(&mut expected, &[1, 0, 3]);
        int(&mut expected, 3);
        for (bytes, ids) in [(LARGE + 1, vec![2, 0]), (LARGE, vec![1]), (0, vec![3])] {
            expected.extend_from_slice(&bytes.to_be_bytes());
            positions(&mut expected, &ids)
        }
        assert_eq!(raw, expected);
    }
    #[test]
    fn reject_malformed_and_overflow() {
        let mut d = input(&[(1, 1, 0, 0)], &[2]);
        for end in 0..d.len() {
            assert!(report(&d[..end]).is_none())
        }
        d.push(0);
        assert!(report(&d).is_none());
        assert!(report(&input(&[(0, 1, 1, 2)], &[])).is_none());
        assert!(report(&input(&[(i64::MAX, 0, 0, 0), (1, 0, 1, 0)], &[])).is_none());
        assert!(report(&[255; 16]).is_none());
    }
    #[test]
    fn empty_and_folder_only() {
        assert_eq!(report(&input(&[], &[])).unwrap(), vec![0; 32]);
        assert!(report(&input(&[], &[1, 2])).is_some());
    }
}
