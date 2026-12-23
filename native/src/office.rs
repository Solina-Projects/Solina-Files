//! Text/metadata extraction for zipped Office document XML parts. No rendering
//! and no archive extraction or external entity resolution take place here.
use quick_xml::{
    events::{BytesStart, Event},
    Reader,
};
const MAX_XML: usize = 8 * 1024 * 1024;
const MAX_OUTPUT: usize = 12 * 1024 * 1024;
const MAX_ROWS: usize = 100_000;
const MAX_DEPTH: usize = 128;

fn xml_char(c: char) -> bool {
    matches!(c, '\t' | '\n' | '\r')
        || c >= '\u{20}' && c <= '\u{d7ff}'
        || c >= '\u{e000}' && c <= '\u{fffd}'
        || c >= '\u{10000}'
}
fn word(data: &[u8], at: &mut usize) -> Option<usize> {
    let end = at.checked_add(4)?;
    let v = u32::from_le_bytes(data.get(*at..end)?.try_into().ok()?) as usize;
    *at = end;
    Some(v)
}
fn slice<'a>(data: &'a [u8], at: &mut usize, n: usize) -> Option<&'a [u8]> {
    let end = at.checked_add(n)?;
    let v = data.get(*at..end)?;
    *at = end;
    Some(v)
}
fn sized<'a>(data: &'a [u8], at: &mut usize) -> Option<&'a [u8]> {
    let n = word(data, at)?;
    slice(data, at, n)
}
struct Output {
    rows: Vec<String>,
    bytes: usize,
}
impl Output {
    fn new() -> Self {
        Self {
            rows: Vec::new(),
            bytes: 0,
        }
    }
    fn add(&mut self, s: String) -> Option<()> {
        self.bytes = self.bytes.checked_add(s.len() + 4)?;
        if self.rows.len() >= MAX_ROWS || self.bytes > MAX_OUTPUT {
            return None;
        }
        self.rows.push(s);
        Some(())
    }
    fn finish(self) -> Vec<u8> {
        let mut out = Vec::with_capacity(self.bytes + 4);
        out.extend_from_slice(&(self.rows.len() as u32).to_le_bytes());
        for v in self.rows {
            out.extend_from_slice(&(v.len() as u32).to_le_bytes());
            out.extend_from_slice(v.as_bytes());
        }
        out
    }
}
#[derive(Clone, Copy)]
enum Kind {
    Props,
    Docx,
    Shared,
    Sheet,
    Pptx,
    Odf,
}
impl Kind {
    fn from(n: i32) -> Option<Self> {
        Some(match n {
            0 => Self::Props,
            1 => Self::Docx,
            2 => Self::Shared,
            3 => Self::Sheet,
            4 => Self::Pptx,
            5 => Self::Odf,
            _ => return None,
        })
    }
}
struct Preview<'a> {
    kind: Kind,
    output: Output,
    line: String,
    cell: String,
    shared: Vec<&'a str>,
    cell_type: String,
    in_item: bool,
    in_row: bool,
    in_value: bool,
    in_inline: bool,
    props: [String; 4],
    prop: Option<(usize, usize)>,
}
impl<'a> Preview<'a> {
    fn new(kind: Kind, shared: Vec<&'a str>) -> Self {
        Self {
            kind,
            output: Output::new(),
            line: String::new(),
            cell: String::new(),
            shared,
            cell_type: String::new(),
            in_item: false,
            in_row: false,
            in_value: false,
            in_inline: false,
            props: Default::default(),
            prop: None,
        }
    }
    fn flush(&mut self, empty: bool) -> Option<()> {
        if empty || !self.line.is_empty() {
            self.output.add(std::mem::take(&mut self.line))?;
        }
        Some(())
    }
    fn start(
        &mut self,
        name: &[u8],
        tag: &BytesStart<'_>,
        depth: usize,
        decoder: quick_xml::encoding::Decoder,
    ) -> Option<()> {
        let mut typ = None;
        for a in tag.attributes() {
            let a = a.ok()?;
            if a.key.as_ref() == b"t" {
                typ = Some(a.decode_and_unescape_value(decoder).ok()?.into_owned());
            }
        }
        match self.kind {
            Kind::Props => {
                if self.prop.is_some() {
                    return None;
                }
                if let Some(idx) = match name {
                    b"title" => Some(0),
                    b"creator" => Some(1),
                    b"created" => Some(2),
                    b"modified" => Some(3),
                    _ => None,
                } {
                    self.prop = Some((idx, depth));
                    self.props[idx].clear();
                }
            }
            Kind::Docx => match name {
                b"p" => self.flush(false)?,
                b"tab" => self.line.push('\t'),
                b"br" => self.line.push('\n'),
                _ => (),
            },
            Kind::Pptx => {
                if name == b"p" {
                    self.flush(false)?;
                }
            }
            Kind::Odf => match name {
                b"p" | b"h" => self.flush(false)?,
                b"tab" => self.line.push('\t'),
                b"line-break" => self.line.push('\n'),
                _ => (),
            },
            Kind::Shared => {
                if name == b"si" {
                    self.in_item = true;
                    self.line.clear();
                }
            }
            Kind::Sheet => match name {
                b"row" => {
                    self.in_row = true;
                    self.line.clear();
                }
                b"c" if self.in_row => {
                    self.cell_type = typ.unwrap_or_default();
                    self.cell.clear();
                    self.in_inline = false;
                }
                b"v" if self.in_row => self.in_value = true,
                b"is" if self.in_row => self.in_inline = true,
                _ => (),
            },
        }
        Some(())
    }
    fn end(&mut self, name: &[u8], depth: usize) -> Option<()> {
        match self.kind {
            Kind::Props => {
                if self.prop.is_some_and(|(_, d)| d == depth) {
                    self.prop = None;
                }
            }
            Kind::Shared => {
                if name == b"si" && self.in_item {
                    self.flush(true)?;
                    self.in_item = false;
                }
            }
            Kind::Sheet => match name {
                b"row" if self.in_row => {
                    self.flush(true)?;
                    self.in_row = false;
                }
                b"c" if self.in_row => {
                    let value = match self.cell_type.as_str() {
                        "s" => self
                            .cell
                            .parse::<i32>()
                            .ok()
                            .and_then(|i| usize::try_from(i).ok())
                            .and_then(|i| self.shared.get(i).copied())
                            .unwrap_or(""),
                        "e" => "",
                        _ => self.cell.as_str(),
                    };
                    if !value.is_empty() {
                        let additional = value.len() + usize::from(!self.line.is_empty());
                        if additional > MAX_OUTPUT.saturating_sub(self.line.len()) {
                            return None;
                        }
                        if !self.line.is_empty() {
                            self.line.push('\t');
                        }
                        self.line.push_str(value);
                    }
                    self.cell_type.clear();
                    self.cell.clear();
                }
                b"v" => self.in_value = false,
                b"is" => self.in_inline = false,
                _ => (),
            },
            _ => (),
        }
        Some(())
    }
    fn text(&mut self, text: &str) -> Option<()> {
        if !text.chars().all(xml_char) {
            return None;
        }
        let target = match self.kind {
            Kind::Props => self.prop.map(|(i, _)| &mut self.props[i]),
            Kind::Docx | Kind::Pptx | Kind::Odf => Some(&mut self.line),
            Kind::Shared if self.in_item => Some(&mut self.line),
            Kind::Sheet if self.in_row && (self.in_value || self.in_inline) => Some(&mut self.cell),
            _ => None,
        };
        if let Some(s) = target {
            if text.len() > MAX_OUTPUT.saturating_sub(s.len()) {
                return None;
            }
            s.push_str(text);
        }
        Some(())
    }
    fn finish(mut self) -> Option<Vec<u8>> {
        match self.kind {
            Kind::Props => {
                for v in self.props {
                    self.output.add(v)?;
                }
            }
            Kind::Docx | Kind::Pptx | Kind::Odf => self.flush(false)?,
            _ => (),
        }
        Some(self.output.finish())
    }
}
/// Mode 3 (sheet) has an explicit input packet containing the XML and the
/// shared strings. Other modes receive one raw UTF-8 XML entry.
pub fn extract(data: &[u8], mode: i32) -> Option<Vec<u8>> {
    let kind = Kind::from(mode)?;
    let (xml, shared) = if matches!(kind, Kind::Sheet) {
        let mut at = 0;
        let xml = sized(data, &mut at)?;
        let n = word(data, &mut at)?;
        if n > MAX_ROWS {
            return None;
        }
        let mut shared = Vec::with_capacity(n);
        for _ in 0..n {
            shared.push(std::str::from_utf8(sized(data, &mut at)?).ok()?);
        }
        if at != data.len() {
            return None;
        }
        (xml, shared)
    } else {
        (data, Vec::new())
    };
    if xml.len() > MAX_XML {
        return None;
    }
    if !std::str::from_utf8(xml).ok()?.chars().all(xml_char) {
        return None;
    }
    let mut reader = Reader::from_reader(xml);
    reader.config_mut().expand_empty_elements = true;
    let mut preview = Preview::new(kind, shared);
    let mut depth = 0usize;
    let mut roots = 0usize;
    loop {
        match reader.read_event().ok()? {
            Event::Start(s) => {
                if depth == 0 {
                    roots += 1;
                    if roots > 1 {
                        return None;
                    }
                }
                depth += 1;
                if depth > MAX_DEPTH {
                    return None;
                }
                preview.start(s.local_name().as_ref(), &s, depth, reader.decoder())?;
            }
            Event::End(e) => {
                if depth == 0 {
                    return None;
                }
                preview.end(e.local_name().as_ref(), depth)?;
                depth -= 1;
            }
            Event::Text(t) => {
                let text = t.xml10_content().ok()?;
                if depth > 0 {
                    preview.text(&text)?;
                } else if !text.trim().is_empty() {
                    return None;
                }
            }
            Event::CData(t) => {
                if depth == 0 {
                    return None;
                }
                preview.text(&t.xml10_content().ok()?)?;
            }
            Event::GeneralRef(r) => {
                if depth == 0 {
                    return None;
                }
                if let Some(c) = r.resolve_char_ref().ok()? {
                    preview.text(c.encode_utf8(&mut [0u8; 4]))?;
                } else {
                    let text = match r.as_ref() {
                        b"amp" => "&",
                        b"lt" => "<",
                        b"gt" => ">",
                        b"quot" => "\"",
                        b"apos" => "'",
                        _ => return None,
                    };
                    preview.text(text)?;
                }
            }
            Event::Decl(d) => {
                if let Some(enc) = d.encoding() {
                    let enc = enc.ok()?;
                    if !enc.eq_ignore_ascii_case(b"utf-8") {
                        return None;
                    }
                }
            }
            Event::DocType(_) => return None, // no DTD/entities/network access
            Event::Eof => break,
            Event::Comment(_) | Event::PI(_) => (),
            Event::Empty(_) => return None,
        }
    }
    if depth != 0 || roots != 1 {
        return None;
    }
    preview.finish()
}
#[cfg(test)]
mod tests {
    use super::*;
    fn strings(p: &[u8]) -> Vec<String> {
        let mut at = 0;
        let n = word(p, &mut at).unwrap();
        (0..n)
            .map(|_| String::from_utf8(sized(p, &mut at).unwrap().to_vec()).unwrap())
            .collect()
    }
    #[test]
    fn docx_and_entities() {
        let xml="<w:document xmlns:w='urn:w'><w:p><w:t>سلام &amp; &#x1F642;</w:t><w:tab/><w:t>A</w:t></w:p><w:p>second</w:p></w:document>";
        assert_eq!(
            strings(&extract(xml.as_bytes(), 1).unwrap()),
            ["سلام & 🙂\tA", "second"]
        );
        assert!(extract(
            b"<!DOCTYPE x [<!ENTITY x SYSTEM 'file:///etc/passwd'>]><x>&x;</x>",
            1
        )
        .is_none());
        assert!(extract(b"<x><p></x>", 1).is_none());
    }
    #[test]
    fn props_and_sheet() {
        let p = extract(b"<r><title>A</title><creator>B</creator></r>", 0).unwrap();
        assert_eq!(strings(&p), ["A", "B", "", ""]);
        let xml = b"<sheet><row><c t='s'><v>0</v></c><c><v>42</v></c></row></sheet>";
        let mut p = (xml.len() as u32).to_le_bytes().to_vec();
        p.extend_from_slice(xml);
        p.extend_from_slice(&1u32.to_le_bytes());
        p.extend_from_slice(&3u32.to_le_bytes());
        p.extend_from_slice(b"abc");
        assert_eq!(strings(&extract(&p, 3).unwrap()), ["abc\t42"]);
    }
}
