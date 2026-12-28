//! Render validated Android binary XML in two passes. The first pass finds
//! directly mixed content. The second keeps just the open element stack
//! rather than retaining an expanded tree of attributes and text nodes.
use std::borrow::Cow;
use std::collections::{HashMap, HashSet};

const ABSENT: u32 = u32::MAX;
const MAX_BYTES: usize = 32 * 1024 * 1024;
const MAX_SCOPE_WORK: usize = 8_000_000;
const BEGIN_NS: u32 = 0x100;
const END_NS: u32 = 0x101;
const BEGIN: u32 = 0x102;
const END: u32 = 0x103;
const TEXT: u32 = 0x104;

fn word(data: &[u8], at: usize) -> Option<u32> {
    Some(u32::from_le_bytes(
        data.get(at..at.checked_add(4)?)?.try_into().ok()?,
    ))
}

struct Pool<'a> {
    values: Vec<Cow<'a, str>>,
}

impl<'a> Pool<'a> {
    fn load(bytes: &'a [u8], start: usize, size: usize) -> Option<Self> {
        let ranges = crate::tooling::axml_pool(bytes, start, size)?;
        let utf8 = word(&ranges, 0)? == 1;
        let mut values = Vec::with_capacity(ranges.len() / 8);
        let mut remaining = MAX_BYTES;
        for pair in ranges[4..].chunks_exact(8) {
            let offset = word(pair, 0)? as usize;
            let len = word(pair, 4)? as usize;
            let raw = bytes.get(offset..offset.checked_add(len)?)?;
            let value = if utf8 {
                Cow::Borrowed(std::str::from_utf8(raw).ok()?)
            } else {
                let units = raw
                    .chunks_exact(2)
                    .map(|p| u16::from_le_bytes([p[0], p[1]]));
                let text = char::decode_utf16(units)
                    .collect::<Result<String, _>>()
                    .ok()?;
                Cow::Owned(text)
            };
            remaining = remaining.checked_sub(value.len())?;
            values.push(value);
        }
        Some(Self { values })
    }

    fn get(&self, key: u32) -> Option<&str> {
        self.values.get(key as usize).map(|v| v.as_ref())
    }

    fn optional(&self, key: u32) -> Option<&str> {
        if key == ABSENT {
            Some("")
        } else {
            self.get(key)
        }
    }

    fn value(&self, raw: u32, kind: u8, data: u32) -> Option<Cow<'_, str>> {
        let literal = self.optional(raw)?;
        let owned = match kind {
            0 => return Some(Cow::Borrowed(literal)),
            1 => format!("@0x{data:08x}"),
            2 => format!("?0x{data:08x}"),
            3 => return Some(Cow::Borrowed(self.get(data)?)),
            // JVM Float.toString has platform-specific shortest rounding.
            // Only admit exact, ordinary decimal integers here.
            4 => integer_float(f32::from_bits(data))?,
            5 | 6 => complex(data, kind == 6)?,
            16 => (data as i32).to_string(),
            17 => format!("0x{data:x}"),
            18 => return Some(Cow::Borrowed(if data == 0 { "false" } else { "true" })),
            28..=31 => format!("#{data:08x}"),
            _ if raw != ABSENT => return Some(Cow::Borrowed(literal)),
            _ => format!("0x{data:x}"),
        };
        Some(Cow::Owned(owned))
    }
}

fn integer_float(value: f32) -> Option<String> {
    if value.abs() >= 10_000_000.0 || value.fract() != 0.0 {
        return None;
    }
    if value == 0.0 && value.is_sign_negative() {
        return Some("-0".into());
    }
    Some((value as i32).to_string())
}

fn complex(data: u32, fraction: bool) -> Option<String> {
    let shift = [8, 15, 23, 31][((data >> 4) & 3) as usize];
    let mantissa = (data & 0xffffff00) as i32;
    let value = mantissa as f32 / (1u32 << shift) as f32;
    let unit = (data & 15) as usize;
    let (number, label) = if fraction {
        (value * 100., ["%", "%p"].get(unit).copied().unwrap_or(""))
    } else {
        (
            value,
            ["px", "dip", "sp", "pt", "in", "mm"]
                .get(unit)
                .copied()
                .unwrap_or(""),
        )
    };
    Some(integer_float(number)? + label)
}

struct Output(String);
impl Output {
    fn add(&mut self, text: &str) -> Option<()> {
        if text.len() > MAX_BYTES - self.0.len() {
            return None;
        }
        self.0.push_str(text);
        Some(())
    }
    fn indent(&mut self, depth: usize) -> Option<()> {
        for _ in 0..depth {
            self.add("  ")?;
        }
        Some(())
    }
    fn escape(&mut self, text: &str, attribute: bool) -> Option<()> {
        let mut start = 0;
        for (i, c) in text.bytes().enumerate() {
            let entity = match c {
                b'&' => "&amp;",
                b'<' => "&lt;",
                b'>' => "&gt;",
                b'"' if attribute => "&quot;",
                b'\n' if attribute => "&#10;",
                b'\r' if attribute => "&#13;",
                b'\t' if attribute => "&#9;",
                _ => continue,
            };
            self.add(&text[start..i])?;
            self.add(entity)?;
            start = i + 1;
        }
        self.add(&text[start..])
    }
    fn attribute(&mut self, name: &str, value: &str) -> Option<()> {
        self.add(" ")?;
        self.add(name)?;
        self.add("=\"")?;
        self.escape(value, true)?;
        self.add("\"")
    }
}

struct Shape {
    empty: bool,
    mixed: bool,
}

// A child element contributes structure, not mixed content. A text event
// contributes to its immediate parent even if the decoded value is empty.
fn shapes(events: &[u8]) -> Option<Vec<Shape>> {
    let mut open: Vec<usize> = Vec::new();
    let mut result: Vec<Shape> = Vec::new();
    for record in events.chunks_exact(24) {
        match word(record, 0)? {
            BEGIN => {
                if let Some(&parent) = open.last() {
                    result[parent].empty = false;
                }
                open.push(result.len());
                result.push(Shape {
                    empty: true,
                    mixed: false,
                });
            }
            TEXT => {
                let parent = &mut result[*open.last()?];
                parent.empty = false;
                parent.mixed = true;
            }
            END => {
                open.pop()?;
            }
            BEGIN_NS | END_NS => {}
            _ => return None,
        }
    }
    open.is_empty().then_some(result)
}

struct Binding<'a> {
    prefix: &'a str,
    uri: &'a str,
    depth: usize,
}

#[derive(Default)]
struct Scope<'a> {
    active: Vec<Binding<'a>>,
    pending: usize,
    // Prefix shadowing is by decoded name, not by pool index.
    latest: HashMap<&'a str, Vec<usize>>,
    work: usize,
}

impl<'a> Scope<'a> {
    fn push(&mut self, b: Binding<'a>) -> Option<()> {
        self.work = self.work.checked_add(b.prefix.len())?;
        if self.work > MAX_SCOPE_WORK {
            return None;
        }
        let stack = self.latest.entry(b.prefix).or_default();
        if let Some(&index) = stack.last() {
            if self.active[index].depth == b.depth {
                return None;
            }
        }
        stack.push(self.active.len());
        self.active.push(b);
        self.pending += 1;
        Some(())
    }

    fn pop(&mut self) -> Option<()> {
        if self.pending != 0 {
            return None;
        }
        let binding = self.active.pop()?;
        let stack = self.latest.get_mut(binding.prefix)?;
        if stack.pop()? != self.active.len() {
            return None;
        }
        if stack.is_empty() {
            self.latest.remove(binding.prefix);
        }
        Some(())
    }

    fn declare(&mut self, out: &mut Output, depth: usize) -> Option<()> {
        let from = self.active.len().checked_sub(self.pending)?;
        for binding in &self.active[from..] {
            if binding.depth != depth {
                return None;
            }
            out.add(" xmlns")?;
            if !binding.prefix.is_empty() {
                out.add(":")?;
                out.add(binding.prefix)?;
            }
            out.add("=\"")?;
            out.escape(binding.uri, true)?;
            out.add("\"")?;
        }
        self.pending = 0;
        Some(())
    }

    fn qualified(
        &mut self,
        pool: &Pool<'_>,
        ns: u32,
        name: u32,
        attribute: bool,
    ) -> Option<String> {
        let local = pool.get(name)?;
        if local.is_empty() {
            return None;
        }
        if ns == ABSENT {
            return Some(local.to_owned());
        }
        let target = pool.get(ns)?;
        for (i, b) in self.active.iter().enumerate().rev() {
            self.work = self
                .work
                .checked_add(1 + b.prefix.len() + b.uri.len().min(target.len()))?;
            if self.work > MAX_SCOPE_WORK {
                return None;
            }
            if attribute && b.prefix.is_empty() {
                continue;
            }
            if self.latest.get(b.prefix)?.last() != Some(&i) || b.uri != target {
                continue;
            }
            if b.prefix.is_empty() {
                return Some(local.to_owned());
            }
            return Some(format!("{}:{local}", b.prefix));
        }
        None
    }
}

struct Frame {
    name: String,
    pretty: bool,
    children_pretty: bool,
    empty: bool,
}

fn typed<'a>(pool: &'a Pool<'_>, bytes: &[u8], at: usize) -> Option<Cow<'a, str>> {
    pool.value(word(bytes, at)?, *bytes.get(at + 7)?, word(bytes, at + 8)?)
}

pub fn render(data: &[u8]) -> Option<Vec<u8>> {
    let scan = crate::axml::scan(data)?;
    let pool = Pool::load(data, word(&scan, 0)? as usize, word(&scan, 4)? as usize)?;
    let events = scan.get(12..)?;
    let mut structure = shapes(events)?.into_iter();
    let mut stack: Vec<Frame> = Vec::new();
    let mut scope = Scope::default();
    let mut out = Output("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n".to_owned());
    for record in events.chunks_exact(24) {
        let at = word(record, 4)? as usize;
        let a = word(data, at)?;
        let b = word(data, at + 4)?;
        match word(record, 0)? {
            BEGIN_NS => scope.push(Binding {
                prefix: pool.optional(a)?,
                uri: pool.get(b)?,
                depth: stack.len(),
            })?,
            END_NS => scope.pop()?,
            BEGIN => {
                let shape = structure.next()?;
                let pretty = stack.last().map_or(true, |frame| frame.children_pretty);
                if pretty {
                    out.indent(stack.len())?;
                }
                let name = scope.qualified(&pool, a, b, false)?;
                out.add("<")?;
                out.add(&name)?;
                scope.declare(&mut out, stack.len())?;
                let first = word(record, 12)? as usize;
                let count = word(record, 16)? as usize;
                let stride = word(record, 20)? as usize;
                let mut names = HashSet::with_capacity(count);
                for i in 0..count {
                    let p = first + i * stride;
                    let key = scope.qualified(&pool, word(data, p)?, word(data, p + 4)?, true)?;
                    let value = typed(&pool, data, p + 8)?;
                    out.attribute(&key, &value)?;
                    if !names.insert(key) {
                        return None;
                    }
                }
                let children_pretty = pretty && !shape.mixed;
                if shape.empty {
                    out.add(" />")?;
                } else {
                    out.add(">")?;
                    if children_pretty {
                        out.add("\n")?;
                    }
                }
                stack.push(Frame {
                    name,
                    pretty,
                    children_pretty,
                    empty: shape.empty,
                });
            }
            END => {
                if scope.pending != 0 {
                    return None;
                }
                let frame = stack.pop()?;
                if !frame.empty {
                    if frame.children_pretty {
                        out.indent(stack.len())?;
                    }
                    out.add("</")?;
                    out.add(&frame.name)?;
                    out.add(">")?;
                }
                if frame.pretty {
                    out.add("\n")?;
                }
            }
            TEXT => {
                if scope.pending != 0 {
                    return None;
                }
                out.escape(&typed(&pool, data, at)?, false)?;
            }
            _ => return None,
        }
    }
    if !scope.active.is_empty() || !stack.is_empty() || structure.next().is_some() {
        return None;
    }
    Some(out.0.into_bytes())
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn shadowing_is_local() {
        let pool = Pool {
            values: ["a", "b", "name"].into_iter().map(Cow::Borrowed).collect(),
        };
        let mut s = Scope::default();
        let mut out = Output(String::new());
        s.push(Binding {
            prefix: "x",
            uri: "a",
            depth: 0,
        })
        .unwrap();
        s.declare(&mut out, 0).unwrap();
        s.push(Binding {
            prefix: "x",
            uri: "b",
            depth: 1,
        })
        .unwrap();
        s.declare(&mut out, 1).unwrap();
        assert!(s.qualified(&pool, 0, 2, false).is_none());
        assert_eq!(s.qualified(&pool, 1, 2, true).unwrap(), "x:name");
        s.pop().unwrap();
        assert_eq!(s.qualified(&pool, 0, 2, true).unwrap(), "x:name");
        assert_eq!(out.0, " xmlns:x=\"a\" xmlns:x=\"b\"");
    }
    #[test]
    fn default_namespace_never_qualifies_attributes() {
        let pool = Pool {
            values: vec![Cow::Borrowed("urn"), Cow::Borrowed("key")],
        };
        let mut scope = Scope::default();
        scope
            .push(Binding {
                prefix: "",
                uri: "urn",
                depth: 0,
            })
            .unwrap();
        assert_eq!(scope.qualified(&pool, 0, 1, false).unwrap(), "key");
        assert!(scope.qualified(&pool, 0, 1, true).is_none());
        assert!(scope.pop().is_none());
        assert!(scope
            .push(Binding {
                prefix: "",
                uri: "other",
                depth: 0
            })
            .is_none());
    }
    #[test]
    fn typed_values() {
        let pool = Pool {
            values: vec![Cow::Borrowed("hello")],
        };
        for (kind, bits, expected) in [
            (0, 0, ""),
            (1, 1, "@0x00000001"),
            (2, 0x7f010203, "?0x7f010203"),
            (3, 0, "hello"),
            (4, (-0.0f32).to_bits(), "-0"),
            (5, 0x1001, "16dip"),
            (6, 0x101, "100%p"),
            (16, u32::MAX, "-1"),
            (17, 12, "0xc"),
            (18, 1, "true"),
            (18, 0, "false"),
            (28, 0x100, "#00000100"),
            (55, 8, "0x8"),
        ] {
            assert_eq!(pool.value(ABSENT, kind, bits).unwrap(), expected)
        }
        assert!(pool.value(ABSENT, 4, 0.1f32.to_bits()).is_none());
        assert!(pool.value(ABSENT, 3, 1).is_none());
        assert!(pool.value(1, 0, 0).is_none());
    }
    #[test]
    fn text_and_attribute_escaping() {
        let mut out = Output(String::new());
        out.attribute("name", "الف😀\n\"<&>\r\t").unwrap();
        out.escape("سلام\n\"<&>", false).unwrap();
        assert_eq!(
            out.0,
            " name=\"الف😀&#10;&quot;&lt;&amp;&gt;&#13;&#9;\"سلام\n\"&lt;&amp;&gt;"
        );
    }
}
