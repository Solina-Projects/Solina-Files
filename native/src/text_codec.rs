//! Strict Unicode and Latin-1 transcoding. Invalid sequences defer to Java's
//! existing replacement policy instead of changing editor/save semantics.
const MAX_UNITS: usize = 8_000_000;
pub fn decode(data: &[u8], charset: i32) -> Option<Vec<u8>> {
    let mut out = Vec::new();
    match charset {
        0 => {
            let text = std::str::from_utf8(data).ok()?;
            for u in text.encode_utf16() {
                if out.len() == MAX_UNITS * 2 {
                    return None;
                }
                out.extend_from_slice(&u.to_le_bytes());
            }
        }
        1 | 2 => {
            if data.len() % 2 != 0 || data.len() / 2 > MAX_UNITS {
                return None;
            }
            let units = data.chunks_exact(2).map(|p| {
                let b = [p[0], p[1]];
                if charset == 1 {
                    u16::from_le_bytes(b)
                } else {
                    u16::from_be_bytes(b)
                }
            });
            // Validate paired surrogates, but retain the input units verbatim.
            for c in char::decode_utf16(units.clone()) {
                c.ok()?;
            }
            out.reserve(data.len());
            for u in units {
                out.extend_from_slice(&u.to_le_bytes());
            }
        }
        3 => {
            if data.len() > MAX_UNITS {
                return None;
            }
            out.reserve(data.len() * 2);
            for &b in data {
                out.extend_from_slice(&[b, 0]);
            }
        }
        _ => return None,
    }
    Some(out)
}
pub fn encode(data: &[u8], charset: i32) -> Option<Vec<u8>> {
    if data.len() % 2 != 0 || data.len() / 2 > MAX_UNITS {
        return None;
    }
    let units = data
        .chunks_exact(2)
        .map(|p| u16::from_le_bytes([p[0], p[1]]));
    let decoded = char::decode_utf16(units.clone());
    let mut out = Vec::new();
    match charset {
        0 => {
            let mut buf = [0; 4];
            for c in decoded {
                out.extend_from_slice(c.ok()?.encode_utf8(&mut buf).as_bytes());
            }
        }
        1 | 2 => {
            for c in decoded {
                c.ok()?;
            }
            out.reserve(data.len());
            for u in units {
                let bytes = if charset == 1 {
                    u.to_le_bytes()
                } else {
                    u.to_be_bytes()
                };
                out.extend_from_slice(&bytes);
            }
        }
        3 => {
            out.reserve(data.len() / 2);
            for c in decoded {
                out.push(u8::try_from(c.ok()? as u32).ok()?);
            }
        }
        _ => return None,
    }
    Some(out)
}

/// All non-overlapping literal matches, by UTF-16 code unit. KMP avoids
/// quadratic rescanning on repeated prefixes. Unpaired surrogates are literal
/// units here (unlike the codec). A bounded response lets callers fall back.
pub fn literal(data: &[u8], needle_units: i32) -> Option<Vec<u8>> {
    let n = usize::try_from(needle_units).ok()?;
    if n == 0
        || n > MAX_UNITS
        || data.len() % 2 != 0
        || data.len() / 2 > MAX_UNITS
        || n > data.len() / 2
    {
        return None;
    }
    let split = data.len() - n * 2;
    let needle: Vec<u16> = data[split..]
        .chunks_exact(2)
        .map(|p| u16::from_le_bytes([p[0], p[1]]))
        .collect();
    let mut out = Vec::new();
    let units = data[..split]
        .chunks_exact(2)
        .map(|p| u16::from_le_bytes([p[0], p[1]]));
    matches(units, &needle, |at| {
        if out.len() >= 4_000_000 {
            return None;
        }
        out.extend_from_slice(&(at as u32).to_le_bytes());
        Some(())
    })?;
    Some(out)
}

/// Non-overlapping KMP matches over plain units or indexed PDF records.
pub(crate) fn matches(
    units: impl Iterator<Item = u16>,
    needle: &[u16],
    mut hit: impl FnMut(usize) -> Option<()>,
) -> Option<()> {
    let n = needle.len();
    if n == 0 {
        return None;
    }
    let mut prefix = vec![0usize; n];
    for i in 1..n {
        let mut j = prefix[i - 1];
        while j > 0 && needle[i] != needle[j] {
            j = prefix[j - 1];
        }
        if needle[i] == needle[j] {
            j += 1;
        }
        prefix[i] = j;
    }
    let mut j = 0;
    for (i, c) in units.enumerate() {
        while j > 0 && c != needle[j] {
            j = prefix[j - 1];
        }
        if c == needle[j] {
            j += 1;
        }
        if j == n {
            hit(i + 1 - n)?;
            j = 0;
        }
    }
    Some(())
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn unicode_roundtrip_and_replacement_fallback() {
        let text = "سلام🙂\0\u{feff}日本語";
        let le: Vec<u8> = text.encode_utf16().flat_map(u16::to_le_bytes).collect();
        for cs in 0..=2 {
            let enc = encode(&le, cs).unwrap();
            assert_eq!(decode(&enc, cs).unwrap(), le);
        }
        assert!(encode(&le, 3).is_none());
        let latin: Vec<u8> = (0..=255).collect();
        assert_eq!(encode(&decode(&latin, 3).unwrap(), 3).unwrap(), latin);
        assert!(decode(&[0xff], 0).is_none());
        assert!(decode(&[0, 0xd8], 1).is_none());
        assert!(encode(&[0, 0xdc], 0).is_none());
        assert!(decode(&[0], 2).is_none());
        assert!(encode(&[], 99).is_none());
    }
    #[test]
    fn literal_units_and_nonoverlap() {
        let p: Vec<u8> = [0xd800u16, 65, 65, 65, 65, 65, 65]
            .into_iter()
            .flat_map(u16::to_le_bytes)
            .collect();
        assert_eq!(
            literal(&p, 2).unwrap(),
            [1u32, 3]
                .into_iter()
                .flat_map(u32::to_le_bytes)
                .collect::<Vec<_>>()
        );
        assert!(literal(&p, 0).is_none());
    }
}
