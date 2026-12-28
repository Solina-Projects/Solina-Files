//! UTF-16 transforms shared by the Android resource and Smali editors.
//! Keep raw units intact, including isolated surrogates in unfinished edits.
const MAX_TEXT: usize = 8_000_000;
const AMP: u16 = 38;
const SLASH: u16 = 92;
const QUOTE: u16 = 34;

pub fn escape_attribute(input: &[u16], single: bool) -> Option<Vec<u16>> {
    let mut out = Vec::with_capacity(input.len());
    for &unit in input {
        let entity = match unit {
            AMP => "&amp;",
            60 => "&lt;",
            62 => "&gt;",
            QUOTE => "&quot;",
            39 if single => "&apos;",
            10 => "&#10;",
            13 => "&#13;",
            9 => "&#9;",
            _ => {
                if out.len() == MAX_TEXT {
                    return None;
                }
                out.push(unit);
                continue;
            }
        };
        if entity.len() > MAX_TEXT - out.len() {
            return None;
        }
        out.extend(entity.encode_utf16());
    }
    Some(out)
}

fn ascii_digit(unit: u16, base: u32) -> Option<u32> {
    char::from_u32(u32::from(unit))?.to_digit(base)
}

fn named(entity: &[u16]) -> Option<char> {
    match entity {
        [97, 109, 112] => Some('&'),
        [108, 116] => Some('<'),
        [103, 116] => Some('>'),
        [113, 117, 111, 116] => Some('"'),
        [97, 112, 111, 115] => Some('\''),
        _ => None,
    }
}

// A non-ASCII digit may be accepted by Character.digit on Android. Defer
// those rare numeric references rather than silently changing the value.
fn numeric(entity: &[u16]) -> Result<Option<char>, ()> {
    let (radix, rest) = if let Some(hex) = entity.strip_prefix(&[120]) {
        (16, hex)
    } else {
        (10, entity)
    };
    let digits = rest.strip_prefix(&[43]).unwrap_or(rest);
    let mut code = 0;
    for &unit in digits {
        if unit > 127 {
            return Err(());
        }
        let Some(n) = ascii_digit(unit, radix) else {
            return Ok(None);
        };
        code = code * radix + n;
        if code > 0x10ffff {
            return Ok(None);
        }
    }
    Ok(if code == 0 {
        None
    } else {
        char::from_u32(code)
    })
}

pub fn decode_attribute(input: &[u16]) -> Option<Vec<u16>> {
    let mut out = Vec::with_capacity(input.len());
    let mut i = 0;
    while i < input.len() {
        if input[i] == AMP {
            let suffix = &input[i + 1..input.len().min(i + 16)];
            if let Some(end) = suffix.iter().position(|&c| c == 59) {
                let entity = &suffix[..end];
                let value = if let Some(digits) = entity.strip_prefix(&[35]) {
                    numeric(digits).ok()?
                } else {
                    named(entity)
                };
                if let Some(c) = value {
                    out.extend_from_slice(c.encode_utf16(&mut [0; 2]));
                    i += end + 2;
                    continue;
                }
            }
        }
        out.push(input[i]);
        i += 1;
    }
    Some(out)
}

fn hex_unit(input: &[u16]) -> Result<Option<u16>, ()> {
    let Some(chars) = input.get(..4) else {
        return Ok(None);
    };
    let mut value = 0;
    for &c in chars {
        if c > 127 {
            return Err(());
        }
        let Some(d) = ascii_digit(c, 16) else {
            return Ok(None);
        };
        value = (value << 4) | d as u16;
    }
    Ok(Some(value))
}

pub fn unescape_smali(input: &[u16]) -> Option<Vec<u16>> {
    let mut out = Vec::with_capacity(input.len());
    let mut i = 0;
    while i < input.len() {
        let c = input[i];
        i += 1;
        if c != SLASH || i == input.len() {
            out.push(c);
            continue;
        }
        let escaped = input[i];
        i += 1;
        let unit = match escaped {
            110 => 10,
            114 => 13,
            116 => 9,
            98 => 8,
            102 => 12,
            48 => 0,
            117 => {
                if let Some(value) = hex_unit(&input[i..]).ok()? {
                    i += 4;
                    value
                } else {
                    escaped
                }
            }
            _ => escaped,
        };
        out.push(unit);
    }
    Some(out)
}

fn scalar(input: &[u16]) -> Result<Option<char>, ()> {
    let Some(first) = hex_unit(input)? else {
        return Ok(None);
    };
    if !(0xd800..=0xdbff).contains(&first) {
        return Ok(char::from_u32(first as u32));
    }
    let Some(low) = input[4..].strip_prefix(&[SLASH, 117]) else {
        return Ok(None);
    };
    let Some(second) = hex_unit(low)? else {
        return Ok(None);
    };
    if !(0xdc00..=0xdfff).contains(&second) {
        return Ok(None);
    }
    let code = 0x10000 + ((first as u32 - 0xd800) << 10) + (second as u32 - 0xdc00);
    Ok(char::from_u32(code))
}

/// Report potential replacements rather than formatting with a different
/// Unicode version. Android makes the final visibility decision for each.
pub fn readable_spans(bytes: &[u8]) -> Option<Vec<u8>> {
    if bytes.len() % 2 != 0 || bytes.len() / 2 > MAX_TEXT {
        return None;
    }
    let input: Vec<_> = bytes
        .chunks_exact(2)
        .map(|p| u16::from_le_bytes([p[0], p[1]]))
        .collect();
    let mut quoted = false;
    let mut comment = false;
    let mut out = Vec::new();
    let mut i = 0;
    while i < input.len() {
        match input[i] {
            10 => {
                quoted = false;
                comment = false;
            }
            _ if comment => {}
            35 if !quoted => comment = true,
            QUOTE => quoted = !quoted,
            SLASH if quoted && i + 1 < input.len() => {
                if input[i + 1] == 117 {
                    if let Some(c) = scalar(&input[i + 2..]).ok()? {
                        if c as u32 >= 0xa0 {
                            if out.len() >= 8 * 250_000 {
                                return None;
                            }
                            out.extend_from_slice(&(i as u32).to_le_bytes());
                            out.extend_from_slice(&(c as u32).to_le_bytes());
                            i += 6 * c.len_utf16();
                            continue;
                        }
                    }
                }
                i += 2;
                continue;
            }
            _ => {}
        }
        i += 1;
    }
    Some(out)
}

#[cfg(test)]
mod tests {
    use super::*;
    fn u(s: &str) -> Vec<u16> {
        s.encode_utf16().collect()
    }

    #[test]
    fn attribute_roundtrip() {
        for single in [true, false] {
            let value = u("«سلام»\r\n😀\t'\"<&amp;>");
            let encoded = escape_attribute(&value, single).unwrap();
            assert_eq!(decode_attribute(&encoded).unwrap(), value);
            assert_eq!(encoded.windows(6).any(|s| s == u("&apos;")), single);
        }
    }

    #[test]
    fn numeric_entities_are_decoded_once() {
        assert_eq!(
            decode_attribute(&u("&#x1F600;&#1740;&amp;lt;")).unwrap(),
            u("😀ی&lt;")
        );
        for malformed in [
            "&amp",
            "&#0;",
            "&#xD800;",
            "&#x110000;",
            "&unknown;",
            "&#-1;",
            "&#99999999999;",
        ] {
            assert_eq!(decode_attribute(&u(malformed)).unwrap(), u(malformed));
        }
        assert!(decode_attribute(&u("&#۱۲;")).is_none());
    }

    #[test]
    fn raw_units_and_unknown_escapes() {
        let mut expected = u("آ\n\t\r\0q");
        expected.extend([0xd800, 92]);
        assert_eq!(
            unescape_smali(&u("\\u0622\\n\\t\\r\\0\\q\\uD800\\")).unwrap(),
            expected
        );
        assert_eq!(unescape_smali(&u("\\u1!00")).unwrap(), u("u1!00"));
        assert!(unescape_smali(&u("\\u۰۰۴۱")).is_none());
    }

    #[test]
    fn quote_and_comment_state() {
        let s = u("# \"\\u1234\"\n\"\\uD83D\\uDE00 \\\\u1234 # \\u06CC\" #\\u0660");
        let bytes: Vec<_> = s.iter().flat_map(|x| x.to_le_bytes()).collect();
        let result = readable_spans(&bytes).unwrap();
        let values: Vec<_> = result
            .chunks_exact(4)
            .map(|p| u32::from_le_bytes(p.try_into().unwrap()))
            .collect();
        assert_eq!(values.len(), 4);
        assert_eq!(values[1], 0x1f600);
        assert_eq!(values[3], 0x6cc);
        for at in [values[0], values[2]] {
            assert_eq!(s[at as usize], SLASH)
        }
        assert!(readable_spans(&bytes[1..]).is_none());
    }
}
