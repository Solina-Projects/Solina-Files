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
