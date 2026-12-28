//! Stream plain PDF paragraphs into a DOCX package without materializing
//! the expanded document XML. Android supplies the shared OOXML templates
//! and paragraph direction from its Unicode database.
use std::io::{self, Cursor, Seek, SeekFrom, Write};
use zip::{write::SimpleFileOptions, CompressionMethod, ZipWriter};
const PARTS: [&str; 6] = [
    "[Content_Types].xml",
    "_rels/.rels",
    "word/_rels/document.xml.rels",
    "word/styles.xml",
    "docProps/core.xml",
    "docProps/app.xml",
];
const DOC: &str = "word/document.xml";
const HEADER:&str="<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:body>";
const END: &str = "</w:body></w:document>";
const BREAK: &str = "<w:p><w:r><w:br w:type=\"page\"/></w:r></w:p>";
const MAX_ZIP: u64 = 32 * 1024 * 1024;
const MAX_XML: usize = 64 * 1024 * 1024;
const MAX_LINES: usize = 250_000;
const MAX_PAGES: usize = 20_000;
fn invalid() -> io::Error {
    io::ErrorKind::InvalidData.into()
}
struct Request<'a>(&'a [u8]);
impl<'a> Request<'a> {
    fn take(&mut self, n: usize) -> io::Result<&'a [u8]> {
        let (part, tail) = self.0.split_at_checked(n).ok_or_else(invalid)?;
        self.0 = tail;
        Ok(part)
    }
    fn count(&mut self, limit: usize) -> io::Result<usize> {
        let n = u32::from_be_bytes(self.take(4)?.try_into().map_err(|_| invalid())?) as usize;
        if n > limit {
            return Err(invalid());
        }
        Ok(n)
    }
    fn text(&mut self) -> io::Result<&'a str> {
        let n = self.count(16 * 1024 * 1024)?;
        std::str::from_utf8(self.take(n)?).map_err(|_| invalid())
    }
}
// ZIP seeks back to patch each local header. Limit the high-water mark,
// rather than charging rewritten bytes a second time.
#[derive(Default)]
struct Sink(Cursor<Vec<u8>>);
impl Write for Sink {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        if self.0.position().saturating_add(buf.len() as u64) > MAX_ZIP {
            return Err(invalid());
        }
        self.0.write(buf)
    }
    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}
impl Seek for Sink {
    fn seek(&mut self, pos: SeekFrom) -> io::Result<u64> {
        let end = self.0.seek(pos)?;
        if end > MAX_ZIP {
            return Err(invalid());
        }
        Ok(end)
    }
}
struct Document<W> {
    writer: W,
    remaining: usize,
}
impl<W: Write> Document<W> {
    fn emit(&mut self, s: &str) -> io::Result<()> {
        self.remaining = self.remaining.checked_sub(s.len()).ok_or_else(invalid)?;
        self.writer.write_all(s.as_bytes())
    }
    fn paragraph(&mut self, s: &str, rtl: bool) -> io::Result<()> {
        if s.is_empty() {
            return self.emit("<w:p/>");
        }
        self.emit("<w:p>")?;
        if rtl {
            self.emit("<w:pPr><w:bidi/></w:pPr>")?;
        }
        self.emit("<w:r><w:t xml:space=\"preserve\">")?;
        let mut start = 0;
        for (i, c) in s.char_indices() {
            let esc = match c {
                '&' => "&amp;",
                '<' => "&lt;",
                '>' => "&gt;",
                '"' => "&quot;",
                '\'' => "&apos;",
                '\t' => "</w:t><w:tab/><w:t xml:space=\"preserve\">",
                '\n' => "</w:t><w:br/><w:t xml:space=\"preserve\">",
                '\r' if s.as_bytes().get(i + 1) == Some(&10) => "",
                '\r' => "</w:t><w:br/><w:t xml:space=\"preserve\">",
                '\u{fffe}' | '\u{ffff}' | '\0'..='\u{1f}' => " ",
                _ => continue,
            };
            self.emit(&s[start..i])?;
            self.emit(esc)?;
            start = i + c.len_utf8();
        }
        self.emit(&s[start..])?;
        self.emit("</w:t></w:r></w:p>")
    }
    fn pages(&mut self, r: &mut Request<'_>) -> io::Result<()> {
        let pages = r.count(MAX_PAGES)?;
        let mut budget = MAX_LINES;
        self.emit(HEADER)?;
        for page in 0..pages {
            if page != 0 {
                self.emit(BREAK)?;
            }
            let n = r.count(budget)?;
            budget -= n;
            for _ in 0..n {
                let rtl = match r.take(1)?[0] {
                    0 => false,
                    1 => true,
                    _ => return Err(invalid()),
                };
                self.paragraph(r.text()?, rtl)?;
            }
        }
        if !r.0.is_empty() {
            return Err(invalid());
        }
        self.emit(END)
    }
}
fn package(bytes: &[u8]) -> io::Result<Vec<u8>> {
    let mut r = Request(bytes);
    if r.take(4)? != b"DXW1" {
        return Err(invalid());
    }
    let mut zip = ZipWriter::new(Sink::default());
    let options = SimpleFileOptions::default().compression_method(CompressionMethod::Deflated);
    for name in PARTS {
        let part = r.text()?;
        if part.is_empty() {
            return Err(invalid());
        }
        zip.start_file(name, options)?;
        zip.write_all(part.as_bytes())?;
    }
    zip.start_file(DOC, options)?;
    {
        let mut doc = Document {
            writer: io::BufWriter::with_capacity(65536, &mut zip),
            remaining: MAX_XML,
        };
        doc.pages(&mut r)?;
        doc.writer.flush()?;
    }
    Ok(zip.finish()?.0.into_inner())
}
pub fn write(bytes: &[u8]) -> Option<Vec<u8>> {
    package(bytes).ok()
}
#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Read;
    fn packet() -> Vec<u8> {
        let mut b = b"DXW1".to_vec();
        for _ in PARTS {
            b.extend(4u32.to_be_bytes());
            b.extend(b"<x/>");
        }
        b.extend(2u32.to_be_bytes());
        for text in ["سلام & <x>", "A\r\nB\tC"] {
            b.extend(1u32.to_be_bytes());
            b.push(u8::from(!text.is_ascii()));
            b.extend((text.len() as u32).to_be_bytes());
            b.extend(text.as_bytes());
        }
        b
    }
    #[test]
    fn roundtrip() {
        let bytes = write(&packet()).unwrap();
        let mut z = zip::ZipArchive::new(Cursor::new(bytes)).unwrap();
        assert_eq!(z.len(), 7);
        let mut xml = String::new();
        z.by_name(DOC).unwrap().read_to_string(&mut xml).unwrap();
        assert!(xml.contains("سلام &amp; &lt;x&gt;"));
        assert_eq!(xml.matches("<w:bidi/>").count(), 1);
        assert_eq!(xml.matches("<w:br/>").count(), 1);
        assert_eq!(xml.matches(BREAK).count(), 1);
        assert!(xml.contains("<w:tab/>"));
    }
    #[test]
    fn reject_partial_and_excess() {
        let mut b = packet();
        b.pop();
        assert!(write(&b).is_none());
        b.push(255);
        assert!(write(&b).is_none());
        let mut doc = Document {
            writer: Vec::new(),
            remaining: 64,
        };
        assert!(doc.paragraph(&"&".repeat(50), false).is_err());
        assert!(doc.writer.len() <= 64);
        let mut sink = Sink::default();
        sink.seek(SeekFrom::Start(MAX_ZIP)).unwrap();
        assert!(sink.write_all(b"x").is_err());
    }
}
