//! Literal search for DEX, Smali and Android resource views. Everything
//! returned is an index into the original JVM text, including supplementary
//! characters. No normalization or lossy UTF-8 conversion of file contents.
use crate::smali_members::{declaration, source_lines};

const MAX_UNITS: usize = 8_000_000;
const MAX_ROWS: usize = 250_000;
const MAX_QUERY: usize = 4096;
const MAX_VALUES: usize = 1_000_000;

fn fold(unit: u16) -> u16 {
    match unit {
        65..=90 => unit + 32,
        // Java Character.toLowerCase(Character.toUpperCase(char)).
        0x130 | 0x131 => 105,
        0x17f => 115,
        0x212a => 107,
        _ => unit,
    }
}

fn word(unit: u16) -> Option<bool> {
    match unit {
        0..=127 => Some(unit == 95 || (unit as u8).is_ascii_alphanumeric()),
        0x620..=0x64a
        | 0x660..=0x669
        | 0x66e..=0x66f
        | 0x671..=0x6d3
        | 0x6d5
        | 0x6e5..=0x6e6
        | 0x6ee..=0x6fc
        | 0x6ff => Some(true),
        0x60c | 0x61b | 0x61f | 0x64b..=0x65f | 0x200b..=0x200f | 0x202a..=0x202e => Some(false),
        _ => None,
    }
}

struct Literal {
    pattern: Vec<u16>,
    failure: Vec<usize>,
    exact: bool,
    whole: bool,
}
impl Literal {
    fn new(raw: &[u16], flags: i32) -> Option<Self> {
        if raw.is_empty() || raw.len() > MAX_QUERY || !(0..=3).contains(&flags) {
            return None;
        }
        let exact = flags & 1 != 0;
        // Outside these ranges the Android Unicode tables are authoritative.
        if !exact
            && raw
                .iter()
                .any(|&v| !matches!(v,0..=127|0x600..=0x6ff|0x200c|0x200d))
        {
            return None;
        }
        let pattern = raw
            .iter()
            .map(|&v| if exact { v } else { fold(v) })
            .collect::<Vec<_>>();
        let mut failure = vec![0; pattern.len()];
        for i in 1..pattern.len() {
            let mut j = failure[i - 1];
            while j > 0 && pattern[i] != pattern[j] {
                j = failure[j - 1];
            }
            if pattern[i] == pattern[j] {
                j += 1
            }
            failure[i] = j;
        }
        Some(Self {
            pattern,
            failure,
            exact,
            whole: flags & 2 != 0,
        })
    }

    fn bounded(&self, text: &[u16], start: usize, end: usize) -> Option<bool> {
        if !self.whole {
            return Some(true);
        }
        if start > 0 && word(text[start - 1])? {
            return Some(false);
        }
        if end < text.len() && word(text[end])? {
            return Some(false);
        }
        Some(true)
    }

    // Outer None requests the original matcher. Inner None is a proven miss.
    fn first(&self, text: &[u16]) -> Option<Option<(usize, usize)>> {
        let mut j = 0;
        for (i, &v) in text.iter().enumerate() {
            let c = if self.exact { v } else { fold(v) };
            while j > 0 && self.pattern[j] != c {
                j = self.failure[j - 1];
            }
            if self.pattern[j] == c {
                j += 1
            }
            if j == self.pattern.len() {
                let end = i + 1;
                let start = end - j;
                if self.bounded(text, start, end)? {
                    return Some(Some((start, end)));
                }
                // Word-boundary rejection may leave an overlapping match.
                j = self.failure[j - 1];
            }
        }
        Some(None)
    }
}

fn debug_directive(line: &[u16]) -> Option<bool> {
    let mut at = 0;
    for &c in line {
        match c {
            9..=13 | 28..=32 => at += 1,
            0xa0 | 0x1680 | 0x2000..=0x200a | 0x2028 | 0x2029 | 0x202f | 0x205f | 0x3000 => {
                return None
            }
            _ => break,
        }
    }
    let rest = &line[at..];
    Some(
        [
            ".param",
            ".local",
            ".end local",
            ".restart local",
            ".source",
        ]
        .iter()
        .any(|s| {
            rest.get(..s.len())
                .is_some_and(|p| p.iter().copied().eq(s.encode_utf16()))
        }),
    )
}

fn string_hit(line: &[u16], query: &Literal) -> Option<Option<(usize, usize)>> {
    if debug_directive(line)? {
        return Some(None);
    }
    let mut at = 0;
    while at < line.len() {
        match line[at] {
            35 => break,
            34 => {
                at += 1;
                let start = at;
                let mut escaped = false;
                while at < line.len() && line[at] != 34 {
                    if line[at] == 92 {
                        escaped = true;
                        at += 1
                    }
                    at += 1;
                }
                if at >= line.len() {
                    break;
                }
                let raw = &line[start..at];
                if escaped {
                    let decoded = crate::source_text::unescape_smali(raw)?;
                    if query.first(&decoded)?.is_some() {
                        return Some(Some((start, at)));
                    }
                } else if let Some((a, b)) = query.first(raw)? {
                    return Some(Some((start + a, start + b)));
                }
                at += 1;
            }
            _ => at += 1,
        }
    }
    Some(None)
}

fn line_hit(line: &[u16], query: &Literal, mode: i32) -> Option<Option<(usize, usize)>> {
    match mode {
        0 => string_hit(line, query),
        2 | 3 => {
            let Some((field, start, end)) = declaration(line)? else {
                return Some(None);
            };
            if field != (mode == 3) {
                return Some(None);
            }
            Some(
                query
                    .first(&line[start..end])?
                    .map(|(a, b)| (start + a, start + b)),
            )
        }
        4 => query.first(line),
        _ => None,
    }
}

struct Input<'a> {
    rest: &'a [u8],
    remaining: usize,
}
impl<'a> Input<'a> {
    fn new(data: &'a [u8]) -> Self {
        Self {
            rest: data,
            remaining: MAX_UNITS,
        }
    }
    fn number(&mut self) -> Option<u32> {
        let n = u32::from_le_bytes(self.rest.get(..4)?.try_into().ok()?);
        self.rest = &self.rest[4..];
        Some(n)
    }
    fn count(&mut self, max: usize) -> Option<usize> {
        let n = self.number()? as usize;
        (n <= max).then_some(n)
    }
    fn text(&mut self) -> Option<Vec<u16>> {
        let n = self.count(self.remaining)?;
        self.remaining -= n;
        let size = n * 2;
        let data = self.rest.get(..size)?;
        self.rest = &self.rest[size..];
        Some(
            data.chunks_exact(2)
                .map(|p| u16::from_le_bytes([p[0], p[1]]))
                .collect(),
        )
    }
    fn done(&self) -> bool {
        self.rest.is_empty()
    }
}
fn push(out: &mut Vec<u8>, n: usize) {
    out.extend_from_slice(&(n as u32).to_le_bytes())
}

/// One range per source line, in logical line order. Retain the original
/// full line range for the existing localized snippet formatter.
pub fn smali(data: &[u8], mode: i32, flags: i32) -> Option<Vec<u8>> {
    if !matches!(mode, 0 | 2..=4) {
        return None;
    }
    let mut input = Input::new(data);
    let matcher = Literal::new(&input.text()?, flags)?;
    let source = input.text()?;
    if !input.done() {
        return None;
    }
    let mut out = Vec::new();
    for (i, (start, end)) in source_lines(&source)?.into_iter().enumerate() {
        if let Some((a, b)) = line_hit(&source[start..end], &matcher, mode)? {
            for n in [i + 1, start, end, a, b] {
                push(&mut out, n);
            }
        }
    }
    Some(out)
}

/// Class names are already in viewer order. Supply at most limit + 1
/// results; the extra entry preserves the truncation signal.
pub fn classes(data: &[u8], flags: i32, limit: i32) -> Option<Vec<u8>> {
    if !(1..=100_000).contains(&limit) {
        return None;
    }
    let mut input = Input::new(data);
    let matcher = Literal::new(&input.text()?, flags)?;
    let n = input.count(MAX_ROWS)?;
    let mut out = Vec::new();
    for i in 0..n {
        let name = input.text()?;
        if out.len() / 12 > limit as usize {
            continue;
        }
        if let Some((a, b)) = matcher.first(&name)? {
            push(&mut out, i);
            push(&mut out, a);
            push(&mut out, b);
        }
    }
    input.done().then_some(out)
}

fn identifier(id: u32) -> [u16; 10] {
    let mut value = [48; 10];
    value[1] = 120;
    for i in 0..8 {
        let digit = ((id >> (4 * i)) & 15) as u16;
        value[9 - i] = if digit < 10 { 48 + digit } else { 87 + digit };
    }
    value
}

/// Filter resources across all configurations, preserving insertion order.
/// A type filter is exact and optional; an empty search returns the type.
pub fn resources(data: &[u8], typed: bool) -> Option<Vec<u8>> {
    let mut input = Input::new(data);
    let raw = input.text()?;
    let query = if raw.is_empty() {
        None
    } else {
        Some(Literal::new(&raw, 0)?)
    };
    let category = input.text()?;
    let count = input.count(MAX_ROWS)?;
    let mut values = MAX_VALUES;
    let mut out = Vec::new();
    for i in 0..count {
        let id = input.number()?;
        let kind = input.text()?;
        let name = input.text()?;
        let enabled = !typed || kind == category;
        let mut found = if let Some(q) = &query {
            enabled && (q.first(&name)?.is_some() || q.first(&identifier(id))?.is_some())
        } else {
            enabled
        };
        let n = input.count(values)?;
        values -= n;
        for _ in 0..n {
            let text = input.text()?;
            if enabled && !found {
                if let Some(q) = &query {
                    found = q.first(&text)?.is_some()
                }
            }
        }
        if found {
            push(&mut out, i)
        }
    }
    input.done().then_some(out)
}

#[cfg(test)]
mod tests {
    use super::*;
    fn u(s: &str) -> Vec<u16> {
        s.encode_utf16().collect()
    }
    fn add(data: &mut Vec<u8>, s: &str) {
        let units = u(s);
        push(data, units.len());
        data.extend(units.into_iter().flat_map(u16::to_le_bytes));
    }
    fn indices(out: &[u8]) -> Vec<u32> {
        out.chunks_exact(4)
            .map(|p| u32::from_le_bytes(p.try_into().unwrap()))
            .collect()
    }
    fn hits(mode: i32, q: &str, source: &str) -> Vec<u32> {
        let mut data = Vec::new();
        add(&mut data, q);
        add(&mut data, source);
        indices(&smali(&data, mode, 0).unwrap())
    }
    #[test]
    fn literal_whole_word_and_case() {
        let q = Literal::new(&u("abc"), 2).unwrap();
        assert_eq!(q.first(&u("_abc abc2 xAbC ABC")).unwrap(), Some((15, 18)));
        assert_eq!(q.first(&u("abc_")).unwrap(), None);
        assert!(q.first(&u("abcé")).is_none());
        assert_eq!(
            Literal::new(&u("ikS"), 0)
                .unwrap()
                .first(&u("İKſ"))
                .unwrap(),
            Some((0, 3))
        );
        assert!(Literal::new(&u("ä"), 0).is_none());
        assert_eq!(
            Literal::new(&u("سند"), 0)
                .unwrap()
                .first(&u("😀سند"))
                .unwrap(),
            Some((2, 5))
        );
    }
    #[test]
    fn strings_ignore_debug_and_comments() {
        for directive in [
            ".param",
            ".local",
            ".source",
            ".end local",
            ".restart local",
        ] {
            assert!(hits(0, "hit", &format!("  {directive} \"hit\"")).is_empty());
        }
        assert!(hits(0, "hit", "# \"hit\"").is_empty());
        assert!(hits(0, "hit", "x \"hit").is_empty());
        let positions = hits(0, "hit", "x \"skip\" \"#Hit!\" # \"hit\"");
        assert_eq!(&positions[3..], &[11, 14]);
        assert_eq!(&hits(0, "ی", "x \"a\\u06CCb\"")[3..], &[3, 11]);
    }
    #[test]
    fn member_and_line_modes() {
        assert_eq!(&hits(2, "load", ".method public load()V")[3..], &[15, 19]);
        assert_eq!(&hits(3, "name", ".field public name:I")[3..], &[14, 18]);
        assert!(hits(2, "name", ".field public name:I").is_empty());
        assert_eq!(hits(4, "A", "a\r\nb\ra\n"), [1, 0, 1, 0, 1, 3, 5, 6, 0, 1]);
    }
    #[test]
    fn resources_match_all_values() {
        let mut bytes = Vec::new();
        add(&mut bytes, "سند");
        add(&mut bytes, "string");
        push(&mut bytes, 2);
        for kind in ["string", "array"] {
            push(&mut bytes, 0x7f010a00);
            add(&mut bytes, kind);
            add(&mut bytes, "file");
            push(&mut bytes, 2);
            add(&mut bytes, "File");
            add(&mut bytes, "سند");
        }
        assert_eq!(indices(&resources(&bytes, true).unwrap()), [0]);
        assert_eq!(indices(&resources(&bytes, false).unwrap()), [0, 1]);
        assert_eq!(identifier(0xf012abcd).to_vec(), u("0xf012abcd"));
        for i in 0..bytes.len() {
            assert!(resources(&bytes[..i], false).is_none())
        }
    }
    #[test]
    fn class_hit_limit_and_bounds() {
        let mut bytes = Vec::new();
        add(&mut bytes, "test");
        push(&mut bytes, 4);
        for name in ["pkg.Test", "Test2", "io.test", "Other"] {
            add(&mut bytes, name)
        }
        assert_eq!(indices(&classes(&bytes, 0, 1).unwrap()), [0, 4, 8, 1, 0, 4]);
        assert_eq!(indices(&classes(&bytes, 2, 2).unwrap()), [0, 4, 8, 2, 3, 7]);
        bytes.push(0);
        assert!(classes(&bytes, 0, 1).is_none());
    }
}
