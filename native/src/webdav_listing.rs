//! Namespace-aware WebDAV multistatus decoder. No HTTP, URI resolution,
//! certificates, authentication, or access decisions in this parser. The
//! platform validates the same-origin href and canonical child names.
use quick_xml::{events::Event, name::ResolveResult, NsReader};
const MAX_XML: usize = 8 * 1024 * 1024;
const MAX_DEPTH: usize = 64;
const MAX_NODES: usize = 300_000;
const MAX_RESPONSES: usize = 50_000;

#[derive(Clone, Copy, PartialEq, Eq)]
enum Tag {
    Multi,
    Response,
    Href,
    Status,
    Propstat,
    Prop,
    Type,
    Collection,
    Length,
    Modified,
    Other,
}
fn tag(ns: ResolveResult<'_>, name: &[u8]) -> Option<Tag> {
    match ns {
        ResolveResult::Unknown(_) => None,
        ResolveResult::Bound(n) if n.as_ref() == b"DAV:" => Some(match name {
            b"multistatus" => Tag::Multi,
            b"response" => Tag::Response,
            b"href" => Tag::Href,
            b"status" => Tag::Status,
            b"propstat" => Tag::Propstat,
            b"prop" => Tag::Prop,
            b"resourcetype" => Tag::Type,
            b"collection" => Tag::Collection,
            b"getcontentlength" => Tag::Length,
            b"getlastmodified" => Tag::Modified,
            _ => Tag::Other,
        }),
        _ => Some(Tag::Other),
    }
}
struct Node {
    tag: Tag,
    text: String,
    children: Vec<Node>,
}
impl Node {
    fn new(tag: Tag) -> Self {
        Self {
            tag,
            text: String::new(),
            children: Vec::new(),
        }
    }
    fn matching(&self, tag: Tag) -> impl Iterator<Item = &Node> {
        self.children.iter().filter(move |n| n.tag == tag)
    }
    fn single(&self, tag: Tag) -> Option<&Node> {
        let mut it = self.matching(tag);
        let x = it.next()?;
        if it.next().is_some() {
            None
        } else {
            Some(x)
        }
    }
    fn scalar(&self) -> Option<&str> {
        // Reject nested markup inside href/status/length/date; interpreting it
        // differently across XML implementations could select the wrong file.
        self.children.is_empty().then_some(self.text.trim())
    }
}
fn xml_char(c: char) -> bool {
    matches!(c, '\t' | '\n' | '\r')
        || ('\u{20}'..='\u{d7ff}').contains(&c)
        || ('\u{e000}'..='\u{fffd}').contains(&c)
        || c >= '\u{10000}'
}
fn add_text(stack: &mut [Node], s: &str) -> Option<()> {
    if !s.chars().all(xml_char) {
        return None;
    }
    match stack.last_mut() {
        Some(n) => n.text.push_str(s),
        None if s.bytes().all(|b| matches!(b, b' ' | b'\t' | b'\r' | b'\n')) => (),
        None => return None,
    }
    Some(())
}
fn successful(s: &str) -> bool {
    let Some((version, status)) = s.strip_prefix("HTTP/").and_then(|v| v.split_once(' ')) else {
        return false;
    };
    let digits = |x: &str| !x.is_empty() && x.bytes().all(|b| b.is_ascii_digit());
    let ver = match version.split_once('.') {
        Some((a, b)) => digits(a) && digits(b),
        None => digits(version),
    };
    ver && (status == "200"
        || status
            .strip_prefix("200 ")
            .is_some_and(|r| !r.contains(['\r', '\n'])))
}
struct Entry {
    href: String,
    directory: bool,
    size: i64,
    modified: String,
}
fn parse_response(n: &Node, strict: bool) -> Option<Entry> {
    let href = n.single(Tag::Href)?.scalar()?;
    if href.is_empty() {
        return None;
    }
    if n.matching(Tag::Status).count() > 1 {
        return None;
    }
    if let Some(status) = n.single(Tag::Status) {
        if !successful(status.scalar()?) {
            return None;
        }
    }
    let mut directory = None;
    let mut size = None;
    let mut modified = String::new();
    for ps in n.matching(Tag::Propstat) {
        let Some(status) = ps.single(Tag::Status) else {
            continue;
        };
        if !successful(status.scalar()?) {
            continue;
        }
        let properties = ps.single(Tag::Prop)?;
        for ty in properties.matching(Tag::Type) {
            let dir = ty.matching(Tag::Collection).next().is_some();
            if directory.is_some_and(|d| d != dir) {
                return None;
            }
            directory = Some(dir);
        }
        for len in properties.matching(Tag::Length) {
            let n: i64 = len.scalar()?.parse().ok()?;
            if n < 0 || size.is_some_and(|s| s != n) {
                return None;
            }
            size = Some(n);
        }
        if let Some(m) = properties.single(Tag::Modified) {
            modified = m.scalar()?.to_owned();
        }
    }
    if strict && (directory.is_none() || directory == Some(false) && size.is_none()) {
        return None;
    }
    let directory = directory.unwrap_or(false);
    Some(Entry {
        href: href.to_owned(),
        directory,
        size: if directory { 0 } else { size.unwrap_or(0) },
        modified,
    })
}
fn parse(xml: &[u8], strict: bool) -> Option<Vec<Entry>> {
    if xml.len() > MAX_XML || !std::str::from_utf8(xml).ok()?.chars().all(xml_char) {
        return None;
    }
    let xml = xml.strip_prefix(b"\xef\xbb\xbf").unwrap_or(xml);
    let mut reader = NsReader::from_reader(xml);
    reader.config_mut().expand_empty_elements = true;
    let mut stack = Vec::<Node>::new();
    let mut root = false;
    let mut done = false;
    let mut declared = false;
    let mut nodes = 0usize;
    let mut rows = Vec::new();
    loop {
        let (ns, event) = reader.read_resolved_event().ok()?;
        match event {
            Event::Start(s) => {
                let t = tag(ns, s.local_name().as_ref())?;
                if stack.is_empty() {
                    if root || t != Tag::Multi {
                        return None;
                    }
                    root = true;
                }
                nodes += 1;
                if nodes > MAX_NODES || stack.len() >= MAX_DEPTH {
                    return None;
                }
                // Attribute iteration detects repeated qualified attribute names;
                // decoding also rejects undefined XML entities in attributes.
                for a in s.attributes() {
                    let a = a.ok()?;
                    if !a.unescape_value().ok()?.chars().all(xml_char) {
                        return None;
                    }
                }
                stack.push(Node::new(t));
            }
            Event::End(_) => {
                let n = stack.pop()?;
                if stack.len() == 1 {
                    if n.tag == Tag::Response {
                        if rows.len() >= MAX_RESPONSES {
                            return None;
                        }
                        rows.push(parse_response(&n, strict)?);
                    }
                } else if let Some(parent) = stack.last_mut() {
                    parent.children.push(n);
                } else {
                    done = true;
                }
            }
            Event::Text(t) => add_text(&mut stack, &t.xml10_content().ok()?)?,
            Event::CData(t) => {
                if stack.is_empty() {
                    return None;
                }
                add_text(&mut stack, &t.xml10_content().ok()?)?;
            }
            Event::GeneralRef(r) => {
                if stack.is_empty() {
                    return None;
                }
                if let Some(c) = r.resolve_char_ref().ok()? {
                    add_text(&mut stack, c.encode_utf8(&mut [0; 4]))?;
                } else {
                    add_text(
                        &mut stack,
                        match r.as_ref() {
                            b"amp" => "&",
                            b"lt" => "<",
                            b"gt" => ">",
                            b"apos" => "'",
                            b"quot" => "\"",
                            _ => return None,
                        },
                    )?;
                }
            }
            Event::Decl(d) => {
                if root || declared {
                    return None;
                }
                declared = true;
                if d.version().ok()?.as_ref() != b"1.0" {
                    return None;
                }
                if let Some(enc) = d.encoding() {
                    if !enc.ok()?.eq_ignore_ascii_case(b"utf-8") {
                        return None;
                    }
                }
            }
            Event::DocType(_) => return None,
            Event::Comment(_) | Event::PI(_) => (),
            Event::Eof => break,
            Event::Empty(_) => return None,
        }
    }
    if !root || !done || !stack.is_empty() {
        return None;
    }
    Some(rows)
}
pub fn listing(xml: &[u8], strict: bool) -> Vec<u8> {
    let Some(rows) = parse(xml, strict) else {
        return Vec::new();
    };
    let mut out = Vec::new();
    out.extend_from_slice(&(rows.len() as u32).to_be_bytes());
    for r in rows {
        out.extend_from_slice(&(r.href.len() as u32).to_be_bytes());
        out.extend_from_slice(r.href.as_bytes());
        out.push(u8::from(r.directory));
        out.extend_from_slice(&r.size.to_be_bytes());
        out.extend_from_slice(&(r.modified.len() as u32).to_be_bytes());
        out.extend_from_slice(r.modified.as_bytes());
    }
    out
}
#[cfg(test)]
mod tests {
    use super::*;
    const VALID: &str = r#"<d:multistatus xmlns:d="DAV:" xmlns:x="other"><d:response><d:href>/a&amp;b/سلام</d:href><d:propstat><d:prop><d:resourcetype/><d:getcontentlength>12</d:getcontentlength><d:getlastmodified>Wed, 01 Jan 2025 00:00:00 GMT</d:getlastmodified><x:getcontentlength>999</x:getcontentlength></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>"#;
    #[test]
    fn namespaces_entities_and_size() {
        let r = parse(VALID.as_bytes(), true).unwrap();
        assert_eq!(r.len(), 1);
        assert_eq!(r[0].href, "/a&b/سلام");
        assert_eq!(r[0].size, 12);
        assert!(!r[0].directory);
        assert!(listing(VALID.as_bytes(), true).len() > 20);
    }
    #[test]
    fn bad_listings_fail_closed() {
        for s in [
            VALID.replace("DAV:", "bad:"),
            VALID.replace("12</d:getcontentlength>", "-1</d:getcontentlength>"),
            VALID.replace("HTTP/1.1 200 OK", "HTTP/1.1 404 Nope"),
            VALID.replace("/a&amp;b", "/a&external;"),
            VALID.replace("<d:href>", "<d:href/><d:href>"),
            format!("<!DOCTYPE d [<!ENTITY external SYSTEM 'file:///etc/passwd'>]>{VALID}"),
            format!("{VALID}{VALID}"),
        ] {
            assert!(listing(s.as_bytes(), true).is_empty(), "{s}");
        }
        assert!(listing(&VALID.as_bytes()[..VALID.len() - 2], true).is_empty());
    }
    #[test]
    fn collection_can_lack_length_but_not_type() {
        let xml = VALID
            .replace(
                "<d:resourcetype/>",
                "<d:resourcetype><d:collection/></d:resourcetype>",
            )
            .replace("<d:getcontentlength>12</d:getcontentlength>", "");
        assert!(parse(xml.as_bytes(), true).unwrap()[0].directory);
        assert!(parse(
            xml.replace("<d:resourcetype><d:collection/></d:resourcetype>", "")
                .as_bytes(),
            true
        )
        .is_none());
    }
}
