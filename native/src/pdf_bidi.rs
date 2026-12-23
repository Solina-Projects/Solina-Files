//! The PDF viewer's existing visual-to-logical line heuristic; not a full
//! Unicode bidirectional algorithm. The JVM supplies the Unicode categories.
const MAX_UNITS: usize = 100_000;
fn strong(c: u8) -> bool {
    c == b'R' || c == b'L'
}
pub fn reorder(data: &[u8], rtl: bool) -> Option<Vec<u8>> {
    if data.len() % 2 != 0 || data.len() / 2 > MAX_UNITS {
        return None;
    }
    let n = data.len() / 2;
    let mut kinds: Vec<u8> = data.chunks_exact(2).map(|p| p[0]).collect();
    if kinds.iter().any(|&c| !b"RLDN".contains(&c)) || data.chunks_exact(2).any(|p| p[1] > 1) {
        return None;
    }
    for i in 1..n.saturating_sub(1) {
        if kinds[i] == b'N' && kinds[i - 1] == b'D' && kinds[i + 1] == b'D' && data[i * 2 + 1] == 1
        {
            kinds[i] = b'D';
        }
    }
    let mut right = vec![0u8; n];
    let mut next = 0;
    for i in (0..n).rev() {
        right[i] = next;
        if strong(kinds[i]) {
            next = kinds[i];
        }
    }
    let mut resolved = vec![0u8; n];
    let mut levels = vec![0u8; n];
    let mut left = 0u8;
    let mut i = 0;
    while i < n {
        match kinds[i] {
            b'D' => {
                let mut j = i;
                while j + 1 < n && kinds[j + 1] == b'D' {
                    j += 1;
                }
                let as_ltr = if rtl {
                    left == b'L'
                } else {
                    !(right[j] == b'R' && (left == b'R' || left == 0))
                };
                resolved[i..=j].fill(if as_ltr { b'L' } else { b'R' });
                levels[i..=j].fill(if rtl || !as_ltr { 2 } else { 0 });
                i = j + 1;
            }
            b'R' | b'L' => {
                left = kinds[i];
                resolved[i] = left;
                levels[i] = if left == b'R' {
                    1
                } else if rtl {
                    2
                } else {
                    0
                };
                i += 1;
            }
            _ => i += 1,
        }
    }
    // A whole neutral run has the same two neighbors. Resolve it in one pass,
    // rather than searching left/right separately for every punctuation unit.
    i = 0;
    while i < n {
        if kinds[i] != b'N' {
            i += 1;
            continue;
        }
        let mut j = i;
        while j + 1 < n && kinds[j + 1] == b'N' {
            j += 1;
        }
        let l = if i == 0 { 0 } else { resolved[i - 1] };
        let r = if j + 1 == n { 0 } else { resolved[j + 1] };
        let dir = if l != 0 && l == r {
            l
        } else if rtl {
            b'R'
        } else {
            b'L'
        };
        levels[i..=j].fill(if dir == b'R' {
            1
        } else if rtl {
            2
        } else {
            0
        });
        i = j + 1;
    }
    let mut order: Vec<usize> = (0..n).collect();
    for level in (1..=2).rev() {
        let mut s = 0;
        while s < n {
            if levels[order[s]] < level {
                s += 1;
                continue;
            }
            let mut e = s;
            while e + 1 < n && levels[order[e + 1]] >= level {
                e += 1;
            }
            order[s..=e].reverse();
            s = e + 1;
        }
    }
    Some(
        order
            .into_iter()
            .flat_map(|i| (i as u32).to_le_bytes())
            .collect(),
    )
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn pure_and_mixed() {
        assert_eq!(
            reorder(b"R\0R\0R\0", true).unwrap(),
            [2u32, 1, 0]
                .into_iter()
                .flat_map(u32::to_le_bytes)
                .collect::<Vec<_>>()
        );
        assert_eq!(
            reorder(b"L\0L\0L\0", true).unwrap(),
            [0u32, 1, 2]
                .into_iter()
                .flat_map(u32::to_le_bytes)
                .collect::<Vec<_>>()
        );
        assert!(reorder(b"X\0", false).is_none());
        // Long all-neutral line must not cause quadratic work.
        let data = b"N\0".repeat(100_000);
        assert_eq!(reorder(&data, true).unwrap().len(), 400_000);
    }
}
