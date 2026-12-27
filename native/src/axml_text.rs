//! Find translatable XML attributes in the rendered AXML document. Exact
//! UTF-16 ranges, never a regex match in comments, text, CDATA or another
//! attribute's value. This is a bounded lexical scanner, not an XML parser
//! or an entity resolver; DTDs are deliberately unsupported.
const LIMIT: usize = 8_000_000;
const ROW_LIMIT: usize = 200_000;
const ATTRS: &[&str] = &[
    "text",
    "hint",
    "title",
    "contentDescription",
    "label",
    "summary",
    "textOn",
    "textOff",
    "dialogTitle",
    "subtitle",
];
#[derive(Debug, PartialEq, Eq)]
struct Row {
    line: usize,
    name: (usize, usize),
    value: (usize, usize),
}
fn eq(s: &[u16], x: &str) -> bool {
    s.iter().copied().eq(x.bytes().map(u16::from))
}
fn start(s: &[u16], i: usize, x: &str) -> bool {
    s.get(i..i.saturating_add(x.len()))
        .is_some_and(|v| eq(v, x))
}
fn whitespace(c: u16) -> bool {
    matches!(c, 9 | 10 | 13 | 32)
}
fn name_char(c: u16) -> bool {
    matches!(c,45|46|48..=57|58|65..=90|95|97..=122|128..=65535)
}
struct Cursor<'a> {
    s: &'a [u16],
    i: usize,
    line: usize,
    last_cr: bool,
}
impl<'a> Cursor<'a> {
    fn peek(&self) -> Option<u16> {
        self.s.get(self.i).copied()
    }
    fn step(&mut self) -> Option<u16> {
        let c = self.peek()?;
        if c == 13 || c == 10 && !self.last_cr {
            self.line += 1;
        }
        self.last_cr = c == 13;
        self.i += 1;
        Some(c)
    }
    fn skip(&mut self, n: usize) -> Option<()> {
        for _ in 0..n {
            self.step()?;
        }
        Some(())
    }
    fn space(&mut self) {
        while self.peek().is_some_and(whitespace) {
            self.step();
        }
    }
    fn name(&mut self) -> Option<(usize, usize)> {
        let a = self.i;
        while self.peek().is_some_and(name_char) {
            self.step();
            if self.i - a > 4096 {
                return None;
            }
        }
        (self.i > a).then_some((a, self.i))
    }
    fn expect(&mut self, x: u16) -> Option<()> {
        (self.step()? == x).then_some(())
    }
    fn until(&mut self, pattern: &str) -> Option<()> {
        while !start(self.s, self.i, pattern) {
            self.step()?;
        }
        self.skip(pattern.len())
    }
}
fn scan(s: &[u16]) -> Option<Vec<Row>> {
    if s.len() > LIMIT {
        return None;
    }
    let mut c = Cursor {
        s,
        i: 0,
        line: 1,
        last_cr: false,
    };
    let mut out = Vec::new();
    let mut stack: Vec<(usize, usize)> = Vec::new();
    let mut root = false;
    let mut budget = 0usize;
    while let Some(p) = c.peek() {
        if p != 60 {
            if stack.is_empty() && !whitespace(p) && !(c.i == 0 && p == 0xfeff) {
                return None;
            }
            c.step();
            continue;
        }
        if start(s, c.i, "<!--") {
            c.skip(4)?;
            c.until("-->")?;
            continue;
        }
        if start(s, c.i, "<![CDATA[") {
            if stack.is_empty() {
                return None;
            }
            c.skip(9)?;
            c.until("]]>")?;
            continue;
        }
        if start(s, c.i, "<?") {
            c.skip(2)?;
            c.until("?>")?;
            continue;
        }
        if start(s, c.i, "<!") {
            return None;
        } // no DTD or external entities
        c.step()?;
        if c.peek() == Some(47) {
            c.step()?;
            let tag = c.name()?;
            c.space();
            c.expect(62)?;
            let previous = stack.pop()?;
            if s[tag.0..tag.1] != s[previous.0..previous.1] {
                return None;
            }
            continue;
        }
        let tag = c.name()?;
        if stack.is_empty() {
            if root {
                return None;
            }
            root = true;
        }
        if stack.len() >= 128 {
            return None;
        }
        stack.push(tag);
        let mut attributes = std::collections::HashSet::new();
        loop {
            let before = c.i;
            c.space();
            if c.peek() == Some(62) {
                c.step()?;
                break;
            }
            if start(s, c.i, "/>") {
                c.skip(2)?;
                stack.pop()?;
                break;
            }
            if c.i == before {
                return None;
            }
            let line = c.line;
            let name = c.name()?;
            let n = &s[name.0..name.1];
            if !attributes.insert(n) {
                return None;
            }
            budget += 1;
            if budget > ROW_LIMIT {
                return None;
            }
            c.space();
            c.expect(61)?;
            c.space();
            let quote = c.step()?;
            if quote != 34 && quote != 39 {
                return None;
            }
            let a = c.i;
            while c.peek() != Some(quote) {
                if c.step()? == 60 {
                    return None;
                }
            }
            let z = c.i;
            c.step()?;
            let local = n.iter().rposition(|&x| x == 58).map_or(n, |i| &n[i + 1..]);
            // For a rendered text reference @/?, preserve the ARSC path.
            if ATTRS.iter().any(|attr| eq(local, attr))
                && a < z
                && !matches!(s[a], 64 | 63)
                && s[a..z].iter().any(|&x| !whitespace(x))
            {
                out.push(Row {
                    line,
                    name,
                    value: (a, z),
                });
            }
        }
        budget += 1;
        if budget > ROW_LIMIT {
            return None;
        }
    }
    (root && stack.is_empty()).then_some(out)
}
pub fn packet(bytes: &[u8]) -> Option<Vec<u8>> {
    if bytes.len() % 2 != 0 || bytes.len() / 2 > LIMIT {
        return None;
    }
    let source = bytes
        .chunks_exact(2)
        .map(|p| u16::from_be_bytes([p[0], p[1]]))
        .collect::<Vec<_>>();
    let rows = scan(&source)?;
    let mut out = Vec::with_capacity(4 + rows.len() * 20);
    out.extend_from_slice(&(rows.len() as u32).to_be_bytes());
    for r in rows {
        for n in [r.line, r.name.0, r.name.1, r.value.0, r.value.1] {
            out.extend_from_slice(&(n as u32).to_be_bytes());
        }
    }
    Some(out)
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn ranges_are_actual_attributes() {
        let text="<?xml version=\"1.0\"?>\r\n<root text=\"سلام\" hint='a&amp;b' title=\"@string/name\">\n<!-- text=\"hidden\" --><![CDATA[text=\"hidden\"]]>\n<x android:text=\"hello 😀\" title=\"?\"/>\n</root>";
        let s = text.encode_utf16().collect::<Vec<_>>();
        let rows = scan(&s).unwrap();
        assert_eq!(rows.len(), 3);
        assert_eq!(rows[0].line, 2);
        assert_eq!(rows[2].line, 4);
        assert_eq!(
            String::from_utf16(&s[rows[2].value.0..rows[2].value.1]).unwrap(),
            "hello 😀"
        );
    }
    #[test]
    fn rejects_bad_structure() {
        for s in [
            "<!DOCTYPE x><x/>",
            "<x><y></x>",
            "<x text=\"oops>",
            "<x text='a' text='b'/>",
            "<x/><y/>",
            "<x text='a'title='b'/>",
        ] {
            assert!(scan(&s.encode_utf16().collect::<Vec<_>>()).is_none(), "{s}");
        }
    }
}
