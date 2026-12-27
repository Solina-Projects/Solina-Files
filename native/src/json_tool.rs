//! Bounded strict JSON parser, tree packet and lossless numeric formatter.
//! Nonstandard JSON and duplicate object keys defer to the legacy parser.
use std::collections::HashSet;
const MAX_INPUT: usize = 2 * 1024 * 1024;
const MAX_OUTPUT: usize = 16 * 1024 * 1024;
const MAX_NODES: usize = 100_000;
const MAX_DEPTH: usize = 128;

#[derive(Debug)]
pub(crate) enum Value<'a> {
    Object(Vec<(String, Value<'a>)>),
    Array(Vec<Value<'a>>),
    String(String),
    Number(&'a str),
    Bool(bool),
    Null,
}
struct Parser<'a> {
    text: &'a str,
    at: usize,
    budget: usize,
}
impl<'a> Parser<'a> {
    fn peek(&self) -> Option<u8> {
        self.text.as_bytes().get(self.at).copied()
    }
    fn skip(&mut self) {
        while self
            .peek()
            .is_some_and(|c| matches!(c, b' ' | b'\t' | b'\r' | b'\n'))
        {
            self.at += 1;
        }
    }
    fn take(&mut self, b: u8) -> Option<()> {
        if self.peek()? != b {
            return None;
        }
        self.at += 1;
        Some(())
    }
    fn literal(&mut self, s: &str) -> Option<()> {
        if !self.text.get(self.at..)?.starts_with(s) {
            return None;
        }
        self.at += s.len();
        Some(())
    }
    fn hex(&mut self) -> Option<u16> {
        let s = self.text.as_bytes().get(self.at..self.at.checked_add(4)?)?;
        let mut v = 0u16;
        for &c in s {
            let digit = (c as char).to_digit(16)? as u16;
            v = v * 16 + digit;
        }
        self.at += 4;
        Some(v)
    }
    fn string(&mut self) -> Option<String> {
        self.take(b'"')?;
        let mut s = String::new();
        let mut start = self.at;
        loop {
            let c = self.peek()?;
            match c {
                b'"' => {
                    s.push_str(self.text.get(start..self.at)?);
                    self.at += 1;
                    return Some(s);
                }
                b'\\' => {
                    s.push_str(self.text.get(start..self.at)?);
                    self.at += 1;
                    let code = self.peek()?;
                    self.at += 1;
                    s.push(match code {
                        b'"' => '"',
                        b'\\' => '\\',
                        b'/' => '/',
                        b'b' => '\u{8}',
                        b'f' => '\u{c}',
                        b'n' => '\n',
                        b'r' => '\r',
                        b't' => '\t',
                        b'u' => {
                            let a = self.hex()?;
                            if (0xd800..=0xdbff).contains(&a) {
                                self.literal("\\u")?;
                                let b = self.hex()?;
                                if !(0xdc00..=0xdfff).contains(&b) {
                                    return None;
                                }
                                char::from_u32(
                                    0x10000 + ((a as u32 - 0xd800) << 10) + b as u32 - 0xdc00,
                                )?
                            } else {
                                char::from_u32(a as u32)?
                            }
                        }
                        _ => return None,
                    });
                    start = self.at;
                }
                0..=31 => return None,
                _ => self.at += 1,
            }
        }
    }
    fn digits(&mut self) -> Option<()> {
        let start = self.at;
        while self.peek().is_some_and(|c| c.is_ascii_digit()) {
            self.at += 1;
        }
        (self.at > start).then_some(())
    }
    fn number(&mut self) -> Option<&'a str> {
        let start = self.at;
        if self.peek() == Some(b'-') {
            self.at += 1;
        }
        match self.peek()? {
            b'0' => self.at += 1,
            b'1'..=b'9' => self.digits()?,
            _ => return None,
        }
        if self.peek() == Some(b'.') {
            self.at += 1;
            self.digits()?;
        }
        if matches!(self.peek(), Some(b'e' | b'E')) {
            self.at += 1;
            if matches!(self.peek(), Some(b'+' | b'-')) {
                self.at += 1;
            }
            self.digits()?;
        }
        self.text.get(start..self.at)
    }
    fn value(&mut self, depth: usize) -> Option<Value<'a>> {
        if depth > MAX_DEPTH || self.budget == 0 {
            return None;
        }
        self.budget -= 1;
        self.skip();
        Some(match self.peek()? {
            b'{' => {
                self.at += 1;
                self.skip();
                let mut entries = Vec::new();
                let mut keys = HashSet::new();
                if self.peek() != Some(b'}') {
                    loop {
                        self.skip();
                        let k = self.string()?;
                        if !keys.insert(k.clone()) {
                            return None;
                        }
                        self.skip();
                        self.take(b':')?;
                        entries.push((k, self.value(depth + 1)?));
                        self.skip();
                        if self.peek() != Some(b',') {
                            break;
                        }
                        self.at += 1;
                    }
                }
                self.take(b'}')?;
                Value::Object(entries)
            }
            b'[' => {
                self.at += 1;
                self.skip();
                let mut values = Vec::new();
                if self.peek() != Some(b']') {
                    loop {
                        values.push(self.value(depth + 1)?);
                        self.skip();
                        if self.peek() != Some(b',') {
                            break;
                        }
                        self.at += 1;
                    }
                }
                self.take(b']')?;
                Value::Array(values)
            }
            b'"' => Value::String(self.string()?),
            b'-' | b'0'..=b'9' => Value::Number(self.number()?),
            b't' => {
                self.literal("true")?;
                Value::Bool(true)
            }
            b'f' => {
                self.literal("false")?;
                Value::Bool(false)
            }
            b'n' => {
                self.literal("null")?;
                Value::Null
            }
            _ => return None,
        })
    }
}

pub(crate) struct Output(pub(crate) Vec<u8>);
impl Output {
    pub(crate) fn add(&mut self, data: &[u8]) -> Option<()> {
        if data.len() > MAX_OUTPUT.saturating_sub(self.0.len()) {
            return None;
        }
        self.0.extend_from_slice(data);
        Some(())
    }
    fn len(&mut self, n: usize) -> Option<()> {
        self.add(&(n as u32).to_le_bytes())
    }
    fn text(&mut self, s: &str) -> Option<()> {
        self.len(s.len())?;
        self.add(s.as_bytes())
    }
    fn tree(&mut self, v: &Value<'_>) -> Option<()> {
        match v {
            Value::Object(items) => {
                self.add(&[0])?;
                self.len(items.len())?;
                for (k, v) in items {
                    self.text(k)?;
                    self.tree(v)?;
                }
            }
            Value::Array(items) => {
                self.add(&[1])?;
                self.len(items.len())?;
                for v in items {
                    self.tree(v)?;
                }
            }
            Value::String(s) => {
                self.add(&[2])?;
                self.text(s)?;
            }
            Value::Number(s) => {
                self.add(&[3])?;
                self.text(s)?;
            }
            Value::Bool(true) => self.add(&[4])?,
            Value::Bool(false) => self.add(&[5])?,
            Value::Null => self.add(&[6])?,
        }
        Some(())
    }
    fn indent(&mut self, pretty: bool, depth: usize) -> Option<()> {
        if pretty {
            self.add(b"\n")?;
            self.add(&[b' '; MAX_DEPTH * 2 + 2][..depth * 2])?;
        }
        Some(())
    }
    pub(crate) fn quote(&mut self, s: &str) -> Option<()> {
        self.add(b"\"")?;
        for c in s.chars() {
            match c {
                '"' => self.add(b"\\\"")?,
                '\\' => self.add(b"\\\\")?,
                '\n' => self.add(b"\\n")?,
                '\r' => self.add(b"\\r")?,
                '\t' => self.add(b"\\t")?,
                '\u{8}' => self.add(b"\\b")?,
                '\u{c}' => self.add(b"\\f")?,
                '\u{0}'..='\u{1f}' => {
                    const HEX: &[u8] = b"0123456789abcdef";
                    self.add(&[
                        b'\\',
                        b'u',
                        b'0',
                        b'0',
                        HEX[(c as usize) >> 4],
                        HEX[(c as usize) & 15],
                    ])?;
                }
                _ => self.add(c.encode_utf8(&mut [0u8; 4]).as_bytes())?,
            }
        }
        self.add(b"\"")
    }
    fn format(&mut self, v: &Value<'_>, pretty: bool, depth: usize) -> Option<()> {
        match v {
            Value::Object(items) => {
                self.add(b"{")?;
                for (i, (k, v)) in items.iter().enumerate() {
                    if i != 0 {
                        self.add(b",")?;
                    }
                    self.indent(pretty, depth + 1)?;
                    self.quote(k)?;
                    self.add(if pretty { b": " } else { b":" })?;
                    self.format(v, pretty, depth + 1)?;
                }
                if !items.is_empty() {
                    self.indent(pretty, depth)?;
                }
                self.add(b"}")?;
            }
            Value::Array(items) => {
                self.add(b"[")?;
                for (i, v) in items.iter().enumerate() {
                    if i != 0 {
                        self.add(b",")?;
                    }
                    self.indent(pretty, depth + 1)?;
                    self.format(v, pretty, depth + 1)?;
                }
                if !items.is_empty() {
                    self.indent(pretty, depth)?;
                }
                self.add(b"]")?;
            }
            Value::String(s) => self.quote(s)?,
            Value::Number(s) => self.add(s.as_bytes())?,
            Value::Bool(true) => self.add(b"true")?,
            Value::Bool(false) => self.add(b"false")?,
            Value::Null => self.add(b"null")?,
        }
        Some(())
    }
}

// 0 tree, 1 pretty, 2 compact, 3 strict-valid marker. None permits compatibility.
pub(crate) fn parse_document(data: &[u8], max_bytes: usize, max_nodes: usize) -> Option<Value<'_>> {
    if data.len() > max_bytes {
        return None;
    }
    let text = std::str::from_utf8(data).ok()?;
    let mut p = Parser {
        text,
        at: 0,
        budget: max_nodes,
    };
    let v = p.value(0)?;
    p.skip();
    (p.at == text.len()).then_some(v)
}

pub fn process(data: &[u8], mode: i32) -> Option<Vec<u8>> {
    let v = parse_document(data, MAX_INPUT, MAX_NODES)?;
    let mut out = Output(Vec::new());
    match mode {
        0 => out.tree(&v)?,
        1 | 2 => out.format(&v, mode == 1, 0)?,
        3 => out.add(&[1])?,
        _ => return None,
    }
    Some(out.0)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn exact_numbers_and_unicode() {
        let json = r#" { "سلام" : ["\uD83D\uDE42", "\u0000", -123456789012345678901.2300e+999, true, null] } "#;
        let compact = process(json.as_bytes(), 2).unwrap();
        assert_eq!(
            String::from_utf8(compact.clone()).unwrap(),
            r#"{"سلام":["🙂","\u0000",-123456789012345678901.2300e+999,true,null]}"#
        );
        assert_eq!(process(&compact, 0), process(json.as_bytes(), 0));
        assert_eq!(process(&process(&compact, 1).unwrap(), 2), Some(compact));
        assert_eq!(process(br#""x""#, 2).unwrap(), br#""x""#);
    }
    #[test]
    fn strict_and_bounded() {
        for s in [
            "01",
            "1e",
            "1.",
            "[1,]",
            "true false",
            r#""\uD800""#,
            r#"{"a":1,"\u0061":2}"#,
            r#"{"a":}"#,
            "null!",
        ] {
            assert!(process(s.as_bytes(), 0).is_none(), "{s}");
        }
        let deep = format!("{}0{}", "[".repeat(130), "]".repeat(130));
        assert!(process(deep.as_bytes(), 0).is_none());
    }
}
