//! Bounded Rust engine for `HexCodec.copyAs` / `pasteFrom` (DECIMAL, BINARY,
//! ASCII, BASE64 and the CRC32/MD5/SHA-1 digests; HEX already has its own
//! native path) plus PDF RC4 (`PdfSecurity.rc4`).
//!
//! Coordinator wiring: `toolBytes` op 100 -> [`process`]`(data, a, b)` where
//! `a` is the mode below and `b` is only used by RC4 (key length).
//!
//! Packet formats
//! * Copy modes (0..=7): input is the raw selection bytes (<= 4 MiB).
//!   Output is the formatted text as bytes: US-ASCII for every mode except
//!   ASCII copy, whose output bytes are the ISO-8859-1 code points of the
//!   Kotlin result string (i.e. the input bytes unchanged), so Kotlin
//!   rebuilds it with `String(out, Charsets.ISO_8859_1)`.
//! * Paste modes (10..=13): input is the pasted text as UTF-16LE code units
//!   (preserves lone surrogates and Latin-1 exactly). Output is the decoded
//!   bytes (<= 4 MiB).
//! * RC4 mode (20): input is `key || data`, `b` = key length (1..=1024).
//!   Output is the transformed data, same length as `data`.
//!
//! `None` always means "run the existing Kotlin code". That covers every
//! invalid input, so localized Kotlin errors (and any Kotlin/Java quirk this
//! engine does not reproduce bit-for-bit, e.g. Unicode decimal digits in a
//! decimal token or non-ASCII whitespace in binary paste) stay exact: the
//! fallback re-runs and throws or succeeds exactly as before. This engine
//! only succeeds on inputs whose Kotlin result it reproduces exactly.

use md5::{Digest as _, Md5};
use sha1::Sha1;

/// Selection cap for copy input and paste output (4 MiB).
const MAX_SELECTION: usize = 4 * 1024 * 1024;
/// Paste text cap in UTF-16 code units (packet stays within 32 MiB).
const MAX_PASTE_UNITS: usize = 16 * 1024 * 1024;
/// RC4 data cap; the shared tooling boundary already caps packets at 32 MiB.
const MAX_RC4_DATA: usize = 32 * 1024 * 1024;
const MAX_RC4_KEY: usize = 1024;

pub const MODE_COPY_DECIMAL: i32 = 0;
pub const MODE_COPY_BINARY: i32 = 1;
pub const MODE_COPY_ASCII: i32 = 2;
pub const MODE_COPY_BASE64: i32 = 3;
pub const MODE_COPY_SHA1: i32 = 4;
pub const MODE_COPY_MD5: i32 = 5;
pub const MODE_COPY_CRC32: i32 = 6;
/// Not exposed by the current `CopyFormat` enum; provided so a future
/// SHA-256 copy format needs no new op.
pub const MODE_PASTE_DECIMAL: i32 = 10;
pub const MODE_PASTE_BINARY: i32 = 11;
pub const MODE_PASTE_ASCII: i32 = 12;
pub const MODE_PASTE_BASE64: i32 = 13;
pub const MODE_RC4: i32 = 20;

pub fn process(data: &[u8], a: i32, b: i32) -> Option<Vec<u8>> {
    match a {
        MODE_COPY_DECIMAL => copy_decimal(selection(data)?),
        MODE_COPY_BINARY => copy_binary(selection(data)?),
        MODE_COPY_ASCII => Some(selection(data)?.to_vec()),
        MODE_COPY_BASE64 => Some(copy_base64(selection(data)?)),
        MODE_COPY_SHA1 => Some(hex_lower(&Sha1::digest(selection(data)?))),
        MODE_COPY_MD5 => Some(hex_lower(&Md5::digest(selection(data)?))),
        MODE_COPY_CRC32 => Some(format!("{:08x}", crc32fast::hash(selection(data)?)).into_bytes()),
        MODE_PASTE_DECIMAL => paste_decimal(&paste_units(data)?),
        MODE_PASTE_BINARY => paste_binary(&paste_units(data)?),
        MODE_PASTE_ASCII => paste_ascii(&paste_units(data)?),
        MODE_PASTE_BASE64 => paste_base64(&paste_units(data)?),
        MODE_RC4 => rc4_packet(data, b),
        _ => None,
    }
}

fn selection(data: &[u8]) -> Option<&[u8]> {
    (data.len() <= MAX_SELECTION).then_some(data)
}

fn paste_units(data: &[u8]) -> Option<Vec<u16>> {
    if data.len() % 2 != 0 || data.len() / 2 > MAX_PASTE_UNITS {
        return None;
    }
    Some(
        data.chunks_exact(2)
            .map(|c| u16::from_le_bytes([c[0], c[1]]))
            .collect(),
    )
}

fn hex_lower(bytes: &[u8]) -> Vec<u8> {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut out = Vec::with_capacity(bytes.len() * 2);
    for &v in bytes {
        out.push(HEX[(v >> 4) as usize]);
        out.push(HEX[(v & 0x0F) as usize]);
    }
    out
}

/// `bytes.joinToString(" ") { (it.toInt() and 0xFF).toString() }`
fn copy_decimal(bytes: &[u8]) -> Option<Vec<u8>> {
    let mut out = Vec::with_capacity(bytes.len().saturating_mul(4));
    for (i, &v) in bytes.iter().enumerate() {
        if i > 0 {
            out.push(b' ');
        }
        // u8 decimal without formatting machinery.
        if v >= 100 {
            out.push(b'0' + v / 100);
        }
        if v >= 10 {
            out.push(b'0' + (v / 10) % 10);
        }
        out.push(b'0' + v % 10);
    }
    Some(out)
}

/// `bytes.joinToString(" ") { Integer.toBinaryString(v).padStart(8, '0') }`
fn copy_binary(bytes: &[u8]) -> Option<Vec<u8>> {
    if bytes.is_empty() {
        return Some(Vec::new());
    }
    let mut out = Vec::with_capacity(bytes.len() * 9 - 1);
    for (i, &v) in bytes.iter().enumerate() {
        if i > 0 {
            out.push(b' ');
        }
        for shift in (0..8).rev() {
            out.push(b'0' + ((v >> shift) & 1));
        }
    }
    Some(out)
}

const B64: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

/// Kotlin `Base64.Default.encode`: RFC 4648 alphabet, `=` padding present.
fn copy_base64(bytes: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(bytes.len().div_ceil(3) * 4);
    for chunk in bytes.chunks(3) {
        let b0 = chunk[0] as u32;
        let b1 = *chunk.get(1).unwrap_or(&0) as u32;
        let b2 = *chunk.get(2).unwrap_or(&0) as u32;
        let n = (b0 << 16) | (b1 << 8) | b2;
        out.push(B64[(n >> 18) as usize & 63]);
        out.push(B64[(n >> 12) as usize & 63]);
        out.push(if chunk.len() > 1 {
            B64[(n >> 6) as usize & 63]
        } else {
            b'='
        });
        out.push(if chunk.len() > 2 {
            B64[n as usize & 63]
        } else {
            b'='
        });
    }
    out
}

fn b64_value(unit: u16) -> Option<u32> {
    match unit {
        0x41..=0x5A => Some((unit - 0x41) as u32),      // A-Z
        0x61..=0x7A => Some((unit - 0x61 + 26) as u32), // a-z
        0x30..=0x39 => Some((unit - 0x30 + 52) as u32), // 0-9
        0x2B => Some(62),                               // +
        0x2F => Some(63),                               // /
        _ => None,
    }
}

/// Kotlin `Char.isWhitespace()`: `Character.isWhitespace || isSpaceChar`,
/// as a set of UTF-16 code units. Used for `String.trim()`.
pub(crate) fn kotlin_is_whitespace(unit: u16) -> bool {
    matches!(
        unit,
        0x0009..=0x000D
            | 0x001C..=0x001F
            | 0x0020
            | 0x00A0
            | 0x1680
            | 0x2000..=0x200A
            | 0x2028
            | 0x2029
            | 0x202F
            | 0x205F
            | 0x3000
    )
}

/// `Base64.Default.decode(text.trim())`. Padding is required and must be
/// canonical (0, 1 or 2 `=` at the very end, total length a multiple of 4).
/// Anything else — missing/excess padding, interior whitespace, URL-safe
/// `-`/`_`, non-zero pad bits, non-ASCII units — returns `None` so the
/// Kotlin decoder produces its exact result or localized error.
fn paste_base64(units: &[u16]) -> Option<Vec<u8>> {
    let start = units
        .iter()
        .position(|&u| !kotlin_is_whitespace(u))
        .unwrap_or(units.len());
    let end = units
        .iter()
        .rposition(|&u| !kotlin_is_whitespace(u))
        .map(|i| i + 1)
        .unwrap_or(start);
    let text = &units[start..end];
    if text.is_empty() {
        return Some(Vec::new());
    }
    if text.len() % 4 != 0 {
        return None;
    }
    let padding = text.iter().rev().take_while(|&&u| u == 0x3D).count();
    if padding > 2 {
        return None;
    }
    let body = &text[..text.len() - padding];
    if body.iter().any(|&u| u == 0x3D) {
        return None;
    }
    let decoded_len = text.len() / 4 * 3 - padding;
    if decoded_len > MAX_SELECTION {
        return None;
    }
    let mut out = Vec::with_capacity(decoded_len);
    for (idx, chunk) in text.chunks_exact(4).enumerate() {
        let last = idx == text.len() / 4 - 1;
        let mut vals = [0u32; 4];
        for (i, &u) in chunk.iter().enumerate() {
            if u == 0x3D {
                if !last {
                    return None;
                }
                vals[i] = 0;
            } else {
                vals[i] = b64_value(u)?;
            }
        }
        // Non-zero pad bits are not canonical; let Kotlin decide.
        if last && padding == 1 && vals[2] & 0x03 != 0 {
            return None;
        }
        if last && padding == 2 && vals[1] & 0x0F != 0 {
            return None;
        }
        let n = (vals[0] << 18) | (vals[1] << 12) | (vals[2] << 6) | vals[3];
        out.push((n >> 16) as u8);
        if !(last && padding == 2) {
            out.push((n >> 8) as u8);
        }
        if !(last && padding >= 1) {
            out.push(n as u8);
        }
    }
    debug_assert_eq!(out.len(), decoded_len);
    Some(out)
}

/// ASCII `\s` as in a JVM regex without UNICODE_CHARACTER_CLASS.
fn regex_is_space(unit: u16) -> bool {
    matches!(unit, 0x09..=0x0D | 0x20)
}

/// `text.split(Regex("[\\s,;]+"))` tokens, each `toIntOrNull()` and required
/// in -128..=255. Only plain ASCII signed decimal tokens are handled here;
/// Unicode digits, overflow, out-of-range or malformed tokens return `None`
/// for the exact Kotlin error.
fn paste_decimal(units: &[u16]) -> Option<Vec<u8>> {
    let mut out = Vec::new();
    let mut i = 0;
    while i < units.len() {
        while i < units.len() && (regex_is_space(units[i]) || units[i] == 0x2C || units[i] == 0x3B)
        {
            i += 1;
        }
        if i >= units.len() {
            break;
        }
        let start = i;
        while i < units.len() && !(regex_is_space(units[i]) || units[i] == 0x2C || units[i] == 0x3B)
        {
            i += 1;
        }
        let token = &units[start..i];
        out.push(parse_decimal_token(token)?);
        if out.len() > MAX_SELECTION {
            return None;
        }
    }
    Some(out)
}

fn parse_decimal_token(token: &[u16]) -> Option<u8> {
    let (negative, digits) = match token.first() {
        Some(0x2D) => (true, &token[1..]),  // -
        Some(0x2B) => (false, &token[1..]), // +
        _ => (false, token),
    };
    if digits.is_empty() || digits.len() > 10 {
        return None;
    }
    let mut value: i64 = 0;
    for &u in digits {
        if !(0x30..=0x39).contains(&u) {
            return None;
        }
        value = value * 10 + (u - 0x30) as i64;
    }
    if negative {
        value = -value;
    }
    // Kotlin: toIntOrNull() must succeed (i32 range) and value in -128..=255.
    if !(-128..=255).contains(&value) {
        return None;
    }
    Some(value as i8 as u8)
}

/// `text.filterNot { it.isWhitespace() }`, then only `0`/`1`, count % 8 == 0.
/// Non-ASCII whitespace (or any other non-ASCII unit) returns `None` so the
/// Kotlin filter/error stays exact.
fn paste_binary(units: &[u16]) -> Option<Vec<u8>> {
    let mut out = Vec::new();
    let mut current: u32 = 0;
    let mut bits = 0usize;
    for &u in units {
        match u {
            0x30 | 0x31 => {
                current = (current << 1) | (u - 0x30) as u32;
                bits += 1;
                if bits % 8 == 0 {
                    out.push(current as u8);
                    current = 0;
                    if out.len() > MAX_SELECTION {
                        return None;
                    }
                }
            }
            _ if u < 0x80 && kotlin_is_whitespace(u) => {}
            _ => return None,
        }
    }
    if bits % 8 != 0 {
        return None;
    }
    Some(out)
}

/// `require(text.all { it.code <= 0xFF }); text.toByteArray(ISO_8859_1)`.
fn paste_ascii(units: &[u16]) -> Option<Vec<u8>> {
    if units.len() > MAX_SELECTION {
        return None;
    }
    let mut out = Vec::with_capacity(units.len());
    for &u in units {
        if u > 0xFF {
            return None;
        }
        out.push(u as u8);
    }
    Some(out)
}

/// PDF RC4 exactly as `PdfSecurity.rc4`: standard KSA/PRGA, no drop.
/// Empty key (Kotlin divides by `key.size`) returns `None` for fallback.
fn rc4_packet(packet: &[u8], key_len: i32) -> Option<Vec<u8>> {
    let key_len = usize::try_from(key_len).ok()?;
    if key_len == 0 || key_len > MAX_RC4_KEY || key_len > packet.len() {
        return None;
    }
    let (key, data) = packet.split_at(key_len);
    if data.len() > MAX_RC4_DATA {
        return None;
    }
    let mut s: [u8; 256] = core::array::from_fn(|i| i as u8);
    let mut j = 0usize;
    for i in 0..256 {
        j = (j + s[i] as usize + key[i % key_len] as usize) & 0xFF;
        s.swap(i, j);
    }
    let mut out = Vec::with_capacity(data.len());
    let (mut i, mut j) = (0usize, 0usize);
    for &byte in data {
        i = (i + 1) & 0xFF;
        j = (j + s[i] as usize) & 0xFF;
        s.swap(i, j);
        out.push(byte ^ s[(s[i] as usize + s[j] as usize) & 0xFF]);
    }
    Some(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn units(text: &str) -> Vec<u8> {
        text.encode_utf16().flat_map(|u| u.to_le_bytes()).collect()
    }
    fn units_raw(raw: &[u16]) -> Vec<u8> {
        raw.iter().flat_map(|u| u.to_le_bytes()).collect()
    }
    fn copy(mode: i32, data: &[u8]) -> Option<Vec<u8>> {
        process(data, mode, 0)
    }
    fn paste(mode: i32, text: &str) -> Option<Vec<u8>> {
        process(&units(text), mode, 0)
    }

    #[test]
    fn decimal_copy() {
        assert_eq!(copy(0, &[]).unwrap(), b"");
        assert_eq!(copy(0, &[0]).unwrap(), b"0");
        assert_eq!(
            copy(0, &[0, 9, 10, 99, 100, 255]).unwrap(),
            b"0 9 10 99 100 255"
        );
        assert_eq!(copy(0, &[7; 3]).unwrap(), b"7 7 7");
    }

    #[test]
    fn binary_copy() {
        assert_eq!(copy(1, &[]).unwrap(), b"");
        assert_eq!(copy(1, &[0]).unwrap(), b"00000000");
        assert_eq!(copy(1, &[0xA5, 0x01]).unwrap(), b"10100101 00000001");
        assert_eq!(copy(1, &[255]).unwrap(), b"11111111");
    }

    #[test]
    fn ascii_copy_is_latin1_identity() {
        assert_eq!(
            copy(2, &[0, 0x41, 0xE9, 0xFF]).unwrap(),
            vec![0, 0x41, 0xE9, 0xFF]
        );
        assert_eq!(copy(2, &[]).unwrap(), b"");
    }

    #[test]
    fn base64_copy_rfc4648_vectors() {
        for (raw, enc) in [
            (&b""[..], ""),
            (b"f", "Zg=="),
            (b"fo", "Zm8="),
            (b"foo", "Zm9v"),
            (b"foob", "Zm9vYg=="),
            (b"fooba", "Zm9vYmE="),
            (b"foobar", "Zm9vYmFy"),
            (&[0xDE, 0x2D, 0x02, 0xC0], "3i0CwA=="),
            (&[0xFF, 0x00, 0xFE, 0x00], "/wD+AA=="),
        ] {
            assert_eq!(copy(3, raw).unwrap(), enc.as_bytes(), "{enc}");
        }
    }

    #[test]
    fn digests_known_vectors() {
        assert_eq!(
            copy(4, b"abc").unwrap(),
            b"a9993e364706816aba3e25717850c26c9cd0d89d"
        );
        assert_eq!(
            copy(4, b"").unwrap(),
            b"da39a3ee5e6b4b0d3255bfef95601890afd80709"
        );
        assert_eq!(
            copy(5, b"abc").unwrap(),
            b"900150983cd24fb0d6963f7d28e17f72"
        );
        assert_eq!(copy(5, b"").unwrap(), b"d41d8cd98f00b204e9800998ecf8427e");
        assert_eq!(copy(6, b"123456789").unwrap(), b"cbf43926");
        assert_eq!(copy(6, b"").unwrap(), b"00000000");
        // CRC32 result is always 8 lowercase hex digits, zero padded.
        assert_eq!(copy(6, &[0]).unwrap().len(), 8);
    }

    #[test]
    fn copy_selection_cap() {
        let big = vec![0u8; MAX_SELECTION + 1];
        for mode in 0..=6 {
            assert_eq!(copy(mode, &big), None, "mode {mode}");
        }
        let at_cap = vec![0u8; MAX_SELECTION];
        assert_eq!(copy(6, &at_cap).unwrap().len(), 8);
    }

    #[test]
    fn decimal_paste() {
        assert_eq!(paste(10, "").unwrap(), b"");
        assert_eq!(paste(10, "  \t\n,; ").unwrap(), b"");
        assert_eq!(paste(10, "0 9 10 255").unwrap(), vec![0, 9, 10, 255]);
        assert_eq!(
            paste(10, "-128,-1;0,+1,127,128,255").unwrap(),
            vec![128, 255, 0, 1, 127, 128, 255]
        );
        assert_eq!(paste(10, "007 000").unwrap(), vec![7, 0]);
        assert_eq!(
            paste(10, "1\u{000B}2\u{000C}3\r4").unwrap(),
            vec![1, 2, 3, 4]
        );
        // ':' and '-' are not separators here (unlike parseHex).
        assert_eq!(paste(10, "1:2"), None);
        assert_eq!(paste(10, "1-2"), None);
        // Out of range / malformed / overflow -> Kotlin error via fallback.
        for bad in [
            "256",
            "-129",
            "9999999999",
            "2147483648",
            "+",
            "-",
            "++1",
            "1a",
            "1.0",
            "0x10",
        ] {
            assert_eq!(paste(10, bad), None, "{bad}");
        }
        // Unicode digits: Kotlin may accept them; fallback decides.
        assert_eq!(paste(10, "١٢٣"), None);
        assert_eq!(paste(10, "1\u{00A0}2"), None);
    }

    #[test]
    fn binary_paste() {
        assert_eq!(paste(11, "").unwrap(), b"");
        assert_eq!(paste(11, "10100101").unwrap(), vec![0xA5]);
        assert_eq!(
            paste(11, " 1010 0101\n0000\t0001 ").unwrap(),
            vec![0xA5, 0x01]
        );
        // Java whitespace controls 0x1C..0x1F are filtered by Kotlin too.
        assert_eq!(paste(11, "1010\u{001C}0101").unwrap(), vec![0xA5]);
        assert_eq!(paste(11, "101"), None); // not multiple of 8
        assert_eq!(paste(11, "1010010a"), None);
        assert_eq!(paste(11, "1010,0101"), None); // comma is not whitespace
                                                  // Non-ASCII whitespace -> fallback (task requirement).
        assert_eq!(paste(11, "1010\u{00A0}0101"), None);
        assert_eq!(paste(11, "1010\u{3000}0101"), None);
        assert_eq!(paste(11, "1010\u{0085}0101"), None);
    }

    #[test]
    fn ascii_paste_latin1() {
        assert_eq!(paste(12, "ABC").unwrap(), b"ABC");
        assert_eq!(
            process(&units_raw(&[0x00, 0xE9, 0xFF]), 12, 0).unwrap(),
            vec![0, 0xE9, 0xFF]
        );
        assert_eq!(process(&units_raw(&[0x100]), 12, 0), None);
        assert_eq!(process(&units_raw(&[0xD83D, 0xDE00]), 12, 0), None); // surrogate pair
        assert_eq!(paste(12, ""), Some(vec![]));
    }

    #[test]
    fn base64_paste_canonical() {
        assert_eq!(paste(13, "").unwrap(), b"");
        assert_eq!(paste(13, "  \n").unwrap(), b"");
        assert_eq!(paste(13, "Zg==").unwrap(), b"f");
        assert_eq!(paste(13, "Zm8=").unwrap(), b"fo");
        assert_eq!(paste(13, "Zm9v").unwrap(), b"foo");
        assert_eq!(paste(13, "Zm9vYmFy").unwrap(), b"foobar");
        assert_eq!(paste(13, "/wD+AA==").unwrap(), vec![0xFF, 0x00, 0xFE, 0x00]);
        // Kotlin trim removes Unicode whitespace at both ends.
        assert_eq!(paste(13, "\u{00A0}Zm9v\u{3000}").unwrap(), b"foo");
        assert_eq!(paste(13, "\t Zm9v \r\n").unwrap(), b"foo");
    }

    #[test]
    fn base64_paste_rejections_fall_back() {
        for bad in [
            "Zg",   // missing padding (PRESENT requires it)
            "Zm8",  // missing padding
            "Zg=",  // partial padding / length not multiple of 4
            "Z===", // excess padding
            "====",
            "Zm9vYg",    // missing padding
            "Zm9v Yg==", // interior whitespace
            "Zm9v\nYg==",
            "-wD_AA==",  // URL-safe alphabet
            "Zm=v",      // padding in middle
            "Zg==Zg==",  // data after padding
            "Zh==",      // non-zero pad bits (canonical is Zg==)
            "Zm9=",      // non-zero pad bits (canonical is Zm8=)
            "Zm9vYg===", // length not multiple of 4
            "Zm9*",      // outside alphabet
            "Z",         // single symbol
        ] {
            assert_eq!(paste(13, bad), None, "{bad:?}");
        }
    }

    #[test]
    fn base64_roundtrip_all_byte_values() {
        let raw: Vec<u8> = (0..=255u8).collect();
        let enc = copy(3, &raw).unwrap();
        let text: String = enc.iter().map(|&c| c as char).collect();
        assert_eq!(paste(13, &text).unwrap(), raw);
    }

    #[test]
    fn decimal_binary_roundtrip() {
        let raw: Vec<u8> = (0..=255u8).collect();
        let dec: String = copy(0, &raw).unwrap().iter().map(|&c| c as char).collect();
        assert_eq!(paste(10, &dec).unwrap(), raw);
        let bin: String = copy(1, &raw).unwrap().iter().map(|&c| c as char).collect();
        assert_eq!(paste(11, &bin).unwrap(), raw);
    }

    #[test]
    fn paste_packet_shape_and_caps() {
        assert_eq!(process(&[0x41], 10, 0), None); // odd byte count
        assert_eq!(process(&[], 99, 0), None); // unknown mode
                                               // Decoded output over the 4 MiB selection cap falls back.
        let big_b64 = "QUJD".repeat(MAX_SELECTION / 3 + 1);
        assert_eq!(paste(13, &big_b64), None);
        let big_ascii = vec![0x41u16; MAX_SELECTION + 1];
        assert_eq!(process(&units_raw(&big_ascii), 12, 0), None);
    }

    #[test]
    fn rc4_known_vectors() {
        // Classic RC4 test vectors.
        let run = |key: &[u8], data: &[u8]| {
            let mut packet = key.to_vec();
            packet.extend_from_slice(data);
            process(&packet, MODE_RC4, key.len() as i32).unwrap()
        };
        assert_eq!(
            run(b"Key", b"Plaintext"),
            vec![0xBB, 0xF3, 0x16, 0xE8, 0xD9, 0x40, 0xAF, 0x0A, 0xD3]
        );
        assert_eq!(run(b"Wiki", b"pedia"), vec![0x10, 0x21, 0xBF, 0x04, 0x20]);
        assert_eq!(
            run(b"Secret", b"Attack at dawn"),
            vec![
                0x45, 0xA0, 0x1F, 0x64, 0x5F, 0xC3, 0x5B, 0x38, 0x35, 0x52, 0x54, 0x4B, 0x9B, 0xF5
            ]
        );
        // Symmetric: applying again restores the input, any key length.
        let data: Vec<u8> = (0..5000u32).map(|i| (i * 37) as u8).collect();
        let once = run(&[0xAB; 16], &data);
        assert_eq!(run(&[0xAB; 16], &once), data);
        assert_eq!(run(b"k", b""), b"");
    }

    #[test]
    fn rc4_bounds() {
        assert_eq!(process(b"data", MODE_RC4, 0), None); // empty key -> Kotlin
        assert_eq!(process(b"data", MODE_RC4, -1), None);
        assert_eq!(process(b"data", MODE_RC4, 5), None); // key longer than packet
        assert_eq!(
            process(
                &vec![0u8; MAX_RC4_KEY + 1],
                MODE_RC4,
                (MAX_RC4_KEY + 1) as i32
            ),
            None
        );
        assert!(process(&vec![0u8; MAX_RC4_KEY], MODE_RC4, MAX_RC4_KEY as i32).is_some());
    }

    #[test]
    fn whitespace_set_matches_kotlin() {
        for u in [
            0x09, 0x0A, 0x0B, 0x0C, 0x0D, 0x1C, 0x1D, 0x1E, 0x1F, 0x20, 0xA0, 0x1680, 0x2000,
            0x2007, 0x200A, 0x2028, 0x2029, 0x202F, 0x205F, 0x3000,
        ] {
            assert!(kotlin_is_whitespace(u), "{u:#x}");
        }
        for u in [0x00, 0x08, 0x0E, 0x85, 0x180E, 0x200B, 0xFEFF] {
            assert!(!kotlin_is_whitespace(u), "{u:#x}");
        }
    }
}
