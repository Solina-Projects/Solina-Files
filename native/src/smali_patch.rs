//! Bounded Rust engine for the batch-parse half of `SmaliPatch`
//! (`core/dex/SmaliPatch.kt`): `parseMethods`, `paramSlots`,
//! `decodeSmaliString`, `hexEncode` and the `newLocalBase`/`bumpLocals`
//! arithmetic. `rewriteMethods` (callback + line mutation) stays in Kotlin.
//!
//! Coordinator wiring: `toolBytes` op 101 -> [`process`]`(data, a, b)`.
//!
//! All text crosses the boundary as UTF-16LE code units so lone surrogates
//! and Kotlin `Char` semantics survive exactly.
//!
//! Packet formats (all integers little-endian)
//! * Mode 0 parseMethods: input `u32 lineCount`, then per line
//!   `u32 unitLen` + units. Output `u32 methodCount`, then per method:
//!   `i32 headerIndex, i32 endIndex, i32 localsIndex, i32 localsCount,
//!   i32 paramSlots, i32 newLocalBase, u8 isStatic, u8 localsKind`
//!   (0 = none, 1 = `.locals`, 2 = `.registers`), then three strings
//!   (name, returnType, params), each `u32 unitLen` + UTF-16LE units.
//! * Mode 1 paramSlots: input = params units, `b` != 0 means static.
//!   Output = `i32` slot count.
//! * Mode 2 decodeSmaliString: input = escaped units, output = decoded units.
//! * Mode 3 hexEncode: input = raw bytes, output = lowercase hex ASCII.
//! * Mode 4 locals arithmetic: input = `i32 localsKind, i32 localsCount,
//!   i32 paramSlots, i32 extra`; output = `i32 newLocalBase, i32 bumpedCount`
//!   (Kotlin `Int` wrapping arithmetic).
//!
//! `None` means "run the existing Kotlin code". It is returned for malformed
//! or over-cap packets and for the few inputs whose Kotlin regex behaviour
//! is not reproduced here (lines containing U+0085/U+2028/U+2029, where the
//! JVM `$` anchor can match before a final line terminator, and `\u` escapes
//! with non-ASCII hex digits, which `Character.digit` may accept).

use crate::hex_formats::kotlin_is_whitespace;

const MAX_LINES: usize = 2_000_000;
const MAX_TOTAL_UNITS: usize = 8_000_000;
const MAX_METHODS: usize = 500_000;
const MAX_PARAMS_UNITS: usize = 1_000_000;
const MAX_DECODE_UNITS: usize = 8_000_000;
const MAX_HEX_INPUT: usize = 8 * 1024 * 1024;

pub const MODE_PARSE_METHODS: i32 = 0;
pub const MODE_PARAM_SLOTS: i32 = 1;
pub const MODE_DECODE_STRING: i32 = 2;
pub const MODE_HEX_ENCODE: i32 = 3;

pub fn process(data: &[u8], a: i32, b: i32) -> Option<Vec<u8>> {
    match a {
        MODE_PARSE_METHODS => parse_methods_packet(data),
        MODE_PARAM_SLOTS => {
            let params = units(data)?;
            if params.len() > MAX_PARAMS_UNITS {
                return None;
            }
            Some(param_slots(&params, b != 0).to_le_bytes().to_vec())
        }
        MODE_DECODE_STRING => {
            let escaped = units(data)?;
            if escaped.len() > MAX_DECODE_UNITS {
                return None;
            }
            let decoded = decode_smali_string(&escaped)?;
            Some(decoded.iter().flat_map(|u| u.to_le_bytes()).collect())
        }
        MODE_HEX_ENCODE => {
            if data.len() > MAX_HEX_INPUT {
                return None;
            }
            Some(hex_encode(data))
        }
        _ => None,
    }
}

fn units(data: &[u8]) -> Option<Vec<u16>> {
    if data.len() % 2 != 0 {
        return None;
    }
    Some(
        data.chunks_exact(2)
            .map(|c| u16::from_le_bytes([c[0], c[1]]))
            .collect(),
    )
}

/// Kotlin `String.trim()` over UTF-16 units: strip leading/trailing
/// `Char.isWhitespace()` (see `hex_formats::kotlin_is_whitespace`).
fn trim(units: &[u16]) -> &[u16] {
    let start = units
        .iter()
        .position(|&u| !kotlin_is_whitespace(u))
        .unwrap_or(units.len());
    let end = units
        .iter()
        .rposition(|&u| !kotlin_is_whitespace(u))
        .map(|i| i + 1)
        .unwrap_or(start);
    &units[start..end]
}

/// JVM regex `\s` / `\S` / `\d` / `\w` are ASCII-only by default.
fn regex_space(u: u16) -> bool {
    matches!(u, 0x09..=0x0D | 0x20)
}
fn regex_word(u: u16) -> bool {
    matches!(u, 0x30..=0x39 | 0x41..=0x5A | 0x5F | 0x61..=0x7A)
}

fn starts_with(units: &[u16], prefix: &str) -> bool {
    units.len() >= prefix.len()
        && units
            .iter()
            .zip(prefix.bytes())
            .all(|(&u, c)| u == c as u16)
}

fn eq_str(units: &[u16], text: &str) -> bool {
    units.len() == text.len() && starts_with(units, text)
}

/// `Regex("""\bstatic\b""").containsMatchIn(header)` with ASCII `\b`.
fn contains_static(header: &[u16]) -> bool {
    const NEEDLE: &[u16] = &[
        b's' as u16,
        b't' as u16,
        b'a' as u16,
        b't' as u16,
        b'i' as u16,
        b'c' as u16,
    ];
    if header.len() < NEEDLE.len() {
        return false;
    }
    (0..=header.len() - NEEDLE.len()).any(|i| {
        &header[i..i + NEEDLE.len()] == NEEDLE
            && (i == 0 || !regex_word(header[i - 1]))
            && (i + NEEDLE.len() == header.len() || !regex_word(header[i + NEEDLE.len()]))
    })
}

/// `Regex("""^\.method\s+(?:\S+\s+)*(\S+)\(""").find(header)?.groupValues[1]`
///
/// The header is already known to start with `.method ` (the caller's
/// `startsWith` check). Backtracking semantics of the pattern reduce to:
/// split the rest into maximal `\S+` tokens; try the capture group on the
/// last token first, then earlier tokens (each step giving one token back
/// from the `(?:\S+\s+)*` repetition); the group is the token prefix up to
/// its last `(` (greedy `\S+`), valid only when that `(` is not at index 0.
/// No match yields the empty name, exactly like the Kotlin `?: ""`.
fn method_name(header: &[u16]) -> &[u16] {
    // Skip ".method" and the following \s+ run.
    let mut i = ".method".len();
    while i < header.len() && regex_space(header[i]) {
        i += 1;
    }
    // Maximal \S+ token ranges after that.
    let mut tokens: Vec<(usize, usize)> = Vec::new();
    while i < header.len() {
        if regex_space(header[i]) {
            i += 1;
            continue;
        }
        let start = i;
        while i < header.len() && !regex_space(header[i]) {
            i += 1;
        }
        tokens.push((start, i));
    }
    for &(start, end) in tokens.iter().rev() {
        let token = &header[start..end];
        if let Some(paren) = token.iter().rposition(|&u| u == b'(' as u16) {
            if paren > 0 {
                return &token[..paren];
            }
        }
    }
    &[]
}

/// `header.substringAfterLast(')', "").trim()`
fn return_type(header: &[u16]) -> &[u16] {
    match header.iter().rposition(|&u| u == b')' as u16) {
        Some(at) => trim(&header[at + 1..]),
        None => &[],
    }
}

/// `header.substringAfter('(', "").substringBeforeLast(')', "")`
fn params_of(header: &[u16]) -> &[u16] {
    let Some(open) = header.iter().position(|&u| u == b'(' as u16) else {
        return &[];
    };
    let rest = &header[open + 1..];
    match rest.iter().rposition(|&u| u == b')' as u16) {
        Some(at) => &rest[..at],
        None => &[],
    }
}

/// `Regex("""^\s*\.(locals|registers)\s+(\d+)\s*$""").find(line)` on the raw
/// line. Returns (kind code, count) with Kotlin `toIntOrNull() ?: 0`
/// (overflow of the digit run yields 0).
fn locals_line(line: &[u16]) -> Option<(u8, i32)> {
    let mut i = 0;
    while i < line.len() && regex_space(line[i]) {
        i += 1;
    }
    let rest = &line[i..];
    let (kind, after) = if starts_with(rest, ".locals") {
        (1u8, ".locals".len())
    } else if starts_with(rest, ".registers") {
        (2u8, ".registers".len())
    } else {
        return None;
    };
    i += after;
    // \s+ then \d+ then \s* to end of line.
    let ws_start = i;
    while i < line.len() && regex_space(line[i]) {
        i += 1;
    }
    if i == ws_start {
        return None;
    }
    let digits_start = i;
    while i < line.len() && (0x30..=0x39).contains(&line[i]) {
        i += 1;
    }
    if i == digits_start {
        return None;
    }
    let digits = &line[digits_start..i];
    while i < line.len() && regex_space(line[i]) {
        i += 1;
    }
    if i != line.len() {
        return None;
    }
    // toIntOrNull: overflow -> null -> 0. Leading zeros are fine.
    let mut value: i64 = 0;
    let mut overflow = false;
    for &d in digits {
        value = value * 10 + (d - 0x30) as i64;
        if value > i32::MAX as i64 {
            overflow = true;
            break;
        }
    }
    Some((kind, if overflow { 0 } else { value as i32 }))
}

/// Kotlin `paramSlots`: long/double take two slots, `this` one on instance
/// methods. Unterminated `L...` returns `slots + 1` immediately; an array
/// prefix consumes the element type (even `J`/`D`) as a single slot.
pub(crate) fn param_slots(params: &[u16], is_static: bool) -> i32 {
    let mut slots: i32 = if is_static { 0 } else { 1 };
    let mut i = 0usize;
    while i < params.len() {
        match params[i] {
            0x4C => {
                // 'L'
                match params[i..].iter().position(|&u| u == 0x3B) {
                    None => return slots + 1,
                    Some(rel) => {
                        i += rel + 1;
                        slots += 1;
                    }
                }
            }
            0x5B => {
                // '['
                let mut j = i;
                while j < params.len() && params[j] == 0x5B {
                    j += 1;
                }
                if j < params.len() && params[j] == 0x4C {
                    match params[j..].iter().position(|&u| u == 0x3B) {
                        None => i = params.len(),
                        Some(rel) => i = j + rel + 1,
                    }
                } else {
                    i = j + 1;
                }
                slots += 1;
            }
            0x4A | 0x44 => {
                // 'J' | 'D'
                i += 1;
                slots += 2;
            }
            _ => {
                i += 1;
                slots += 1;
            }
        }
    }
    slots
}

/// `SmaliMethod.newLocalBase()` arithmetic.
fn new_local_base(kind: u8, locals_count: i32, slots: i32) -> i32 {
    match kind {
        1 => locals_count,
        2 => locals_count.wrapping_sub(slots),
        _ => -1,
    }
}

struct Reader<'a> {
    data: &'a [u8],
    at: usize,
}
impl<'a> Reader<'a> {
    fn u32(&mut self) -> Option<u32> {
        let bytes = self.data.get(self.at..self.at + 4)?;
        self.at += 4;
        Some(u32::from_le_bytes(bytes.try_into().ok()?))
    }
    fn units(&mut self, len: usize) -> Option<Vec<u16>> {
        let bytes = self.data.get(self.at..self.at + len.checked_mul(2)?)?;
        self.at += len * 2;
        units(bytes)
    }
}

fn parse_methods_packet(data: &[u8]) -> Option<Vec<u8>> {
    let mut reader = Reader { data, at: 0 };
    let line_count = reader.u32()? as usize;
    if line_count > MAX_LINES {
        return None;
    }
    let mut lines: Vec<Vec<u16>> = Vec::with_capacity(line_count.min(65_536));
    let mut total_units = 0usize;
    for _ in 0..line_count {
        let len = reader.u32()? as usize;
        total_units = total_units.checked_add(len)?;
        if total_units > MAX_TOTAL_UNITS {
            return None;
        }
        let line = reader.units(len)?;
        // JVM `$` can match before a final U+0085/U+2028/U+2029 line
        // terminator in the .locals regex; let Kotlin handle those lines.
        if line.iter().any(|&u| matches!(u, 0x0085 | 0x2028 | 0x2029)) {
            return None;
        }
        lines.push(line);
    }
    if reader.at != data.len() {
        return None;
    }

    let mut out: Vec<u8> = Vec::new();
    let mut method_count: u32 = 0;
    // Reserve the count slot; patched at the end.
    out.extend_from_slice(&0u32.to_le_bytes());

    let mut i = 0usize;
    while i < lines.len() {
        let header = trim(&lines[i]);
        if !starts_with(header, ".method ") {
            i += 1;
            continue;
        }
        let mut end: Option<usize> = None;
        for (j, line) in lines.iter().enumerate().skip(i + 1) {
            if eq_str(trim(line), ".end method") {
                end = Some(j);
                break;
            }
        }
        // Unterminated method: Kotlin breaks, dropping it and the rest.
        let Some(end) = end else { break };
        let name = method_name(header);
        let ret = return_type(header);
        let params = params_of(header);
        let is_static = contains_static(header);
        let mut locals_index: i32 = -1;
        let mut locals_kind: u8 = 0;
        let mut locals_count: i32 = 0;
        for k in i + 1..end {
            if let Some((kind, count)) = locals_line(&lines[k]) {
                locals_index = k as i32;
                locals_kind = kind;
                locals_count = count;
                break; // first .locals/.registers wins
            }
        }
        let slots = param_slots(params, is_static);
        method_count += 1;
        if method_count as usize > MAX_METHODS {
            return None;
        }
        for value in [
            i as i32,
            end as i32,
            locals_index,
            locals_count,
            slots,
            new_local_base(locals_kind, locals_count, slots),
        ] {
            out.extend_from_slice(&value.to_le_bytes());
        }
        out.push(u8::from(is_static));
        out.push(locals_kind);
        for text in [name, ret, params] {
            out.extend_from_slice(&(text.len() as u32).to_le_bytes());
            for &u in text {
                out.extend_from_slice(&u.to_le_bytes());
            }
        }
        i = end + 1;
    }
    out[0..4].copy_from_slice(&method_count.to_le_bytes());
    Some(out)
}

/// Kotlin `decodeSmaliString`. Returns `None` only when a `\u` escape body
/// contains a non-ASCII unit (`Character.digit` may accept e.g. fullwidth
/// hex digits); everything else, including signed/partial `\u` bodies and
/// lone surrogates, is reproduced exactly.
fn decode_smali_string(escaped: &[u16]) -> Option<Vec<u16>> {
    if !escaped.contains(&0x5C) {
        return Some(escaped.to_vec());
    }
    let mut out: Vec<u16> = Vec::with_capacity(escaped.len());
    let mut i = 0usize;
    while i < escaped.len() {
        let c = escaped[i];
        if c != 0x5C || i + 1 >= escaped.len() {
            out.push(c);
            i += 1;
            continue;
        }
        match escaped[i + 1] {
            0x6E => out.push(0x0A), // \n
            0x72 => out.push(0x0D), // \r
            0x74 => out.push(0x09), // \t
            0x62 => out.push(0x08), // \b
            0x66 => out.push(0x0C), // \f
            0x27 => out.push(0x27), // \'
            0x22 => out.push(0x22), // \"
            0x5C => out.push(0x5C), // \\
            0x75 => {
                // \uXXXX: hex = substring(i+2, min(i+6, len));
                // append(hex.toIntOrNull(16)?.toChar() ?: '?'); i += hex.length
                let hex_end = (i + 6).min(escaped.len());
                let hex = &escaped[i + 2..hex_end];
                if hex.iter().any(|&u| u >= 0x80) {
                    return None;
                }
                out.push(parse_hex_signed(hex).map(|v| v as u16).unwrap_or(0x3F));
                i += hex.len();
            }
            e => out.push(e),
        }
        i += 2;
    }
    Some(out)
}

/// Kotlin `String.toIntOrNull(16)` for an ASCII body: optional `+`/`-` sign,
/// then at least one hex digit, nothing else. Value fits easily (<= 4 units).
fn parse_hex_signed(hex: &[u16]) -> Option<i32> {
    let (negative, digits) = match hex.first() {
        Some(0x2D) => (true, &hex[1..]),
        Some(0x2B) => (false, &hex[1..]),
        _ => (false, hex),
    };
    if digits.is_empty() {
        return None;
    }
    let mut value: i32 = 0;
    for &u in digits {
        let digit = match u {
            0x30..=0x39 => u - 0x30,
            0x61..=0x66 => u - 0x61 + 10,
            0x41..=0x46 => u - 0x41 + 10,
            _ => return None,
        };
        value = value * 16 + digit as i32;
    }
    Some(if negative { -value } else { value })
}

fn hex_encode(bytes: &[u8]) -> Vec<u8> {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut out = Vec::with_capacity(bytes.len() * 2);
    for &v in bytes {
        out.push(HEX[(v >> 4) as usize]);
        out.push(HEX[(v & 0x0F) as usize]);
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    fn packet(lines: &[&str]) -> Vec<u8> {
        packet_units(
            &lines
                .iter()
                .map(|l| l.encode_utf16().collect::<Vec<u16>>())
                .collect::<Vec<_>>(),
        )
    }
    fn packet_units(lines: &[Vec<u16>]) -> Vec<u8> {
        let mut out = Vec::new();
        out.extend_from_slice(&(lines.len() as u32).to_le_bytes());
        for line in lines {
            out.extend_from_slice(&(line.len() as u32).to_le_bytes());
            for &u in line {
                out.extend_from_slice(&u.to_le_bytes());
            }
        }
        out
    }

    #[derive(Debug, PartialEq)]
    struct Method {
        header: i32,
        end: i32,
        locals_index: i32,
        locals_count: i32,
        slots: i32,
        new_base: i32,
        is_static: bool,
        kind: u8,
        name: Vec<u16>,
        ret: Vec<u16>,
        params: Vec<u16>,
    }

    fn parse(lines: &[&str]) -> Option<Vec<Method>> {
        let out = process(&packet(lines), MODE_PARSE_METHODS, 0)?;
        let mut r = Reader { data: &out, at: 0 };
        let count = r.u32().unwrap();
        let mut methods = Vec::new();
        for _ in 0..count {
            let mut ints = [0i32; 6];
            for slot in &mut ints {
                *slot = r.u32().unwrap() as i32;
            }
            let is_static = out[r.at] != 0;
            let kind = out[r.at + 1];
            r.at += 2;
            let mut strings = Vec::new();
            for _ in 0..3 {
                let len = r.u32().unwrap() as usize;
                strings.push(r.units(len).unwrap());
            }
            methods.push(Method {
                header: ints[0],
                end: ints[1],
                locals_index: ints[2],
                locals_count: ints[3],
                slots: ints[4],
                new_base: ints[5],
                is_static,
                kind,
                name: strings.remove(0),
                ret: strings.remove(0),
                params: strings.remove(0),
            });
        }
        assert_eq!(r.at, out.len());
        Some(methods)
    }
    fn text(units: &[u16]) -> String {
        String::from_utf16_lossy(units)
    }

    #[test]
    fn parse_basic_method() {
        let methods = parse(&[
            ".class public Lfoo/Bar;",
            ".method public static main([Ljava/lang/String;)V",
            "    .locals 2",
            "    return-void",
            ".end method",
        ])
        .unwrap();
        assert_eq!(methods.len(), 1);
        let m = &methods[0];
        assert_eq!(
            (m.header, m.end, m.locals_index, m.locals_count),
            (1, 4, 2, 2)
        );
        assert!(m.is_static);
        assert_eq!(m.kind, 1);
        assert_eq!(text(&m.name), "main");
        assert_eq!(text(&m.ret), "V");
        assert_eq!(text(&m.params), "[Ljava/lang/String;");
        assert_eq!(m.slots, 1); // static + one array param
        assert_eq!(m.new_base, 2);
    }

    #[test]
    fn parse_registers_and_instance_slots() {
        let methods = parse(&[
            ".method public foo(JDILjava/lang/String;)Ljava/lang/String;",
            "    .registers 10",
            ".end method",
        ])
        .unwrap();
        let m = &methods[0];
        assert!(!m.is_static);
        assert_eq!(m.kind, 2);
        assert_eq!(m.slots, 1 + 2 + 2 + 1 + 1);
        assert_eq!(m.new_base, 10 - 7);
        assert_eq!(text(&m.ret), "Ljava/lang/String;");
    }

    #[test]
    fn parse_no_locals() {
        let methods = parse(&[".method abstract foo()V", ".end method"]).unwrap();
        let m = &methods[0];
        assert_eq!(
            (m.locals_index, m.locals_count, m.kind, m.new_base),
            (-1, 0, 0, -1)
        );
    }

    #[test]
    fn first_locals_wins_and_overflow_count_is_zero() {
        let methods = parse(&[
            ".method foo()V",
            "    .locals 3",
            "    .registers 9",
            ".end method",
            ".method bar()V",
            "    .locals 99999999999999999999",
            ".end method",
            ".method baz()V",
            "    .locals 0007",
            ".end method",
        ])
        .unwrap();
        assert_eq!(
            (
                methods[0].kind,
                methods[0].locals_count,
                methods[0].locals_index
            ),
            (1, 3, 1)
        );
        assert_eq!(methods[1].locals_count, 0); // toIntOrNull overflow -> 0
        assert_eq!(methods[1].new_base, 0);
        assert_eq!(methods[2].locals_count, 7);
    }

    #[test]
    fn locals_line_shape() {
        // Regex ^\s*\.(locals|registers)\s+(\d+)\s*$ on the raw line.
        for (line, expected) in [
            ("    .locals 2", Some((1, 2))),
            ("\t.registers\t4 ", Some((2, 4))),
            (".locals 2\r", Some((1, 2))),
            (".locals2", None),
            (".locals -1", None),
            (".locals 2 # comment", None),
            (".locals 2x", None),
            (".local 2", None),
            ("\u{00A0}.locals 2", None), // NBSP is not regex \s
            (".locals\u{00A0}2", None),
            (".locals 2147483647", Some((1, i32::MAX))),
            (".locals 2147483648", Some((1, 0))),
        ] {
            let units: Vec<u16> = line.encode_utf16().collect();
            assert_eq!(locals_line(&units), expected, "{line:?}");
        }
    }

    #[test]
    fn unterminated_method_drops_rest() {
        let methods = parse(&[
            ".method a()V",
            ".end method",
            ".method b()V",
            "    .locals 1",
            // no .end method; a later complete method is also dropped
            ".method c()V",
            ".end method",
        ])
        .unwrap();
        // b's body scan finds c's ".end method" first, so b closes there and
        // c's header is inside b. This matches the Kotlin scan exactly.
        assert_eq!(methods.len(), 2);
        assert_eq!(text(&methods[1].name), "b");
        assert_eq!(methods[1].end, 5);

        let methods = parse(&[
            ".method a()V",
            ".end method",
            ".method b()V",
            "    .locals 1",
        ])
        .unwrap();
        assert_eq!(methods.len(), 1);
        assert_eq!(parse(&[".method a()V"]).unwrap().len(), 0);
        assert_eq!(parse(&[]).unwrap().len(), 0);
    }

    #[test]
    fn header_recognition_and_trim() {
        // Trim uses Kotlin whitespace; header must start with ".method ".
        let methods = parse(&[
            "\u{3000}.method foo()V\u{00A0}",
            "\u{2003}.end method\u{202F}",
            ".method\tbar()V", // tab: not ".method " -> not a method
            ".end method",
            ".method", // trimmed, no trailing space
            ".end method",
            "x.method baz()V",
            ".end method",
        ])
        .unwrap();
        assert_eq!(methods.len(), 1);
        assert_eq!(text(&methods[0].name), "foo");
    }

    #[test]
    fn method_name_regex_quirks() {
        let name = |header: &str| {
            let units: Vec<u16> = header.encode_utf16().collect();
            text(method_name(&units))
        };
        assert_eq!(name(".method foo()V"), "foo");
        assert_eq!(name(".method public static final foo(I)V"), "foo");
        assert_eq!(name(".method <init>()V"), "<init>");
        assert_eq!(name(".method <clinit>()V"), "<clinit>");
        // Greedy repetition: the last token with a '(' wins.
        assert_eq!(name(".method foo()V bar()V"), "bar");
        assert_eq!(name(".method a(b c(d"), "c");
        // Greedy \S+ inside the token: last '(' splits the name.
        assert_eq!(name(".method foo(bar(baz)V"), "foo(bar");
        assert_eq!(name(".method ((x)V"), "(");
        // No '(' at a usable position -> empty name.
        assert_eq!(name(".method foo bar"), "");
        assert_eq!(name(".method foo (I)V"), "");
        assert_eq!(name(".method (I)V"), "");
        assert_eq!(name(".method foo"), "");
        // Backtracking gives tokens back when the last has no '('.
        assert_eq!(name(".method foo()V trailing"), "foo");
        // NBSP is \S for the regex, so it stays inside the token.
        assert_eq!(name(".method public\u{00A0}foo()V"), "public\u{00A0}foo");
    }

    #[test]
    fn static_word_boundary() {
        let is_static = |header: &str| {
            let units: Vec<u16> = header.encode_utf16().collect();
            contains_static(&units)
        };
        assert!(is_static(".method public static foo()V"));
        assert!(is_static(".method static foo()V"));
        assert!(!is_static(".method public staticfoo()V"));
        assert!(!is_static(".method public foo_static()V"));
        assert!(!is_static(".method public static1()V"));
        assert!(is_static(".method public static-foo()V")); // '-' is a boundary
                                                            // Non-ASCII letters are not regex \w, so this is a boundary too.
        assert!(is_static(".method éstatic foo()V"));
    }

    #[test]
    fn params_and_return_substring_quirks() {
        let methods = parse(&[
            ".method foo(IJ)Ljava/lang/String;  ",
            ".end method",
            ".method bar)V(I",
            ".end method",
            ".method baz(I",
            ".end method",
            ".method qux",
            ".end method",
        ])
        .unwrap();
        assert_eq!(text(&methods[0].params), "IJ");
        assert_eq!(text(&methods[0].ret), "Ljava/lang/String;");
        // substringAfter('(') = "I", substringBeforeLast(')', "") = ""
        assert_eq!(text(&methods[1].params), "");
        assert_eq!(text(&methods[1].ret), "V(I"); // after last ')'
        assert_eq!(text(&methods[2].params), ""); // no ')' after '('
        assert_eq!(text(&methods[2].ret), ""); // no ')' at all
        assert_eq!(text(&methods[3].params), "");
        assert_eq!(text(&methods[3].ret), "");
    }

    #[test]
    fn param_slots_cases() {
        let slots = |params: &str, is_static: bool| {
            let units: Vec<u16> = params.encode_utf16().collect();
            param_slots(&units, is_static)
        };
        assert_eq!(slots("", true), 0);
        assert_eq!(slots("", false), 1);
        assert_eq!(slots("ZBCSIF", true), 6);
        assert_eq!(slots("JD", true), 4);
        assert_eq!(slots("Ljava/lang/String;I", true), 2);
        assert_eq!(slots("[I[[Ljava/lang/String;[[J", true), 3); // array of long = 1
        assert_eq!(slots("Lunterminated", false), 2); // this + 1, returns at once
        assert_eq!(slots("ILunterminatedJ", true), 2);
        assert_eq!(slots("[Lunterminated", true), 1); // consumes to end
        assert_eq!(slots("[[", true), 1); // j runs off the end
        assert_eq!(slots("[", true), 1);
        assert_eq!(slots(";", true), 1); // stray ';' counts as a slot
        assert_eq!(slots("V", true), 1);
        // Mode packet round-trip.
        let packet: Vec<u8> = "JD".encode_utf16().flat_map(|u| u.to_le_bytes()).collect();
        assert_eq!(
            process(&packet, MODE_PARAM_SLOTS, 1).unwrap(),
            4i32.to_le_bytes()
        );
        assert_eq!(
            process(&packet, MODE_PARAM_SLOTS, 0).unwrap(),
            5i32.to_le_bytes()
        );
    }

    #[test]
    fn decode_string_escapes() {
        let decode = |s: &str| {
            let packet: Vec<u8> = s.encode_utf16().flat_map(|u| u.to_le_bytes()).collect();
            let out = process(&packet, MODE_DECODE_STRING, 0)?;
            Some(units(&out).unwrap())
        };
        let expect = |s: &str| s.encode_utf16().collect::<Vec<u16>>();
        assert_eq!(decode("plain").unwrap(), expect("plain"));
        assert_eq!(
            decode(r"a\nb\rc\td\be\ff").unwrap(),
            expect("a\nb\rc\td\u{0008}e\u{000C}f")
        );
        assert_eq!(decode(r#"\'\"\\"#).unwrap(), expect("'\"\\"));
        assert_eq!(decode(r"\q\0\ ").unwrap(), expect("q0 ")); // unknown escape drops backslash
        assert_eq!(decode(r"trailing\").unwrap(), expect("trailing\\"));
        assert_eq!(decode(r"\u0041\u00e9").unwrap(), expect("A\u{00e9}"));
        assert_eq!(decode(r"\uD83D\uDE00").unwrap(), expect("\u{1F600}"));
    }

    #[test]
    fn decode_string_unicode_quirks() {
        let decode = |s: &str| {
            let packet: Vec<u8> = s.encode_utf16().flat_map(|u| u.to_le_bytes()).collect();
            process(&packet, MODE_DECODE_STRING, 0).map(|out| units(&out).unwrap())
        };
        assert_eq!(decode(r"\u0041").unwrap(), vec![0x41]);
        assert_eq!(decode(r"\u12").unwrap(), vec![0x12]); // partial at end
        assert_eq!(decode(r"\u").unwrap(), vec![0x3F]); // empty body -> '?'
        assert_eq!(decode(r"\u12g4x").unwrap(), vec![0x3F, b'x' as u16]); // bad body consumed
        assert_eq!(decode(r"\u+abc").unwrap(), vec![0x0ABC]); // signed hex
        assert_eq!(decode(r"\u-123").unwrap(), vec![0xFEDD]); // negative wraps via toChar
        assert_eq!(decode(r"\u-").unwrap(), vec![0x3F]);
        assert_eq!(decode(r"\uD83D\uDE00").unwrap(), vec![0xD83D, 0xDE00]);
        assert_eq!(decode(r"\uD83Dx").unwrap(), vec![0xD83D, b'x' as u16]); // lone surrogate kept
        assert_eq!(decode(r"\u0000").unwrap(), vec![0]);
        // Non-ASCII hex digit body -> Kotlin fallback.
        assert_eq!(decode("\\u١٢٣٤"), None);
        assert_eq!(decode("\\uａｂｃｄ"), None);
    }

    #[test]
    fn hex_encode_cases() {
        assert_eq!(process(&[], MODE_HEX_ENCODE, 0).unwrap(), b"");
        assert_eq!(
            process(&[0x00, 0xAB, 0xFF, 0x10], MODE_HEX_ENCODE, 0).unwrap(),
            b"00abff10"
        );
        assert_eq!(
            process(&vec![0u8; MAX_HEX_INPUT + 1], MODE_HEX_ENCODE, 0),
            None
        );
    }

    #[test]
    fn packet_validation() {
        assert_eq!(process(&[], MODE_PARSE_METHODS, 0), None);
        assert_eq!(process(&[1, 0, 0], MODE_PARSE_METHODS, 0), None);
        // Trailing garbage after the declared lines.
        let mut p = packet(&[".method a()V", ".end method"]);
        p.push(0);
        assert_eq!(process(&p, MODE_PARSE_METHODS, 0), None);
        // Line terminator units that could affect the JVM $ anchor.
        assert_eq!(
            parse(&[".method a()V", "    .locals 2\u{2028}", ".end method"]),
            None
        );
        assert_eq!(
            parse(&[".method a()V", "    .locals 2\u{0085}", ".end method"]),
            None
        );
        // Unknown mode / odd unit packet.
        assert_eq!(process(&[], 99, 0), None);
        assert_eq!(process(&[0x41], MODE_DECODE_STRING, 0), None);
    }

    #[test]
    fn many_methods_and_lone_surrogates() {
        let mut lines: Vec<String> = Vec::new();
        for n in 0..1000 {
            lines.push(format!(".method m{n}(I)V"));
            lines.push("    .locals 1".to_string());
            lines.push(".end method".to_string());
        }
        let refs: Vec<&str> = lines.iter().map(|s| s.as_str()).collect();
        let methods = parse(&refs).unwrap();
        assert_eq!(methods.len(), 1000);
        assert_eq!(text(&methods[999].name), "m999");
        assert_eq!(methods[999].header, 2997);

        // Lone surrogate inside a header survives in name/params.
        let header: Vec<u16> = ".method a"
            .encode_utf16()
            .chain([0xD83D])
            .chain("b(I)V".encode_utf16())
            .collect();
        let out = process(
            &packet_units(&[header, ".end method".encode_utf16().collect()]),
            MODE_PARSE_METHODS,
            0,
        )
        .unwrap();
        assert!(out.windows(2).any(|w| w == [0x3D, 0xD8]));
    }
}
