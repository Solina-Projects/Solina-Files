//! Exact line diff with the existing JVM deletion-first tie break.
//! Java interns the lines, preserving UTF-16 equality (including lone surrogates).
//! Two rolling rows and one decision bit per cell replace the quadratic Int table.
const MAX_LINES: usize = 200_000;
const MAX_CELLS: usize = 64_000_000;
const SAME: u8 = 0;
const ADDED: u8 = 1;
const REMOVED: u8 = 2;

fn get_u32(bytes: &[u8], at: usize) -> Option<u32> {
    Some(u32::from_le_bytes(
        bytes.get(at..at.checked_add(4)?)?.try_into().ok()?,
    ))
}

fn exact(a: &[u32], b: &[u32]) -> Option<Vec<u8>> {
    let len = a.len().checked_add(b.len())?;
    if len > MAX_LINES {
        return None;
    }
    // A common prefix is always consumed by the legacy walk. A common suffix
    // must not be stripped: duplicate lines can change its deletion-first path.
    let prefix = a.iter().zip(b).take_while(|(l, r)| l == r).count();
    let (a, b) = (&a[prefix..], &b[prefix..]);
    let cells = a.len().checked_mul(b.len())?;
    if cells > MAX_CELLS {
        return None;
    }
    let mut out = Vec::with_capacity(len);
    out.resize(prefix, SAME);
    if a.is_empty() || b.is_empty() {
        out.resize(prefix + a.len(), REMOVED);
        out.resize(prefix + a.len() + b.len(), ADDED);
        return Some(out);
    }
    let mut bits = vec![0u8; cells.div_ceil(8)];
    let mut next = vec![0u32; b.len() + 1];
    let mut row = next.clone();
    for i in (0..a.len()).rev() {
        row[b.len()] = 0;
        for j in (0..b.len()).rev() {
            if a[i] == b[j] {
                row[j] = next[j + 1] + 1;
            } else if next[j] >= row[j + 1] {
                row[j] = next[j];
                let bit = i * b.len() + j;
                bits[bit / 8] |= 1 << (bit % 8);
            } else {
                row[j] = row[j + 1];
            }
        }
        std::mem::swap(&mut row, &mut next);
    }
    let (mut i, mut j) = (0, 0);
    while i < a.len() && j < b.len() {
        let bit = i * b.len() + j;
        if a[i] == b[j] {
            out.push(SAME);
            i += 1;
            j += 1;
        } else if bits[bit / 8] & (1 << (bit % 8)) != 0 {
            out.push(REMOVED);
            i += 1;
        } else {
            out.push(ADDED);
            j += 1;
        }
    }
    out.resize(out.len() + a.len() - i, REMOVED);
    out.resize(out.len() + b.len() - j, ADDED);
    Some(out)
}

/// Packet: left count, right count, then their interned line IDs. Output is
/// action bytes, consumed in order; no text is copied back over JNI.
pub fn diff(bytes: &[u8]) -> Option<Vec<u8>> {
    let n = get_u32(bytes, 0)? as usize;
    let m = get_u32(bytes, 4)? as usize;
    let total = n.checked_add(m)?;
    if total > MAX_LINES || bytes.len() != 8 + total * 4 {
        return None;
    }
    let ids: Vec<u32> = bytes[8..]
        .chunks_exact(4)
        .map(|p| u32::from_le_bytes(p.try_into().unwrap()))
        .collect();
    exact(&ids[..n], &ids[n..])
}

#[cfg(test)]
mod tests {
    use super::*;
    fn reference(a: &[u32], b: &[u32]) -> Vec<u8> {
        let mut dp = vec![vec![0; b.len() + 1]; a.len() + 1];
        for i in (0..a.len()).rev() {
            for j in (0..b.len()).rev() {
                dp[i][j] = if a[i] == b[j] {
                    1 + dp[i + 1][j + 1]
                } else {
                    dp[i + 1][j].max(dp[i][j + 1])
                };
            }
        }
        let (mut i, mut j) = (0, 0);
        let mut out = Vec::new();
        while i < a.len() && j < b.len() {
            if a[i] == b[j] {
                out.push(SAME);
                i += 1;
                j += 1;
            } else if dp[i + 1][j] >= dp[i][j + 1] {
                out.push(REMOVED);
                i += 1;
            } else {
                out.push(ADDED);
                j += 1;
            }
        }
        out.resize(out.len() + a.len() - i, REMOVED);
        out.resize(out.len() + b.len() - j, ADDED);
        out
    }
    #[test]
    fn exact_ties_exhaustive() {
        // Exhaustive pairs of binary words through length 6.
        let words: Vec<Vec<u32>> = (0..=6)
            .flat_map(|len| (0..1 << len).map(move |x| (0..len).map(|i| (x >> i) & 1).collect()))
            .collect();
        for a in &words {
            for b in &words {
                assert_eq!(exact(a, b).unwrap(), reference(a, b));
            }
        }
    }
    #[test]
    fn limits_and_identical_large_prefix() {
        assert!(exact(&vec![1; 9000], &vec![2; 9000]).is_none());
        assert_eq!(
            exact(&vec![1; 90_000], &vec![1; 90_000]).unwrap(),
            vec![SAME; 90_000]
        );
        assert!(diff(&[0; 7]).is_none());
        assert!(diff(&[255; 8]).is_none());
    }
}
