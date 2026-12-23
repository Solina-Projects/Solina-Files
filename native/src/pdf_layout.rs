//! Geometry and line-unit construction for PDF text selection/reading.
//! Unicode classification and ligature normalization remain JVM policy.
//! This is the viewer's existing heuristic, not a general PDF renderer.
use std::collections::HashSet;
const MAX_GLYPHS: usize = 100_000;
const MAX_WORK: usize = 16_000_000;
const MAX_PACKET: usize = 32 * 1024 * 1024;
const MARK: u32 = 1 << 8;
const HYPHEN: u32 = 1 << 9;
const SPACE: u32 = 1 << 10;

struct Reader<'a> {
    data: &'a [u8],
    at: usize,
}
impl Reader<'_> {
    fn u32(&mut self) -> Option<u32> {
        let v = u32::from_le_bytes(
            self.data
                .get(self.at..self.at.checked_add(4)?)?
                .try_into()
                .ok()?,
        );
        self.at += 4;
        Some(v)
    }
    fn f32(&mut self) -> Option<f32> {
        Some(f32::from_bits(self.u32()?))
    }
}
fn u32out(out: &mut Vec<u8>, v: u32) {
    out.extend_from_slice(&v.to_le_bytes());
}
fn f32out(out: &mut Vec<u8>, v: f32) {
    u32out(out, v.to_bits());
}
// On finite values Java Float.compare also distinguishes +/- zero.
fn min(a: f32, b: f32) -> f32 {
    if a.total_cmp(&b).is_gt() {
        b
    } else {
        a
    }
}
fn max(a: f32, b: f32) -> f32 {
    if a.total_cmp(&b).is_lt() {
        b
    } else {
        a
    }
}
fn extrema(a: [f32; 4]) -> (f32, f32) {
    (
        a.into_iter().reduce(min).unwrap(),
        a.into_iter().reduce(max).unwrap(),
    )
}
#[derive(Clone, Debug)]
struct Glyph {
    cp: u32,
    content: u32,
    l: f32,
    t: f32,
    r: f32,
    b: f32,
    u0: f32,
    u1: f32,
    vb: f32,
    size: f32,
    angle: i32,
    hyphen: bool,
    mark: bool,
    kind: u8,
    marks: Vec<u32>,
}
impl Glyph {
    fn uc(&self) -> f32 {
        (self.u0 + self.u1) / 2.0
    }
    fn width(&self) -> f32 {
        self.u1 - self.u0
    }
    fn same_box(&self, g: &Self) -> bool {
        (self.l - g.l).abs() < 0.01
            && (self.r - g.r).abs() < 0.01
            && (self.t - g.t).abs() < 0.01
            && (self.b - g.b).abs() < 0.01
    }
    fn absorb(&mut self, g: &Self) {
        self.l = min(self.l, g.l);
        self.t = min(self.t, g.t);
        self.r = max(self.r, g.r);
        self.b = max(self.b, g.b);
        self.u0 = min(self.u0, g.u0);
        self.u1 = max(self.u1, g.u1);
    }
}
#[derive(Clone, Copy)]
struct Hint {
    u: f32,
    vb: f32,
    angle: i32,
}
struct Line {
    glyphs: Vec<Glyph>,
    angle: i32,
    baseline: f32,
    size: f32,
    left: f32,
    right: f32,
    rtl: usize,
    ltr: usize,
}
impl Line {
    fn new(g: Glyph) -> Self {
        Self {
            angle: g.angle,
            baseline: g.vb,
            size: g.size,
            left: g.l,
            right: g.r,
            rtl: usize::from(g.kind == b'R'),
            ltr: usize::from(g.kind == b'L'),
            glyphs: vec![g],
        }
    }
    fn accepts(&self, g: &Glyph) -> bool {
        (g.angle - self.angle).abs() <= 2
            && (g.vb - self.baseline).abs() < 0.6 * max(g.size, self.size)
    }
    fn add(&mut self, g: Glyph) {
        let n = (self.glyphs.len() + 1) as f32;
        self.baseline += (g.vb - self.baseline) / n;
        self.size += (g.size - self.size) / n;
        self.left = min(self.left, g.l);
        self.right = max(self.right, g.r);
        self.rtl += usize::from(g.kind == b'R');
        self.ltr += usize::from(g.kind == b'L');
        self.glyphs.push(g);
    }
    fn upright(&self) -> bool {
        self.angle.abs() <= 2 && self.glyphs.len() >= 3
    }
}
#[derive(Clone, Copy, PartialEq, Eq)]
enum Align {
    Left,
    Right,
}
fn alignment(line: &Line, left: f32, right: f32, n: usize) -> Option<Align> {
    if line.angle.abs() > 2 || n < 2 {
        return None;
    }
    let tolerance = max(2.0, 0.5 * line.size);
    match (line.left - left < tolerance, right - line.right < tolerance) {
        (true, false) => Some(Align::Left),
        (false, true) => Some(Align::Right),
        _ => None,
    }
}
fn style(lines: &[Line], aligned: &[Option<Align>], rtl: bool) -> Option<Align> {
    let (mut n, mut right) = (0, 0);
    for (line, a) in lines.iter().zip(aligned) {
        let pure = if rtl {
            line.rtl > 0 && line.ltr == 0
        } else {
            line.ltr > 0 && line.rtl == 0
        };
        if line.upright() && pure {
            if let Some(a) = a {
                n += 1;
                right += usize::from(*a == Align::Right);
            }
        }
    }
    if n == 0 {
        None
    } else if right * 3 >= n * 2 {
        Some(Align::Right)
    } else if (n - right) * 3 >= n * 2 {
        Some(Align::Left)
    } else {
        None
    }
}
#[derive(Clone, Debug)]
struct Unit {
    cps: Vec<u32>,
    rect: [f32; 4],
    kind: u8,
    hyphen: bool,
}
impl Unit {
    fn glyph(g: Glyph, neutral: bool) -> Self {
        let mut cps = Vec::with_capacity(1 + g.marks.len());
        cps.push(g.cp);
        cps.extend(g.marks);
        Self {
            cps,
            rect: [g.l, g.t, g.r, g.b],
            kind: if neutral { b'N' } else { g.kind },
            hyphen: g.hyphen,
        }
    }
}
fn screen_ordered(glyphs: &[Glyph]) -> bool {
    let (mut right, mut left) = (0, 0);
    for pair in glyphs.windows(2) {
        if pair[0].kind == b'R' && pair[1].kind == b'R' {
            let step = pair[1].uc() - pair[0].uc();
            if step > 0.5 {
                right += 1;
            } else if step < -0.5 {
                left += 1;
            }
        }
    }
    right > left
}
fn order_clusters(bases: &mut [Glyph], ligatures: &HashSet<Vec<u32>>) {
    let mut i = 0;
    while i < bases.len() {
        let mut j = i + 1;
        while j < bases.len() && bases[i].same_box(&bases[j]) {
            j += 1;
        }
        if j > i + 1 && bases[i].kind == b'R' {
            let mut group = bases[i..j].to_vec();
            group.sort_by_key(|g| g.content);
            let cps: Vec<_> = group.iter().map(|g| g.cp).collect();
            if ligatures.contains(&cps) {
                group.reverse();
                bases[i..j].clone_from_slice(&group);
            } else if ligatures.contains(&cps.iter().rev().copied().collect::<Vec<_>>()) {
                bases[i..j].clone_from_slice(&group);
            }
        }
        i = j;
    }
}
fn spend(work: &mut usize, amount: usize) -> Option<()> {
    *work = work.checked_add(amount)?;
    (*work <= MAX_WORK).then_some(())
}
fn units(
    mut line: Line,
    hints: &[Hint],
    ligatures: &HashSet<Vec<u32>>,
    work: &mut usize,
) -> Option<Vec<Unit>> {
    let screen = screen_ordered(&line.glyphs);
    line.glyphs.sort_by(|a, b| {
        a.uc().total_cmp(&b.uc()).then_with(|| {
            if screen {
                b.content.cmp(&a.content)
            } else {
                a.content.cmp(&b.content)
            }
        })
    });
    let mut kept: Vec<Glyph> = Vec::with_capacity(line.glyphs.len());
    for g in line.glyphs {
        let mut merged = false;
        for o in kept.iter_mut().rev().take(4) {
            if o.cp == g.cp
                && (o.vb - g.vb).abs() < 0.8 * max(o.size, g.size)
                && !(o.same_box(&g) && o.content.abs_diff(g.content) == 1)
            {
                let narrow = min(o.width(), g.width());
                let overlap = min(o.u1, g.u1) - max(o.u0, g.u0);
                if narrow > 0.0 && overlap >= 0.7 * narrow {
                    o.absorb(&g);
                    merged = true;
                    break;
                }
            }
        }
        if !merged {
            kept.push(g);
        }
    }
    let (mut bases, marks): (Vec<_>, Vec<_>) = kept.into_iter().partition(|g| !g.mark);
    if bases.is_empty() {
        return Some(marks.into_iter().map(|g| Unit::glyph(g, true)).collect());
    }
    order_clusters(&mut bases, ligatures);
    spend(work, bases.len().checked_mul(marks.len())?)?;
    for m in marks {
        let mut best = 0;
        let mut best_d = f32::MAX;
        for (i, b) in bases.iter().enumerate() {
            let d = if m.uc() < b.u0 {
                b.u0 - m.uc()
            } else if m.uc() > b.u1 {
                m.uc() - b.u1
            } else {
                0.0
            };
            if d < best_d {
                best = i;
                best_d = d;
            }
        }
        bases[best].marks.push(m.cp);
        bases[best].absorb(&m);
    }
    let size = max(line.size, 1.0);
    // Filter the line's space hints once, then binary search each gap.
    spend(work, hints.len())?;
    let mut spaces: Vec<f32> = hints
        .iter()
        .filter(|h| (h.angle - line.angle).abs() <= 2 && (h.vb - line.baseline).abs() < 0.6 * size)
        .map(|h| h.u)
        .collect();
    spaces.sort_by(f32::total_cmp);
    let mut out = Vec::with_capacity(bases.len() * 2);
    let mut prev: Option<(f32, f32, f32, f32, f32)> = None;
    for g in bases {
        if let Some((u1, r, t, b, _l)) = prev {
            let gap = g.u0 - u1;
            let spaced = gap > 0.18 * size
                || (gap > 0.04 * size && {
                    let low = u1 - 0.05 * size;
                    let high = g.u0 + 0.05 * size;
                    let at = spaces.partition_point(|u| *u < low);
                    spaces.get(at).is_some_and(|u| *u <= high)
                });
            if spaced {
                out.push(Unit {
                    cps: vec![32],
                    rect: [min(r, g.l), min(t, g.t), max(r, g.l), max(b, g.b)],
                    kind: b'N',
                    hyphen: false,
                });
            }
        }
        prev = Some((g.u1, g.r, g.t, g.b, g.l));
        out.push(Unit::glyph(g, false));
    }
    Some(out)
}
fn line_direction(units: &[Unit], default: bool) -> bool {
    let r = units.iter().any(|u| u.kind == b'R');
    let l = units.iter().any(|u| u.kind == b'L');
    match (r, l) {
        (true, false) => true,
        (false, true) => false,
        _ => default,
    }
}
/// Packet: count, ligature count, each codepoint sequence, then 52-byte glyph
/// rows: cp, source index, flags+kind, rounded angle, nine floats.
pub fn layout(data: &[u8]) -> Option<Vec<u8>> {
    let mut p = Reader { data, at: 0 };
    let count = p.u32()? as usize;
    let lig_count = p.u32()? as usize;
    if count > MAX_GLYPHS || lig_count > 4096 {
        return None;
    }
    let mut ligatures = HashSet::new();
    for _ in 0..lig_count {
        let n = p.u32()? as usize;
        if !(2..=64).contains(&n) {
            return None;
        }
        let cps = (0..n)
            .map(|_| p.u32().filter(|c| *c <= 0x10ffff))
            .collect::<Option<Vec<_>>>()?;
        ligatures.insert(cps);
    }
    if data.len().checked_sub(p.at)? != count.checked_mul(52)? {
        return None;
    }
    let mut lines: Vec<Line> = Vec::new();
    let mut hints = Vec::new();
    let (mut rtl, mut ltr) = (0, 0);
    let mut previous = None;
    for _ in 0..count {
        let cp = p.u32()?;
        let content = p.u32()?;
        let flags = p.u32()?;
        let angle = p.u32()? as i32;
        let kind = flags as u8;
        if cp > 0x10ffff
            || !b"RLDN".contains(&kind)
            || flags & !(255 | MARK | HYPHEN | SPACE) != 0
            || !(-180..=180).contains(&angle)
            || previous.is_some_and(|prev| content <= prev)
        {
            return None;
        }
        previous = Some(content);
        let (l, t, r, b, ox, oy, mut size, dx, dy) = (
            p.f32()?,
            p.f32()?,
            p.f32()?,
            p.f32()?,
            p.f32()?,
            p.f32()?,
            p.f32()?,
            p.f32()?,
            p.f32()?,
        );
        if [l, t, r, b, ox, oy, dx, dy]
            .iter()
            .any(|v| !v.is_finite() || v.abs() > 1e8)
            || size.is_infinite()
            || size.abs() > 1e8
            || (dx == 0.0 && dy == 0.0)
        {
            return None;
        }
        let vb = -ox * dy + oy * dx;
        if flags & SPACE != 0 {
            let width = ((r - l) * dx + (b - t) * dy).abs();
            if width
                > 0.1
                    * if size.is_nan() || size < 0.5 {
                        10.0
                    } else {
                        size
                    }
            {
                hints.push(Hint {
                    u: (l + r) / 2.0 * dx + (t + b) / 2.0 * dy,
                    vb,
                    angle,
                });
            }
            continue;
        }
        let (u0, u1) = extrema([
            l * dx + t * dy,
            r * dx + t * dy,
            l * dx + b * dy,
            r * dx + b * dy,
        ]);
        if size.is_nan() || size < 0.5 {
            let (v0, v1) = extrema([
                -l * dy + t * dx,
                -r * dy + t * dx,
                -l * dy + b * dx,
                -r * dy + b * dx,
            ]);
            size = max((v1 - v0) * 0.8, 1.0);
        }
        rtl += usize::from(kind == b'R');
        ltr += usize::from(kind == b'L');
        let g = Glyph {
            cp,
            content,
            l: min(l, r),
            t: min(t, b),
            r: max(l, r),
            b: max(t, b),
            u0,
            u1,
            vb,
            size,
            angle,
            hyphen: flags & HYPHEN != 0,
            mark: flags & MARK != 0,
            kind,
            marks: Vec::new(),
        };
        if let Some(target) = lines.iter_mut().rev().take(3).find(|line| line.accepts(&g)) {
            target.add(g);
        } else {
            lines.push(Line::new(g));
        }
    }
    let page_rtl = rtl > 0 && rtl >= ltr;
    let upright: Vec<_> = lines.iter().filter(|l| l.upright()).collect();
    let left = upright.iter().map(|l| l.left).reduce(min).unwrap_or(0.0);
    let right = upright.iter().map(|l| l.right).reduce(max).unwrap_or(0.0);
    let aligned: Vec<_> = lines
        .iter()
        .map(|line| alignment(line, left, right, upright.len()))
        .collect();
    let rtl_style = style(&lines, &aligned, true);
    let ltr_style = style(&lines, &aligned, false);
    let mut work = 0;
    let mut out = Vec::new();
    u32out(&mut out, lines.len() as u32);
    for (line, a) in lines.into_iter().zip(aligned) {
        let fallback = match a {
            None => page_rtl,
            Some(a) if rtl_style == Some(a) && ltr_style != Some(a) => true,
            Some(a) if ltr_style == Some(a) && rtl_style != Some(a) => false,
            Some(a) if rtl_style.is_some() && rtl_style != Some(a) && ltr_style.is_none() => false,
            Some(a) if ltr_style.is_some() && ltr_style != Some(a) && rtl_style.is_none() => true,
            _ => page_rtl,
        };
        let units = units(line, &hints, &ligatures, &mut work)?;
        u32out(&mut out, u32::from(line_direction(&units, fallback)));
        u32out(&mut out, units.len() as u32);
        for u in units {
            if out
                .len()
                .checked_add(28)?
                .checked_add(u.cps.len().checked_mul(4)?)?
                > MAX_PACKET
            {
                return None;
            }
            u32out(&mut out, u.kind as u32);
            u32out(&mut out, u32::from(u.hyphen));
            for v in u.rect {
                f32out(&mut out, v);
            }
            u32out(&mut out, u.cps.len() as u32);
            for cp in u.cps {
                u32out(&mut out, cp);
            }
        }
    }
    Some(out)
}
#[cfg(test)]
mod tests {
    use super::*;
    fn row(out: &mut Vec<u8>, cp: u32, i: u32, flags: u32, x: f32, y: f32) {
        for v in [cp, i, flags, 0] {
            u32out(out, v);
        }
        for v in [x, y, x + 6.0, y + 10.0, x, y + 10.0, 10.0, 1.0, 0.0] {
            f32out(out, v);
        }
    }
    #[test]
    fn layout_spacing_and_line_direction() {
        let mut out = Vec::new();
        u32out(&mut out, 3);
        u32out(&mut out, 0);
        row(&mut out, 65, 0, b'L' as u32, 0.0, 0.0);
        row(&mut out, 66, 1, b'L' as u32, 10.0, 0.0);
        row(&mut out, 0x628, 2, b'R' as u32, 0.0, 20.0);
        let got = layout(&out).unwrap();
        let mut p = Reader { data: &got, at: 0 };
        assert_eq!(p.u32(), Some(2));
        assert_eq!(p.u32(), Some(0));
        assert_eq!(p.u32(), Some(3));
        assert!(layout(&out[..out.len() - 1]).is_none());
    }
    #[test]
    fn rejects_nonfinite_and_nonunique_ids() {
        let mut out = Vec::new();
        u32out(&mut out, 2);
        u32out(&mut out, 0);
        row(&mut out, 65, 0, b'L' as u32, 0.0, 0.0);
        row(&mut out, 66, 0, b'L' as u32, 1.0, 0.0);
        assert!(layout(&out).is_none());
    }
}
