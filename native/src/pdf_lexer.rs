//! Bounded PDF lexical scanner. The Kotlin lexer retains arbitrary seeking,
//! recursive object parsing, and recovery when a token crosses the window.
const MAX_WINDOW: usize = 32 * 1024;
const MAX_TOKENS: usize = 256;
const NUM: u32 = 1;
const NAME: u32 = 2;
const LITERAL: u32 = 3;
const HEX: u32 = 4;
const WORD: u32 = 5;
const DICT_OPEN: u32 = 6;
const DICT_CLOSE: u32 = 7;
const ARRAY_OPEN: u32 = 8;
const ARRAY_CLOSE: u32 = 9;
const END: u32 = 10;

fn space(c: u8) -> bool {
    matches!(c, 0 | 9 | 10 | 12 | 13 | 32)
}
fn delimiter(c: u8) -> bool {
    b"()<>[]{}/%".contains(&c)
}
fn hex(c: u8) -> Option<u8> {
    match c {
        b'0'..=b'9' => Some(c - b'0'),
        b'a'..=b'f' => Some(c - b'a' + 10),
        b'A'..=b'F' => Some(c - b'A' + 10),
        _ => None,
    }
}
fn number(s: &[u8]) -> bool {
    let mut i = 0;
    if matches!(s.first(), Some(b'+' | b'-')) {
        i += 1;
    }
    let mut digit = false;
    let mut dot = false;
    for &c in &s[i..] {
        if c.is_ascii_digit() {
            digit = true;
        } else if c == b'.' && !dot {
            dot = true;
        } else {
            return false;
        }
    }
    digit
}

struct Scanner<'a> {
    bytes: &'a [u8],
    at: usize,
    eof: bool,
}
impl Scanner<'_> {
    fn peek(&self) -> Option<u8> {
        self.bytes.get(self.at).copied()
    }
    fn next(&mut self) -> Option<u8> {
        let c = self.peek()?;
        self.at += 1;
        Some(c)
    }
    fn skip(&mut self) {
        while let Some(c) = self.peek() {
            if space(c) {
                self.at += 1;
            } else if c == b'%' {
                while self.peek().is_some_and(|d| d != 10 && d != 13) {
                    self.at += 1;
                }
            } else {
                break;
            }
        }
    }
    fn name(&mut self) -> Option<Vec<u8>> {
        let mut out = Vec::new();
        while let Some(c) = self.peek() {
            if space(c) || delimiter(c) {
                return Some(out);
            }
            self.at += 1;
            if c == b'#' {
                if let Some(h) = self.peek().and_then(hex) {
                    if let Some(l) = self.bytes.get(self.at + 1).copied().and_then(hex) {
                        out.push(h * 16 + l);
                        self.at += 2;
                        continue;
                    }
                }
            }
            out.push(c);
        }
        self.eof.then_some(out)
    }
    fn literal(&mut self) -> Option<Vec<u8>> {
        let mut out = Vec::new();
        let mut depth = 1usize;
        while let Some(c) = self.next() {
            match c {
                b'(' => {
                    depth += 1;
                    out.push(c);
                }
                b')' => {
                    depth -= 1;
                    if depth == 0 {
                        return Some(out);
                    }
                    out.push(c);
                }
                b'\\' => match self.next() {
                    Some(b'n') => out.push(10),
                    Some(b'r') => out.push(13),
                    Some(b't') => out.push(9),
                    Some(b'b') => out.push(8),
                    Some(b'f') => out.push(12),
                    Some(13) => {
                        if self.peek() == Some(10) {
                            self.at += 1;
                        }
                    }
                    Some(10) => (),
                    Some(d @ b'0'..=b'7') => {
                        let mut v = d - b'0';
                        for _ in 0..2 {
                            if let Some(d @ b'0'..=b'7') = self.peek() {
                                self.at += 1;
                                v = v.wrapping_mul(8).wrapping_add(d - b'0');
                            } else {
                                break;
                            }
                        }
                        out.push(v);
                    }
                    Some(d) => out.push(d),
                    None => break,
                },
                13 => {
                    if self.peek() == Some(10) {
                        self.at += 1;
                    }
                    out.push(10);
                }
                _ => out.push(c),
            }
        }
        self.eof.then_some(out)
    }
    fn hex_string(&mut self) -> Option<Vec<u8>> {
        let mut out = Vec::new();
        let mut high = None;
        loop {
            let c = self.next();
            if c == Some(b'>') || (c.is_none() && self.eof) {
                break;
            }
            let c = c?;
            if let Some(d) = hex(c) {
                if let Some(h) = high.take() {
                    out.push(h * 16 + d);
                } else {
                    high = Some(d);
                }
            }
        }
        if let Some(h) = high {
            out.push(h * 16);
        }
        Some(out)
    }
    fn token(&mut self) -> Option<(u32, Vec<u8>)> {
        loop {
            self.skip();
            let Some(c) = self.next() else {
                return self.eof.then_some((END, Vec::new()));
            };
            let empty = Vec::new();
            return Some(match c {
                b'/' => (NAME, self.name()?),
                b'(' => (LITERAL, self.literal()?),
                b'<' => {
                    if self.peek() == Some(b'<') {
                        self.at += 1;
                        (DICT_OPEN, empty)
                    } else {
                        (HEX, self.hex_string()?)
                    }
                }
                b'>' => {
                    if self.peek() == Some(b'>') {
                        self.at += 1;
                    } else if self.peek().is_none() && !self.eof {
                        return None;
                    }
                    (DICT_CLOSE, empty)
                }
                b'[' => (ARRAY_OPEN, empty),
                b']' => (ARRAY_CLOSE, empty),
                b'{' | b'}' => (WORD, vec![c]),
                b')' => continue, // same recovery as Kotlin
                _ => {
                    let start = self.at - 1;
                    while self.peek().is_some_and(|d| !space(d) && !delimiter(d)) {
                        self.at += 1;
                    }
                    if self.peek().is_none() && !self.eof {
                        return None;
                    }
                    let word = &self.bytes[start..self.at];
                    (if number(word) { NUM } else { WORD }, word.to_vec())
                }
            });
        }
    }
}

/// Records (start, end, kind, length, bytes). A partial final token is
/// omitted: caller can resume at its original start using the full source.
pub fn scan(data: &[u8], eof: bool) -> Option<Vec<u8>> {
    if data.len() > MAX_WINDOW {
        return None;
    }
    let mut s = Scanner {
        bytes: data,
        at: 0,
        eof,
    };
    let mut out = Vec::new();
    for _ in 0..MAX_TOKENS {
        let start = s.at;
        let Some((kind, value)) = s.token() else {
            break;
        };
        for x in [start as u32, s.at as u32, kind, value.len() as u32] {
            out.extend_from_slice(&x.to_le_bytes());
        }
        out.extend_from_slice(&value);
        // Do not tokenize a binary stream body speculatively.
        if kind == END || kind == WORD && matches!(value.as_slice(), b"stream" | b"endstream") {
            break;
        }
    }
    Some(out)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn lexical_boundaries() {
        let mut s = Scanner {
            bytes: b"% comment\r\n /N#61me (x\\053(y)\\\r\nz) <A f 1> -2.0 .2 > >",
            at: 0,
            eof: true,
        };
        for (k, v) in [
            (NAME, &b"Name"[..]),
            (LITERAL, b"x+(y)z"),
            (HEX, b"\xaf\x10"),
            (NUM, b"-2.0"),
            (NUM, b".2"),
            (DICT_CLOSE, b""),
            (DICT_CLOSE, b""),
            (END, b""),
        ] {
            assert_eq!(s.token(), Some((k, v.to_vec())));
        }
    }
    #[test]
    fn partial_window_is_not_eof() {
        for data in [&b"/abc"[..], b"(abc", b"<abc", b">", b"123", b"% x", b"   "] {
            assert!(scan(data, false).unwrap().is_empty());
            assert!(!scan(data, true).unwrap().is_empty());
        }
        let p = scan(b"1 (unfinished", false).unwrap();
        assert_eq!(p.len(), 17);
    }
}

// Object packets use a deliberately tiny tagged tree format. All scalar
// strings remain raw Latin-1 bytes, including names with # escapes.
const OBJ_NULL: u8 = 0;
const OBJ_FALSE: u8 = 1;
const OBJ_TRUE: u8 = 2;
const OBJ_NUM: u8 = 3;
const OBJ_NAME: u8 = 4;
const OBJ_STR: u8 = 5;
const OBJ_HEX: u8 = 6;
const OBJ_REF: u8 = 7;
const OBJ_ARRAY: u8 = 8;
const OBJ_DICT: u8 = 9;
const MAX_NODES: usize = 32_768;
const MAX_DEPTH: usize = 200;
fn int_out(out: &mut Vec<u8>, v: u32) {
    out.extend_from_slice(&v.to_le_bytes());
}
fn sized_out(out: &mut Vec<u8>, value: &[u8]) {
    int_out(out, value.len() as u32);
    out.extend_from_slice(value);
}
fn stop_word(t: &(u32, Vec<u8>)) -> bool {
    t.0 == WORD
        && matches!(
            t.1.as_slice(),
            b"endobj" | b"stream" | b"endstream" | b"obj" | b"xref" | b"trailer" | b"startxref"
        )
}
fn nonnegative(t: &(u32, Vec<u8>)) -> Option<u32> {
    if t.0 != NUM {
        return None;
    }
    let n: i32 = std::str::from_utf8(&t.1).ok()?.parse().ok()?;
    u32::try_from(n).ok()
}
fn object(s: &mut Scanner<'_>, out: &mut Vec<u8>, depth: usize, budget: &mut usize) -> Option<()> {
    if depth > MAX_DEPTH || *budget == 0 {
        return None;
    }
    *budget -= 1;
    let t = s.token()?;
    match t.0 {
        NUM => {
            if let Some(first) = nonnegative(&t) {
                let save = s.at;
                if let Some(generation) = nonnegative(&s.token()?) {
                    let third = s.token()?;
                    if third.0 == WORD && third.1 == b"R" {
                        out.push(OBJ_REF);
                        int_out(out, first);
                        int_out(out, generation);
                        return Some(());
                    }
                }
                s.at = save;
            }
            out.push(OBJ_NUM);
            sized_out(out, &t.1);
        }
        NAME => {
            out.push(OBJ_NAME);
            sized_out(out, &t.1);
        }
        LITERAL | HEX => {
            out.push(if t.0 == HEX { OBJ_HEX } else { OBJ_STR });
            sized_out(out, &t.1);
        }
        ARRAY_OPEN => {
            out.push(OBJ_ARRAY);
            let count_at = out.len();
            int_out(out, 0);
            let mut count = 0u32;
            loop {
                let save = s.at;
                let next = s.token()?;
                if matches!(next.0, ARRAY_CLOSE | END | DICT_CLOSE) {
                    break;
                }
                s.at = save;
                if stop_word(&next) {
                    break;
                }
                object(s, out, depth + 1, budget)?;
                count += 1;
            }
            out[count_at..count_at + 4].copy_from_slice(&count.to_le_bytes());
        }
        DICT_OPEN => {
            out.push(OBJ_DICT);
            let count_at = out.len();
            int_out(out, 0);
            let mut count = 0u32;
            loop {
                let save = s.at;
                let key = s.token()?;
                if matches!(key.0, DICT_CLOSE | END) {
                    break;
                }
                if key.0 == NAME {
                    let value_start = s.at;
                    let v = s.token()?;
                    if v.0 == DICT_CLOSE {
                        if *budget == 0 {
                            return None;
                        }
                        *budget -= 1;
                        sized_out(out, &key.1);
                        out.push(OBJ_NULL);
                        count += 1;
                        break;
                    }
                    s.at = value_start;
                    if stop_word(&v) {
                        break;
                    }
                    sized_out(out, &key.1);
                    object(s, out, depth + 1, budget)?;
                    count += 1;
                } else if stop_word(&key) {
                    s.at = save;
                    break;
                }
            }
            out[count_at..count_at + 4].copy_from_slice(&count.to_le_bytes());
        }
        WORD if t.1 == b"true" => out.push(OBJ_TRUE),
        WORD if t.1 == b"false" => out.push(OBJ_FALSE),
        _ => out.push(OBJ_NULL),
    }
    Some(())
}
/// Parse one object; no partial tree is returned at a non-EOF window edge.
/// First four bytes of the packet are the precise consumed byte count.
pub fn parse_object(data: &[u8], eof: bool) -> Option<Vec<u8>> {
    if data.len() > MAX_WINDOW {
        return None;
    }
    let mut s = Scanner {
        bytes: data,
        at: 0,
        eof,
    };
    let mut out = vec![0; 4];
    let mut budget = MAX_NODES;
    object(&mut s, &mut out, 0, &mut budget)?;
    out[..4].copy_from_slice(&(s.at as u32).to_le_bytes());
    Some(out)
}

struct Packet<'a> {
    data: &'a [u8],
    at: usize,
    budget: usize,
}
impl<'a> Packet<'a> {
    fn take(&mut self, n: usize) -> Option<&'a [u8]> {
        let end = self.at.checked_add(n)?;
        let b = self.data.get(self.at..end)?;
        self.at = end;
        Some(b)
    }
    fn int(&mut self) -> Option<u32> {
        Some(u32::from_le_bytes(self.take(4)?.try_into().ok()?))
    }
    fn sized(&mut self) -> Option<&'a [u8]> {
        let n = self.int()? as usize;
        self.take(n)
    }
}
const HEX_DIGITS: &[u8; 16] = b"0123456789ABCDEF";
const MAX_RENDER: usize = 4 * 1024 * 1024;
fn hex_out(out: &mut Vec<u8>, c: u8) {
    out.push(HEX_DIGITS[(c >> 4) as usize]);
    out.push(HEX_DIGITS[(c & 15) as usize]);
}
fn name_out(out: &mut Vec<u8>, name: &[u8]) {
    out.push(b'/');
    for &c in name {
        if !(0x21..=0x7e).contains(&c) || c == b'#' || delimiter(c) {
            out.push(b'#');
            hex_out(out, c);
        } else {
            out.push(c);
        }
    }
}
fn render(p: &mut Packet<'_>, out: &mut Vec<u8>, depth: usize) -> Option<()> {
    if depth > MAX_DEPTH || p.budget == 0 || out.len() > MAX_RENDER {
        return None;
    }
    p.budget -= 1;
    match p.take(1)?[0] {
        OBJ_NULL => out.extend_from_slice(b"null"),
        OBJ_FALSE => out.extend_from_slice(b"false"),
        OBJ_TRUE => out.extend_from_slice(b"true"),
        OBJ_NUM => out.extend_from_slice(p.sized()?),
        OBJ_NAME => name_out(out, p.sized()?),
        OBJ_REF => {
            let n = p.int()? as i32;
            let g = p.int()? as i32;
            out.extend_from_slice(format!("{n} {g} R").as_bytes());
        }
        OBJ_STR => {
            out.push(b'(');
            for &c in p.sized()? {
                match c {
                    b'\\' | b'(' | b')' => {
                        out.push(b'\\');
                        out.push(c);
                    }
                    13 => out.extend_from_slice(b"\\r"),
                    10 => out.extend_from_slice(b"\\n"),
                    _ => out.push(c),
                }
            }
            out.push(b')');
        }
        OBJ_HEX => {
            out.push(b'<');
            for &c in p.sized()? {
                hex_out(out, c);
            }
            out.push(b'>');
        }
        OBJ_ARRAY => {
            let n = p.int()?;
            if n as usize > p.budget {
                return None;
            }
            out.push(b'[');
            for i in 0..n {
                if i != 0 {
                    out.push(b' ');
                }
                render(p, out, depth + 1)?;
            }
            out.push(b']');
        }
        OBJ_DICT => {
            let n = p.int()?;
            if n as usize > p.budget {
                return None;
            }
            out.extend_from_slice(b"<<");
            for _ in 0..n {
                name_out(out, p.sized()?);
                out.push(b' ');
                render(p, out, depth + 1)?;
            }
            out.extend_from_slice(b">>");
        }
        _ => return None,
    }
    (out.len() <= MAX_RENDER).then_some(())
}
pub fn render_object(data: &[u8]) -> Option<Vec<u8>> {
    if data.len() > 1024 * 1024 {
        return None;
    }
    let mut p = Packet {
        data,
        at: 0,
        budget: MAX_NODES,
    };
    let mut out = Vec::new();
    render(&mut p, &mut out, 0)?;
    (p.at == data.len()).then_some(out)
}

#[cfg(test)]
mod object_tests {
    use super::*;
    #[test]
    fn object_roundtrip_and_window_edges() {
        let data = b"<< /A#20B [1 2 R -3 (a\\n) <F> true false null] /Z << /X 9 >> >>";
        let packet = parse_object(data, true).unwrap();
        assert_eq!(
            u32::from_le_bytes(packet[..4].try_into().unwrap()) as usize,
            data.len()
        );
        assert_eq!(
            render_object(&packet[4..]).unwrap(),
            b"<</A#20B [1 2 R -3 (a\\n) <F0> true false null]/Z <</X 9>>>>"
        );
        assert!(parse_object(b"<< /Length 4", false).is_none());
        assert!(render_object(&packet[4..packet.len() - 1]).is_none());
    }
    #[test]
    fn recursive_limit_and_recovery() {
        assert!(parse_object(&[b'['; 250], true).is_none());
        let p = parse_object(b"<< /Missing >> stream", true).unwrap();
        assert_eq!(render_object(&p[4..]).unwrap(), b"<</Missing null>>");
    }
}

// Merge-time reference mapping uses the same bounded tagged object format.
// Keep the traversal order (including dictionary order); the JVM owns lazy
// object resolution and allocation of destination object numbers.
fn visit_refs(
    p: &mut Packet<'_>,
    depth: usize,
    refs: &mut Vec<u32>,
    seen: &mut std::collections::HashSet<u32>,
) -> Option<()> {
    if depth > MAX_DEPTH || p.budget == 0 {
        return None;
    }
    p.budget -= 1;
    match p.take(1)?[0] {
        OBJ_NULL | OBJ_FALSE | OBJ_TRUE => {}
        OBJ_NUM | OBJ_NAME | OBJ_STR | OBJ_HEX => {
            p.sized()?;
        }
        OBJ_REF => {
            let n = p.int()?;
            p.int()?;
            if seen.insert(n) {
                refs.push(n);
            }
        }
        tag @ (OBJ_ARRAY | OBJ_DICT) => {
            let n = p.int()? as usize;
            if n > p.budget {
                return None;
            }
            for _ in 0..n {
                if tag == OBJ_DICT {
                    p.sized()?;
                }
                visit_refs(p, depth + 1, refs, seen)?;
            }
        }
        _ => return None,
    }
    Some(())
}
const MAX_OBJECT_PACKET: usize = 1024 * 1024;
pub fn references(data: &[u8]) -> Option<Vec<u8>> {
    if data.len() > MAX_OBJECT_PACKET {
        return None;
    }
    let mut p = Packet {
        data,
        at: 0,
        budget: MAX_NODES,
    };
    let mut refs = Vec::new();
    visit_refs(&mut p, 0, &mut refs, &mut std::collections::HashSet::new())?;
    if p.at != data.len() {
        return None;
    }
    let mut out = Vec::with_capacity(4 + refs.len() * 4);
    int_out(&mut out, refs.len() as u32);
    for n in refs {
        int_out(&mut out, n);
    }
    Some(out)
}
fn remap_tree(
    p: &mut Packet<'_>,
    depth: usize,
    out: &mut Vec<u8>,
    numbers: &std::collections::HashMap<u32, u32>,
) -> Option<()> {
    if depth > MAX_DEPTH || p.budget == 0 || out.len() > MAX_OBJECT_PACKET {
        return None;
    }
    p.budget -= 1;
    let tag = p.take(1)?[0];
    match tag {
        OBJ_NULL | OBJ_FALSE | OBJ_TRUE => out.push(tag),
        OBJ_NUM | OBJ_NAME | OBJ_STR | OBJ_HEX => {
            out.push(tag);
            sized_out(out, p.sized()?);
        }
        OBJ_REF => {
            let old = p.int()?;
            p.int()?;
            let n = *numbers.get(&old)?;
            if n == u32::MAX {
                out.push(OBJ_NULL);
            } else {
                out.push(OBJ_REF);
                int_out(out, n);
                int_out(out, 0);
            }
        }
        OBJ_ARRAY | OBJ_DICT => {
            let n = p.int()?;
            if n as usize > p.budget {
                return None;
            }
            out.push(tag);
            int_out(out, n);
            for _ in 0..n {
                if tag == OBJ_DICT {
                    sized_out(out, p.sized()?);
                }
                remap_tree(p, depth + 1, out, numbers)?;
            }
        }
        _ => return None,
    }
    Some(())
}
/// Packet: map count, pairs (old number, new number or -1 for null),
/// then object. Return the existing decode-compatible object packet.
pub fn remap(data: &[u8]) -> Option<Vec<u8>> {
    let mut p = Packet {
        data,
        at: 0,
        budget: MAX_NODES,
    };
    let count = p.int()? as usize;
    if count > MAX_NODES || data.len() > MAX_OBJECT_PACKET + 4 + MAX_NODES * 8 {
        return None;
    }
    let mut numbers = std::collections::HashMap::with_capacity(count);
    for _ in 0..count {
        let old = p.int()?;
        let new = p.int()?;
        if (new != u32::MAX && !(1..=i32::MAX as u32).contains(&new))
            || numbers.insert(old, new).is_some()
        {
            return None;
        }
    }
    let mut out = vec![0; 4]; // consumed field unused for already parsed objects
    remap_tree(&mut p, 0, &mut out, &numbers)?;
    if p.at != data.len() || out.len() > MAX_OBJECT_PACKET {
        return None;
    }
    Some(out)
}
#[cfg(test)]
mod merge_tests {
    use super::*;
    #[test]
    fn refs_and_remap_order_and_null() {
        let parsed = parse_object(
            b"<< /X [4 2 R 2 0 R 4 0 R] /Y (literal 2 0 R) /Z 9 0 R >>",
            true,
        )
        .unwrap();
        let tree = &parsed[4..];
        let refs = references(tree).unwrap();
        let ids: Vec<_> = refs
            .chunks_exact(4)
            .map(|p| u32::from_le_bytes(p.try_into().unwrap()))
            .collect();
        assert_eq!(ids, [3, 4, 2, 9]);
        let mut packet = Vec::new();
        for n in [3, 4, 10, 2, u32::MAX, 9, 11] {
            int_out(&mut packet, n);
        }
        packet.extend_from_slice(tree);
        let rewritten = remap(&packet).unwrap();
        assert_eq!(
            render_object(&rewritten[4..]).unwrap(),
            b"<</X [10 0 R null 10 0 R]/Y (literal 2 0 R)/Z 11 0 R>>"
        );
        assert!(remap(&packet[..packet.len() - 1]).is_none());
    }
}
