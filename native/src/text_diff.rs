//! Exact line diff with the existing JVM deletion-first tie break.
//! Both interned IDs and raw UTF-16 preserve JVM equality including lone surrogates.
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

// If every line of the shorter side is matched, the optimal walk cannot
// skip any of those lines. Taking each earliest match preserves ties even
// with repeated lines. Roll back partial output before the general case.
fn one_sided(a: &[u32], b: &[u32], out: &mut Vec<u8>) -> bool {
    let (short, long, skip) = if a.len() < b.len() {
        (a, b, ADDED)
    } else {
        (b, a, REMOVED)
    };
    let start = out.len();
    let mut matched = 0;
    for (i, line) in long.iter().enumerate() {
        if long.len() - i < short.len() - matched {
            out.truncate(start);
            return false;
        }
        if short.get(matched) == Some(line) {
            matched += 1;
            out.push(SAME);
        } else {
            out.push(skip);
        }
    }
    if matched == short.len() {
        true
    } else {
        out.truncate(start);
        false
    }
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
    let mut out = Vec::with_capacity(len);
    out.resize(prefix, SAME);
    if a.len() != b.len() && one_sided(a, b, &mut out) {
        return Some(out);
    }
    let cells = a.len().checked_mul(b.len())?;
    if cells > MAX_CELLS {
        return None;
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
    fn scattered_changes_above_cell_budget() {
        let short = vec![1; 9000];
        let long = [2, 1, 1].repeat(4500);
        for (a, b, skip) in [(&short, &long, ADDED), (&long, &short, REMOVED)] {
            assert_eq!(exact(a, b).unwrap(), [skip, SAME, SAME].repeat(4500));
        }
        let mut mixed = long;
        *mixed.last_mut().unwrap() = 3;
        assert!(exact(&short, &mixed).is_none());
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

// Operation 94 accepts two UTF-16LE buffers split at a JVM character
// offset. Borrow line contents from the packet instead of cloning strings.
#[derive(Default)]
struct Lines {
    ids: Vec<u32>,
    ends: Vec<u32>,
}

fn index_lines<'a>(
    text: &'a [u8],
    ids: &mut std::collections::HashMap<&'a [u8], u32>,
    limit: usize,
) -> Option<Lines> {
    let mut lines = Lines::default();
    let mut start = 0;
    for (i, unit) in text.chunks_exact(2).enumerate() {
        let newline = unit == [10, 0];
        let next = (i + 1) * 2;
        if !newline && next != text.len() {
            continue;
        }
        if lines.ids.len() >= limit {
            return None;
        }
        let mut end = if newline { next - 2 } else { next };
        if newline && end > start && text[end - 2..end] == [13, 0] {
            end -= 2;
        }
        let key = &text[start..end];
        let id = ids.len() as u32;
        lines.ids.push(*ids.entry(key).or_insert(id));
        lines.ends.push((next / 2) as u32);
        start = next;
    }
    Some(lines)
}

pub fn raw_diff(data: &[u8], split: i32) -> Option<Vec<u8>> {
    if data.len() > 16 * 1024 * 1024 || data.len() % 2 != 0 {
        return None;
    }
    let offset = usize::try_from(split).ok()?.checked_mul(2)?;
    let mut ids = std::collections::HashMap::new();
    let a = index_lines(data.get(..offset)?, &mut ids, MAX_LINES)?;
    let b = index_lines(data.get(offset..)?, &mut ids, MAX_LINES - a.ids.len())?;
    drop(ids);
    let ops = exact(&a.ids, &b.ids)?;
    let mut packet = Vec::with_capacity(8 + 4 * (a.ends.len() + b.ends.len()) + ops.len());
    for lines in [&a, &b] {
        packet.extend_from_slice(&(lines.ends.len() as u32).to_le_bytes());
    }
    for pos in a.ends.iter().chain(&b.ends) {
        packet.extend_from_slice(&pos.to_le_bytes());
    }
    packet.extend_from_slice(&ops);
    Some(packet)
}

#[cfg(test)]
mod raw_tests {
    use super::*;
    fn bytes(s: &str) -> Vec<u8> {
        s.encode_utf16().flat_map(u16::to_le_bytes).collect()
    }
    #[test]
    fn endings_are_relative_to_each_side() {
        let a = "a\r\n\nب\r";
        let b = "a\n\r\nب\r";
        let packet = raw_diff(&bytes(&format!("{a}{b}")), 6).unwrap();
        let mut expected = [3u32, 3, 3, 4, 6, 2, 4, 6].map(u32::to_le_bytes).concat();
        expected.extend([SAME; 3]);
        assert_eq!(packet, expected);
    }
    #[test]
    fn empty_lines_and_unpaired_surrogates() {
        assert_eq!(raw_diff(&[], 0).unwrap(), [0; 8]);
        assert_eq!(raw_diff(&bytes("\n"), 0).unwrap()[12..], [ADDED]);
        let raw = [0, 216, 1, 216];
        assert_eq!(raw_diff(&raw, 1).unwrap()[16..], [REMOVED, ADDED]);
        assert_eq!(raw_diff(&[0, 216, 0, 216], 1).unwrap()[16..], [SAME]);
    }
    #[test]
    fn large_insertion_through_utf16_packet() {
        let left = "x\n".repeat(9000);
        let right = format!("new\r\n{left}");
        let packet = raw_diff(&bytes(&format!("{left}{right}")), 18000).unwrap();
        let ops = &packet[8 + 4 * 18001..];
        assert_eq!(ops[0], ADDED);
        assert_eq!(&ops[1..], &[SAME; 9000]);
    }
    #[test]
    fn invalid_or_excessive_input() {
        assert!(raw_diff(&[0], 0).is_none());
        assert!(raw_diff(&[], 1).is_none());
        assert!(raw_diff(&[], -1).is_none());
        assert!(raw_diff(&bytes(&"\n".repeat(MAX_LINES + 1)), 1).is_none());
        assert!(raw_diff(&bytes(&("a\n".repeat(9000) + &"b\n".repeat(9000))), 18000).is_none());
    }
}
