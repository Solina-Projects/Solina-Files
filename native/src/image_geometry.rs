//! Exact integer orthogonal transforms, without interpolation or color
//! conversion. Crop and Android Bitmap ownership stay on the JVM.
pub const MAX_PIXELS: usize = 2_097_152;
pub fn transform(
    src: &[i32],
    width: usize,
    height: usize,
    quarter: i32,
    flips: i32,
) -> Option<Vec<i32>> {
    let n = width.checked_mul(height)?;
    if width == 0
        || height == 0
        || n > MAX_PIXELS
        || n != src.len()
        || !(0..=3).contains(&quarter)
        || !(0..=3).contains(&flips)
    {
        return None;
    }
    let (dw, dh) = if quarter % 2 == 0 {
        (width, height)
    } else {
        (height, width)
    };
    let mut dst = vec![0; n];
    for y in 0..height {
        for x in 0..width {
            let (mut u, mut v) = match quarter {
                0 => (x, y),
                1 => (height - 1 - y, x),
                2 => (width - 1 - x, height - 1 - y),
                _ => (y, width - 1 - x),
            };
            if flips & 1 != 0 {
                u = dw - 1 - u;
            }
            if flips & 2 != 0 {
                v = dh - 1 - v;
            }
            dst[v * dw + u] = src[y * width + x];
        }
    }
    Some(dst)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn rotations_and_flips() {
        let a = [1, 2, 3, 4, 5, 6];
        assert_eq!(transform(&a, 3, 2, 1, 0).unwrap(), [4, 1, 5, 2, 6, 3]);
        assert_eq!(transform(&a, 3, 2, 3, 0).unwrap(), [3, 6, 2, 5, 1, 4]);
        assert_eq!(transform(&a, 3, 2, 2, 0).unwrap(), [6, 5, 4, 3, 2, 1]);
        assert_eq!(transform(&a, 3, 2, 1, 1).unwrap(), [1, 4, 2, 5, 3, 6]);
        for q in 0..4 {
            for f in 0..4 {
                let mut r = transform(&a, 3, 2, q, f).unwrap();
                r.sort();
                assert_eq!(r, a);
            }
        }
        assert!(transform(&a, usize::MAX, 2, 1, 0).is_none());
    }
}

/// Evaluate the existing Android color matrix on opaque sRGB bytes.
/// Android still builds/composes the matrix and owns alpha, color space and
/// drawing. No nonlinear transfer or premultiplied-alpha approximation.
pub fn filter(src: &[i32], matrix: &[f32]) -> Option<Vec<i32>> {
    if src.is_empty()
        || src.len() > MAX_PIXELS
        || matrix.len() != 20
        || matrix.iter().any(|n| !n.is_finite() || n.abs() > 4096.0)
        || matrix[15..20] != [0., 0., 0., 1., 0.]
    {
        return None;
    }
    let mut out = Vec::with_capacity(src.len());
    for &pixel in src {
        let v = pixel as u32;
        if v >> 24 != 255 {
            return None;
        }
        let r = ((v >> 16) & 255) as f32;
        let g = ((v >> 8) & 255) as f32;
        let b = (v & 255) as f32;
        let row = |i: usize| {
            let m = &matrix[i..i + 5];
            let x = m[0] * r + m[1] * g + m[2] * b + m[3] * 255.0 + m[4];
            ((x.clamp(0.0, 255.0) + 0.5).floor() as u32).min(255)
        };
        out.push((0xff00_0000 | (row(0) << 16) | (row(5) << 8) | row(10)) as i32);
    }
    Some(out)
}

#[cfg(test)]
mod filter_tests {
    use super::*;
    #[test]
    fn clamps_and_preserves_opacity() {
        let v = 0xff804020u32 as i32;
        let mut matrix = [
            1., 0., 0., 0., 0., 0., 1., 0., 0., 0., 0., 0., 1., 0., 0., 0., 0., 0., 1., 0.,
        ];
        assert_eq!(filter(&[v], &matrix).unwrap(), [v]);
        matrix[4] = 300.;
        matrix[9] = -300.;
        matrix[14] = 0.5;
        assert_eq!(filter(&[v], &matrix).unwrap(), [0xffff0021u32 as i32]);
        assert!(filter(&[0x00804020], &matrix).is_none());
        matrix[18] = 0.5;
        assert!(filter(&[v], &matrix).is_none());
    }
}
