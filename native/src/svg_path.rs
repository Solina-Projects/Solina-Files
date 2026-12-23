//! SVG path-data parser. Emits only absolute M/L/C/Q/Z segments; elliptical
//! arcs are approximated by cubic Béziers spanning at most a quarter turn.
use std::f64::consts::{PI, TAU};
const MAX_SEGMENTS: usize = 100_000;
const MAX_INPUT: usize = 2 * 1024 * 1024;
type Point = (f32, f32);
struct Parser<'a> {
    data: &'a [u8],
    at: usize,
    out: Vec<u8>,
    count: usize,
}
impl Parser<'_> {
    fn skip(&mut self) {
        while self
            .data
            .get(self.at)
            .is_some_and(|b| matches!(b, b' ' | b'\t' | b'\r' | b'\n' | b','))
        {
            self.at += 1;
        }
    }
    fn peek(&mut self) -> Option<u8> {
        self.skip();
        self.data.get(self.at).copied()
    }
    fn digit(&self) -> bool {
        self.data.get(self.at).is_some_and(u8::is_ascii_digit)
    }
    fn number(&mut self) -> Option<f32> {
        self.skip();
        let start = self.at;
        if matches!(self.data.get(self.at), Some(b'+' | b'-')) {
            self.at += 1;
        }
        let mut digits = 0;
        while self.digit() {
            digits += 1;
            self.at += 1;
        }
        if self.data.get(self.at) == Some(&b'.') {
            self.at += 1;
            while self.digit() {
                digits += 1;
                self.at += 1;
            }
        }
        if digits == 0 {
            return None;
        }
        if matches!(self.data.get(self.at), Some(b'e' | b'E')) {
            self.at += 1;
            if matches!(self.data.get(self.at), Some(b'+' | b'-')) {
                self.at += 1;
            }
            let exp = self.at;
            while self.digit() {
                self.at += 1;
            }
            if exp == self.at {
                return None;
            }
        }
        let v = std::str::from_utf8(self.data.get(start..self.at)?)
            .ok()?
            .parse::<f32>()
            .ok()?;
        v.is_finite().then_some(v)
    }
    fn flag(&mut self) -> Option<bool> {
        let c = self.peek()?;
        self.at += 1;
        match c {
            b'0' => Some(false),
            b'1' => Some(true),
            _ => None,
        }
    }
    fn point(&mut self, relative: bool, current: Point) -> Option<Point> {
        let x = self.number()?;
        let y = self.number()?;
        Some(if relative {
            (x + current.0, y + current.1)
        } else {
            (x, y)
        })
    }
    fn emit(&mut self, cmd: u8, pts: &[Point]) -> Option<()> {
        if self.count >= MAX_SEGMENTS || pts.iter().any(|&(x, y)| !x.is_finite() || !y.is_finite())
        {
            return None;
        }
        self.count += 1;
        self.out.push(cmd);
        for &(x, y) in pts {
            self.out.extend_from_slice(&x.to_le_bytes());
            self.out.extend_from_slice(&y.to_le_bytes());
        }
        Some(())
    }
    fn arc(
        &mut self,
        from: Point,
        to: Point,
        rx: f32,
        ry: f32,
        angle: f32,
        large: bool,
        sweep: bool,
    ) -> Option<()> {
        if from == to {
            return Some(());
        }
        let (mut rx, mut ry) = (f64::from(rx).abs(), f64::from(ry).abs());
        if rx == 0.0 || ry == 0.0 {
            return self.emit(b'L', &[to]);
        }
        let phi = f64::from(angle).rem_euclid(360.0).to_radians();
        let (sin, cos) = phi.sin_cos();
        let (x1, y1) = (f64::from(from.0), f64::from(from.1));
        let (x2, y2) = (f64::from(to.0), f64::from(to.1));
        let dx = (x1 - x2) / 2.0;
        let dy = (y1 - y2) / 2.0;
        let xp = cos * dx + sin * dy;
        let yp = -sin * dx + cos * dy;
        let scale = (xp / rx).powi(2) + (yp / ry).powi(2);
        if scale > 1.0 {
            let s = scale.sqrt();
            rx *= s;
            ry *= s;
        }
        let denom = (xp / rx).powi(2) + (yp / ry).powi(2);
        if denom == 0.0 || !denom.is_finite() {
            return None;
        }
        let sign = if large == sweep { -1.0 } else { 1.0 };
        let m = sign * ((1.0 - denom).max(0.0) / denom).sqrt();
        let cxp = m * rx * yp / ry;
        let cyp = -m * ry * xp / rx;
        let cx = cos * cxp - sin * cyp + (x1 + x2) / 2.0;
        let cy = sin * cxp + cos * cyp + (y1 + y2) / 2.0;
        let u = ((xp - cxp) / rx, (yp - cyp) / ry);
        let v = ((-xp - cxp) / rx, (-yp - cyp) / ry);
        let mut theta = u.1.atan2(u.0);
        let mut delta = (u.0 * v.1 - u.1 * v.0).atan2(u.0 * v.0 + u.1 * v.1);
        if sweep && delta < 0.0 {
            delta += TAU;
        } else if !sweep && delta > 0.0 {
            delta -= TAU;
        }
        let pieces = (delta.abs() / (PI / 2.0)).ceil().clamp(1.0, 4.0) as usize;
        let step = delta / pieces as f64;
        let map = |x: f64, y: f64| -> Point {
            (
                (cx + cos * rx * x - sin * ry * y) as f32,
                (cy + sin * rx * x + cos * ry * y) as f32,
            )
        };
        for i in 0..pieces {
            let end = theta + step;
            let (s0, c0) = theta.sin_cos();
            let (s1, c1) = end.sin_cos();
            let k = 4.0 / 3.0 * (step / 4.0).tan();
            let c1p = map(c0 - k * s0, s0 + k * c0);
            let c2p = map(c1 + k * s1, s1 - k * c1);
            let endp = if i + 1 == pieces { to } else { map(c1, s1) };
            self.emit(b'C', &[c1p, c2p, endp])?;
            theta = end;
        }
        Some(())
    }
}
pub fn parse(data: &[u8]) -> Option<Vec<u8>> {
    if data.len() > MAX_INPUT {
        return None;
    }
    let mut p = Parser {
        data,
        at: 0,
        out: vec![0; 4],
        count: 0,
    };
    let mut cmd = 0u8;
    let mut prev = 0u8;
    let mut current = (0.0f32, 0.0f32);
    let mut start = current;
    let mut cubic = current;
    let mut quad = current;
    while let Some(c) = p.peek() {
        if c.is_ascii_alphabetic() {
            if !b"MmLlHhVvCcSsQqTtAaZz".contains(&c) {
                return None;
            }
            cmd = c;
            p.at += 1;
        } else if cmd == 0 {
            return None;
        }
        let relative = cmd.is_ascii_lowercase();
        let kind = cmd.to_ascii_uppercase();
        if p.count == 0 && kind != b'M' {
            return None;
        }
        match kind {
            b'M' => {
                current = p.point(relative, current)?;
                start = current;
                p.emit(b'M', &[current])?;
                cmd = if relative { b'l' } else { b'L' };
            }
            b'L' => {
                current = p.point(relative, current)?;
                p.emit(b'L', &[current])?;
            }
            b'H' => {
                let x = p.number()?;
                current.0 = if relative { current.0 + x } else { x };
                p.emit(b'L', &[current])?;
            }
            b'V' => {
                let y = p.number()?;
                current.1 = if relative { current.1 + y } else { y };
                p.emit(b'L', &[current])?;
            }
            b'C' => {
                let a = p.point(relative, current)?;
                cubic = p.point(relative, current)?;
                current = p.point(relative, current)?;
                p.emit(b'C', &[a, cubic, current])?;
            }
            b'S' => {
                let a = if matches!(prev, b'C' | b'S') {
                    (2.0 * current.0 - cubic.0, 2.0 * current.1 - cubic.1)
                } else {
                    current
                };
                cubic = p.point(relative, current)?;
                current = p.point(relative, current)?;
                p.emit(b'C', &[a, cubic, current])?;
            }
            b'Q' => {
                quad = p.point(relative, current)?;
                current = p.point(relative, current)?;
                p.emit(b'Q', &[quad, current])?;
            }
            b'T' => {
                quad = if matches!(prev, b'Q' | b'T') {
                    (2.0 * current.0 - quad.0, 2.0 * current.1 - quad.1)
                } else {
                    current
                };
                current = p.point(relative, current)?;
                p.emit(b'Q', &[quad, current])?;
            }
            b'A' => {
                let rx = p.number()?;
                let ry = p.number()?;
                let angle = p.number()?;
                let large = p.flag()?;
                let sweep = p.flag()?;
                let end = p.point(relative, current)?;
                p.arc(current, end, rx, ry, angle, large, sweep)?;
                current = end;
            }
            b'Z' => {
                p.emit(b'Z', &[])?;
                current = start;
                cmd = 0;
            }
            _ => return None,
        }
        prev = kind;
    }
    p.out[..4].copy_from_slice(&(p.count as u32).to_le_bytes());
    Some(p.out)
}
#[cfg(test)]
mod tests {
    use super::*;
    fn f(d: &[u8], p: usize) -> f32 {
        f32::from_le_bytes(d[p..p + 4].try_into().unwrap())
    }
    #[test]
    fn compact_numbers_and_smooth_commands() {
        let p = parse(b"M+1.5-.5 l2 3 h4 v-2 C1 2 3 4 5 6 s1 2 3 4 Q10 12 13 14 t2 3 z").unwrap();
        assert_eq!(p[4], b'M');
        assert_eq!(f(&p, 5), 1.5);
        assert_eq!(f(&p, 9), -0.5);
        assert!(parse(b"M 1").is_none());
        assert!(parse(b"M0 0 Z 2").is_none());
    }
    #[test]
    fn quarter_arc_with_compact_flags() {
        let p = parse(b"M10 0 A10 10 0 01 0 10").unwrap();
        assert_eq!(p[0], 2);
        assert_eq!(p[13], b'C');
        assert!((f(&p, 14) - 10.0).abs() < 0.0001);
        assert!((f(&p, 18) - 5.522847).abs() < 0.0001);
        assert_eq!(f(&p, 30), 0.0);
        assert_eq!(f(&p, 34), 10.0);
    }
}
