//! Pointer hit testing in root coordinates. Pane IDs are logical identifiers,
//! independent of the physical order of panes in RTL layouts.
use std::collections::HashMap;
const MAX_SPOTS: usize = 8192;
const STRIDE: usize = 24;
struct Rect {
    left: f32,
    top: f32,
    right: f32,
    bottom: f32,
}
impl Rect {
    fn contains(&self, x: f32, y: f32) -> bool {
        x >= self.left && x < self.right && y >= self.top && y < self.bottom
    }
    fn area(&self) -> f32 {
        (self.right - self.left) * (self.bottom - self.top)
    }
}
fn int(bytes: &[u8], at: usize) -> Option<i32> {
    Some(i32::from_be_bytes(bytes.get(at..at + 4)?.try_into().ok()?))
}
fn float(bytes: &[u8], at: usize) -> Option<f32> {
    let f = f32::from_bits(int(bytes, at)? as u32);
    f.is_finite().then_some(f)
}
fn rect(bytes: &[u8]) -> Option<Rect> {
    Some(Rect {
        left: float(bytes, 8)?,
        top: float(bytes, 12)?,
        right: float(bytes, 16)?,
        bottom: float(bytes, 20)?,
    })
}
pub fn pick(bytes: &[u8]) -> Option<Vec<u8>> {
    let x = float(bytes, 0)?;
    let y = float(bytes, 4)?;
    let rows = bytes.get(8..)?;
    if rows.len() % STRIDE != 0 || rows.len() / STRIDE > MAX_SPOTS {
        return None;
    }
    // Register the union of each pane's visible bounds. A scrolled row
    // extending into a neighbouring pane must never capture that drop.
    let mut panes = HashMap::<i32, bool>::new();
    let mut fallback = None;
    for (index, row) in rows.chunks_exact(STRIDE).enumerate() {
        let kind = int(row, 0)?;
        if !(0..=2).contains(&kind) {
            return None;
        }
        if kind != 2 {
            continue;
        }
        let hit = rect(row)?.contains(x, y);
        *panes.entry(int(row, 4)?).or_default() |= hit;
        if hit && fallback.is_none() {
            fallback = Some(index);
        }
    }
    let mut best: Option<(usize, f32)> = None;
    for (index, row) in rows.chunks_exact(STRIDE).enumerate() {
        if int(row, 0)? == 2 || panes.get(&int(row, 4)?) == Some(&false) {
            continue;
        }
        let bounds = rect(row)?;
        if !bounds.contains(x, y) {
            continue;
        }
        let area = bounds.area();
        if !area.is_finite() {
            return None;
        }
        if best.is_none_or(|(_, old)| area < old) {
            best = Some((index, area));
        }
    }
    let index = best.map(|(i, _)| i).or(fallback).map_or(-1, |i| i as i32);
    Some(index.to_be_bytes().to_vec())
}
// Only lexical decisions are made here. The caller still checks canonical
// paths and permissions before any operation on the filesystem.
struct Paths<'a>(&'a [u8]);
impl<'a> Paths<'a> {
    fn take(&mut self, n: usize) -> Option<&'a [u8]> {
        let (part, rest) = self.0.split_at_checked(n)?;
        self.0 = rest;
        Some(part)
    }
    fn path(&mut self) -> Option<&'a [u8]> {
        let n = u32::from_be_bytes(self.take(4)?.try_into().ok()?) as usize;
        let mut path = self.take(n.checked_mul(2)?)?;
        while path.ends_with(&[0, 47]) {
            path = &path[..path.len() - 2];
        }
        Some(if path.is_empty() { &[0, 47] } else { path })
    }
}
fn parent(path: &[u8]) -> &[u8] {
    match path.chunks_exact(2).rposition(|v| v == [0, 47]) {
        Some(i) if i > 0 => &path[..i * 2],
        _ => &[0, 47],
    }
}
pub fn verdict(bytes: &[u8]) -> Option<Vec<u8>> {
    let mut paths = Paths(bytes);
    let dest = paths.path()?;
    let mut count = 0usize;
    let mut same = true;
    let mut recursive = false;
    while !paths.0.is_empty() {
        count += 1;
        if count > 100_000 {
            return None;
        }
        let src = paths.path()?;
        if dest == src
            || src == [0, 47] && dest.starts_with(&[0, 47])
            || dest
                .strip_prefix(src)
                .is_some_and(|tail| tail.starts_with(&[0, 47]))
        {
            recursive = true;
        }
        same &= parent(src) == dest;
    }
    Some(vec![if recursive {
        2
    } else if same && count > 0 {
        1
    } else {
        0
    }])
}
#[cfg(test)]
mod tests {
    use super::*;
    fn hit(x: f32, spots: &[(i32, i32, f32, f32)]) -> i32 {
        let mut b = x.to_be_bytes().to_vec();
        b.extend(5f32.to_be_bytes());
        for &(kind, pane, l, r) in spots {
            b.extend(kind.to_be_bytes());
            b.extend(pane.to_be_bytes());
            for v in [l, 0., r, 10.] {
                b.extend(v.to_be_bytes());
            }
        }
        i32::from_be_bytes(pick(&b).unwrap().try_into().unwrap())
    }
    #[test]
    fn pane_clipping_and_boundary() {
        let s = [
            (2, 1, 0., 50.),
            (2, 0, 50., 100.),
            (0, 1, 45., 60.),
            (0, 0, 50., 90.),
        ];
        assert_eq!(hit(49., &s), 2);
        assert_eq!(hit(50., &s), 3);
        assert_eq!(hit(90., &s), 1);
        assert_eq!(hit(100., &s), -1);
        assert!(pick(&[0; 9]).is_none());
    }
    #[test]
    fn smallest_target_and_stable_ties() {
        assert_eq!(
            hit(5., &[(1, 0, 0., 50.), (0, 0, 1., 7.), (0, 0, 1., 7.)]),
            1
        );
        assert_eq!(hit(5., &[]), -1);
    }
    #[test]
    fn path_boundaries() {
        fn packet(paths: &[&str]) -> Vec<u8> {
            let mut out = Vec::new();
            for p in paths {
                out.extend((p.encode_utf16().count() as u32).to_be_bytes());
                for u in p.encode_utf16() {
                    out.extend(u.to_be_bytes());
                }
            }
            out
        }
        for (paths, want) in [
            (vec!["/foo2", "/foo"], 0),
            (vec!["/foo/bar", "/foo/"], 2),
            (vec!["/سلام/", "/سلام/آ", "/سلام/ب"], 1),
            (vec!["/a", "/"], 2),
            (vec!["/"], 0),
        ] {
            let mut b = packet(&paths);
            assert_eq!(verdict(&b), Some(vec![want]));
            b.pop();
            assert!(verdict(&b).is_none());
        }
    }
}
