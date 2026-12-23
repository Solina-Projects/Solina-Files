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
