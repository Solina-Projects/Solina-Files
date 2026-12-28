//! Stable DEX display order. UTF-16 preserves Java ordering even for
//! supplementary characters or isolated surrogate code units.
use std::borrow::Cow;

const MAX_ROWS: usize = 250_000;
const MAX_INPUT: usize = 32 * 1024 * 1024;

fn count(input: &mut &[u8]) -> Option<usize> {
    let bytes = input.get(..4)?;
    *input = &input[4..];
    Some(u32::from_be_bytes(bytes.try_into().ok()?) as usize)
}

fn units<'a>(input: &mut &'a [u8], n: usize) -> Option<&'a [u8]> {
    if n > 65535 {
        return None;
    }
    let bytes = input.get(..2 * n)?;
    *input = &input[2 * n..];
    Some(bytes)
}

// ASCII labels need only a single copy in the request. Non-ASCII keys
// come from String.lowercase() on the running Android version.
fn key<'a>(input: &mut &'a [u8]) -> Option<(&'a [u8], Cow<'a, [u8]>)> {
    let n = count(input)?;
    let raw = units(input, n)?;
    let folded = count(input)?;
    if folded == u32::MAX as usize {
        if !raw.chunks_exact(2).all(|c| c[0] == 0 && c[1].is_ascii()) {
            return None;
        }
        let lower = if raw.iter().any(u8::is_ascii_uppercase) {
            Cow::Owned(raw.to_ascii_lowercase())
        } else {
            Cow::Borrowed(raw)
        };
        Some((raw, lower))
    } else {
        Some((raw, Cow::Borrowed(units(input, folded)?)))
    }
}

pub fn order(mut input: &[u8]) -> Option<Vec<u8>> {
    if input.len() > MAX_INPUT {
        return None;
    }
    let n = count(&mut input)?;
    if n > MAX_ROWS || n > input.len() / 8 {
        return None;
    }
    let mut keys = Vec::with_capacity(n);
    for i in 0..n {
        let (raw, lower) = key(&mut input)?;
        keys.push((lower, raw, i as u32));
    }
    if !input.is_empty() {
        return None;
    }
    keys.sort_unstable();
    let mut output = Vec::with_capacity(n * 4);
    for (_, _, i) in keys {
        output.extend_from_slice(&i.to_be_bytes())
    }
    Some(output)
}

#[cfg(test)]
mod tests {
    use super::*;
    fn string(out: &mut Vec<u8>, s: &str) {
        out.extend_from_slice(&(s.encode_utf16().count() as u32).to_be_bytes());
        for c in s.encode_utf16() {
            out.extend_from_slice(&c.to_be_bytes())
        }
    }
    fn packet(names: &[&str]) -> Vec<u8> {
        let mut data = (names.len() as u32).to_be_bytes().to_vec();
        for name in names {
            string(&mut data, name);
            if name.is_ascii() {
                data.extend_from_slice(&u32::MAX.to_be_bytes())
            } else {
                string(&mut data, &name.to_lowercase())
            }
        }
        data
    }
    #[test]
    fn stable_with_original_case_as_secondary_key() {
        let data = packet(&["a", "B", "A", "a", "", "سلام", "😀", "\u{e000}"]);
        assert_eq!(
            order(&data).unwrap(),
            [4u32, 2, 0, 3, 1, 5, 6, 7].map(u32::to_be_bytes).concat()
        );
    }
    #[test]
    fn rejects_invalid_lengths_flags_and_trailing_data() {
        let mut data = packet(&["a", "آ"]);
        for end in 0..data.len() {
            assert!(order(&data[..end]).is_none())
        }
        data.push(0);
        assert!(order(&data).is_none());
        let mut flag = packet(&["a"]);
        flag[8] = 1;
        assert!(order(&flag).is_none());
        assert!(order(&u32::MAX.to_be_bytes()).is_none());
        assert_eq!(order(&[0; 4]), Some(vec![]));
    }
}
