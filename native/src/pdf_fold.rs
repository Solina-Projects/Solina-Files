//! Search normalization for common Persian, Arabic and ASCII PDF pages.
//! Every emitted UTF-16 unit carries its original page offset. Delegate an
//! entire page to Android if it needs the full Unicode normalization tables.
fn arabic(c: u16) -> bool {
    matches!(c,0x620..=0x63f|0x641..=0x64a|0x66e..=0x66f|0x671..=0x6d3|0x6d5|0x6e5..=0x6e6|0x6ee..=0x6ef|0x6fa..=0x6fc|0x6ff)
}

fn normalize(c: u16) -> u16 {
    match c {
        0x622 | 0x623 | 0x625 | 0x671..=0x673 => 0x627,
        0x624 => 0x648,
        0x626 | 0x649 | 0x64a | 0x6cd | 0x6d0 => 0x6cc,
        0x643 | 0x6aa => 0x6a9,
        0x629 | 0x6d5 | 0x6c0..=0x6c2 | 0x6be => 0x647,
        0x6d3 => 0x6d2,
        0x660..=0x669 => 48 + c - 0x660,
        0x6f0..=0x6f9 => 48 + c - 0x6f0,
        0x66b => 46,
        0x66c | 0x60c => 44,
        0x61b => 59,
        0x61f => 63,
        0x66a => 37,
        0xab | 0xbb | 0x201c..=0x201f => 34,
        0x2018..=0x201b => 39,
        0x2010..=0x2015 | 0x2212 => 45,
        _ => c,
    }
}

pub fn fold(data: &[u8], flags: i32, count: i32) -> Option<Vec<u8>> {
    if !(0..=3).contains(&flags) || !(0..=65536).contains(&count) {
        return None;
    }
    let split = count as usize * 4;
    let text = data.get(split..)?;
    if text.len() % 2 != 0 || text.len() > 2_000_000 {
        return None;
    }
    let mut breaks = data[..split]
        .chunks_exact(4)
        .map(|b| u32::from_le_bytes(b.try_into().unwrap()) as usize)
        .peekable();
    let exact = flags & 2 != 0;
    let mut out = Vec::with_capacity(text.len() * 3);
    let mut last = 32;
    let mut before_space = 32;
    let mut skip = false;
    for (i, pair) in text.chunks_exact(2).enumerate() {
        if skip {
            skip = false;
            continue;
        }
        while breaks.peek().is_some_and(|&n| n < i) {
            breaks.next();
        }
        let c = u16::from_le_bytes([pair[0], pair[1]]);
        if matches!(c, 0xd800..=0xdfff) {
            return None;
        }
        if breaks.peek() == Some(&i) && text.get(i * 2 + 2..i * 2 + 4) == Some(&[10, 0]) {
            skip = true;
            continue;
        }
        let unit = match c {
            0x200b..=0x200f | 0x61c | 0xad | 0xfeff | 0x640 | 0x202a..=0x202e | 0x2066..=0x2069 => {
                continue
            }
            9..=13
            | 28..=32
            | 0xa0
            | 0x1680
            | 0x2000..=0x200a
            | 0x2028
            | 0x2029
            | 0x202f
            | 0x205f
            | 0x3000 => {
                if last == 32 {
                    continue;
                }
                before_space = last;
                32
            }
            _ if !exact && mark(c) => continue,
            0x675..=0x678 if !exact => return None, // decomposes into two letters
            65..=90 if flags & 1 == 0 => c + 32,
            0..=127 | 0xab | 0xbb | 0x600..=0x6ff | 0x2010..=0x2015 | 0x2018..=0x201f | 0x2212 => {
                if exact {
                    c
                } else {
                    normalize(c)
                }
            }
            _ => return None,
        };
        if !exact && last == 32 && arabic(before_space) && arabic(unit) {
            out.truncate(out.len() - 6);
        }
        out.extend_from_slice(&unit.to_le_bytes());
        out.extend_from_slice(&(i as u32).to_le_bytes());
        last = unit;
    }
    Some(out)
}

fn mark(c: u16) -> bool {
    matches!(c, 0x610..=0x61a | 0x64b..=0x65f | 0x670 | 0x6d6..=0x6dc |
 0x6df..=0x6e4 | 0x6e7..=0x6e8 | 0x6ea..=0x6ed)
}

// A boundary can be adjacent to a skipped soft break. Unknown source
// characters there require Android's Character tables.
fn boundary(c: u16) -> Option<bool> {
    match c {
        0..=127 => Some(!(c as u8).is_ascii_alphanumeric()),
        0x600..=0x6ff => {
            Some(!(arabic(c) || mark(c) || matches!(c,0x640|0x660..=0x669|0x6f0..=0x6f9)))
        }
        0xa0
        | 0xab
        | 0xad
        | 0xbb
        | 0x1680
        | 0x2000..=0x200f
        | 0x2010..=0x2015
        | 0x2018..=0x201f
        | 0x2028..=0x202f
        | 0x205f
        | 0x2066..=0x2069
        | 0x2212
        | 0x3000
        | 0xfeff => Some(true),
        _ => None,
    }
}

/// Packet: break offsets, page UTF-16, already normalized query UTF-16.
/// Return only original [start,end) ranges across JNI.
pub fn search(data: &[u8], flags: i32, count: i32) -> Option<Vec<u8>> {
    let n = u32::from_le_bytes(data.get(..4)?.try_into().ok()?) as usize;
    if !(1..=65536).contains(&n) || !(0..=7).contains(&flags) {
        return None;
    }
    let payload = &data[4..];
    let split = payload.len().checked_sub(n * 2)?;
    let records = fold(&payload[..split], flags & 3, count)?;
    let page = &payload[count as usize * 4..split];
    let unit = |i: usize| u16::from_le_bytes([page[i * 2], page[i * 2 + 1]]);
    let offset =
        |i: usize| u32::from_le_bytes(records[i * 6 + 2..i * 6 + 6].try_into().unwrap()) as usize;
    let decode = |r: &[u8]| u16::from_le_bytes([r[0], r[1]]);
    let needle: Vec<_> = payload[split..].chunks_exact(2).map(decode).collect();
    let mut out = Vec::new();
    let mut previous_end = 0;
    crate::text_codec::matches(records.chunks_exact(6).map(decode), &needle, |at| {
        let start = offset(at);
        // Consecutive exact matches can share the same run of trailing marks.
        let mut end = previous_end.max(offset(at + n - 1) + 1);
        while end < page.len() / 2 {
            let c = unit(end);
            if !mark(c) && c != 0x640 {
                break;
            }
            end += 1;
        }
        previous_end = end;
        if flags & 4 != 0
            && ((start > 0 && !boundary(unit(start - 1))?)
                || (end < page.len() / 2 && !boundary(unit(end))?))
        {
            return Some(());
        }
        if out.len() >= 8_000_000 {
            return None;
        }
        out.extend_from_slice(&(start as u32).to_le_bytes());
        out.extend_from_slice(&(end as u32).to_le_bytes());
        Some(())
    })?;
    Some(out)
}

#[cfg(test)]
mod tests {
    use super::*;
    fn run(s: &str, flags: i32) -> Vec<(u16, u32)> {
        let data = s
            .encode_utf16()
            .flat_map(u16::to_le_bytes)
            .collect::<Vec<_>>();
        fold(&data, flags, 0)
            .unwrap()
            .chunks_exact(6)
            .map(|b| {
                (
                    u16::from_le_bytes([b[0], b[1]]),
                    u32::from_le_bytes(b[2..].try_into().unwrap()),
                )
            })
            .collect()
    }
    #[test]
    fn indices_after_squeeze() {
        assert_eq!(run(" كِ  ي۲", 0), vec![(0x6a9, 1), (0x6cc, 5), (50, 6)]);
        assert_eq!(run("A  ك", 3), vec![(65, 0), (32, 1), (0x643, 3)]);
    }
    #[test]
    fn invalid_or_unsupported() {
        for b in [&[0u8][..], &[0, 0xd8], &[0x75, 6], &[0xe9, 0]] {
            assert!(fold(b, 0, 0).is_none());
        }
        assert!(fold(&[], 0, 1).is_none());
        assert!(fold(&[], 4, 0).is_none());
    }
}

#[cfg(test)]
mod search_tests {
    use super::*;
    fn find(page: &str, q: &str, flags: i32) -> Vec<(u32, u32)> {
        let mut data = (q.encode_utf16().count() as u32).to_le_bytes().to_vec();
        data.extend(
            page.encode_utf16()
                .chain(q.encode_utf16())
                .flat_map(u16::to_le_bytes),
        );
        search(&data, flags, 0)
            .unwrap()
            .chunks_exact(8)
            .map(|r| {
                (
                    u32::from_le_bytes(r[..4].try_into().unwrap()),
                    u32::from_le_bytes(r[4..].try_into().unwrap()),
                )
            })
            .collect()
    }
    #[test]
    fn original_ranges() {
        assert_eq!(find("!كِ يـَ!", "کی", 4), vec![(1, 7)]);
        assert_eq!(find("aAa aa", "aa", 4), vec![(4, 6)]);
        assert_eq!(find("aaaaa", "aa", 0), vec![(0, 2), (2, 4)]);
    }
    #[test]
    fn exact_mark_runs() {
        assert_eq!(find("ِِِ", "ِ", 2), vec![(0, 3), (1, 3), (2, 3)]);
    }
    #[test]
    fn reject_invalid_packets() {
        for size in 0..12 {
            assert!(search(&vec![0; size], 0, 0).is_none());
        }
        assert!(search(&[1, 0, 0, 0, 65, 0], 0, 1).is_none());
        assert!(search(&[1, 0, 0, 0, 65, 0], 8, 0).is_none());
    }
}
