//! Sort stable indices, never the FileItems or their selection state.
//! Keys use JVM-folded UTF-16 so Android and Rust agree on text ordering.
use std::cmp::Ordering;

fn digit(c: u16) -> bool {
    (48..=57).contains(&c)
}

fn number(s: &[u16]) -> (&[u16], &[u16]) {
    let end = s.iter().position(|&c| !digit(c)).unwrap_or(s.len());
    let start = s[..end].iter().position(|&c| c != 48).unwrap_or(end);
    (&s[start..end], &s[end..])
}

fn natural(mut a: &[u16], mut b: &[u16]) -> Ordering {
    while !a.is_empty() && !b.is_empty() {
        if digit(a[0]) && digit(b[0]) {
            let (x, rest_a) = number(a);
            let (y, rest_b) = number(b);
            let cmp = x.len().cmp(&y.len()).then_with(|| x.cmp(y));
            if cmp != Ordering::Equal {
                return cmp;
            }
            a = rest_a;
            b = rest_b;
        } else {
            let cmp = a[0].cmp(&b[0]);
            if cmp != Ordering::Equal {
                return cmp;
            }
            a = &a[1..];
            b = &b[1..];
        }
    }
    a.len().cmp(&b.len())
}

struct Row<'a> {
    index: i32,
    dir: bool,
    name: &'a [u16],
    extension: &'a [u16],
    value: i64,
}

// Buffer starts with the query; each following name has length and flags
// in a single descriptor. See ExplorerOrder.kt for the matching encoder.
pub fn order(
    text: &[u16],
    descriptors: &[i32],
    values: &[i64],
    query_len: usize,
    options: i32,
) -> Option<Vec<i32>> {
    if query_len > text.len() || descriptors.len() != values.len() {
        return None;
    }
    let (query, mut remaining) = text.split_at(query_len);
    let mut rows = Vec::new();
    let mode = options & 3;
    for (i, &word) in descriptors.iter().enumerate() {
        let len = (word as u32 >> 3) as usize;
        if len > remaining.len() {
            return None;
        }
        let (name, rest) = remaining.split_at(len);
        remaining = rest;
        if word & 2 != 0 && options & 16 == 0 {
            continue;
        }
        if !query.is_empty() && word & 4 == 0 && !name.windows(query.len()).any(|s| s == query) {
            continue;
        }
        let dir = word & 1 != 0;
        let extension = if mode == 3 && !dir {
            name.iter()
                .rposition(|&c| c == 46)
                .map_or(&[][..], |at| &name[at + 1..])
        } else {
            &[][..]
        };
        rows.push(Row {
            index: i as i32,
            dir,
            name,
            extension,
            value: values[i],
        });
    }
    if !remaining.is_empty() {
        return None;
    }
    rows.sort_by(|a, b| {
        if options & 8 != 0 && a.dir != b.dir {
            return b.dir.cmp(&a.dir);
        }
        let cmp = match mode {
            0 => natural(a.name, b.name),
            3 => natural(a.extension, b.extension).then_with(|| natural(a.name, b.name)),
            _ => a.value.cmp(&b.value),
        };
        if options & 4 != 0 {
            cmp.reverse()
        } else {
            cmp
        }
    });
    Some(rows.into_iter().map(|r| r.index).collect())
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn runs_do_not_overflow_and_equal_numbers_are_stable() {
        let cmp = |x: &str, y: &str| {
            natural(
                &x.encode_utf16().collect::<Vec<_>>(),
                &y.encode_utf16().collect::<Vec<_>>(),
            )
        };
        assert_eq!(cmp("x0002", "x2"), Ordering::Equal);
        assert_eq!(cmp("x0.9", "x0.10"), Ordering::Less);
        assert_eq!(cmp(&"9".repeat(90), &"1".repeat(91)), Ordering::Less);
        let text: Vec<_> = "a2a2a1".encode_utf16().collect();
        assert_eq!(
            order(&text, &[16, 16, 16], &[0; 3], 0, 0).unwrap(),
            [2, 0, 1]
        );
        assert_eq!(
            order(&text, &[16, 16, 17], &[0; 3], 0, 12).unwrap(),
            [2, 0, 1]
        );
        assert!(order(&text, &[999], &[0], 0, 0).is_none());
    }
}
