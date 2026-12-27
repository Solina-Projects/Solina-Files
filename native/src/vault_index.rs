//! Version-one encrypted index plaintext codec. Disk JSON field names and
//! defaults are unchanged. No passwords, keys, or blob contents enter here.
//! The JNI packet is private, ephemeral, and never written to disk.
use crate::json_tool::{parse_document, Output, Value};
use std::collections::{HashMap, HashSet};
use zeroize::Zeroize;

pub const MAX_BYTES: usize = 16 * 1024 * 1024;
const MAX_ROWS: usize = 50_000;
const MAX_TEXT: usize = 16 * 1024;
const MAX_DEPTH: usize = 64;
const MAGIC: &[u8] = b"VIX1";

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
struct Row<'a> {
    path: &'a str,
    dir: bool,
    blob: Option<&'a str>,
    size: i64,
    modified: i64,
    added: i64,
    origin: Option<&'a str>,
}

fn blob_name(s: &str) -> bool {
    s.len() == 32
        && s.bytes()
            .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
}
fn valid_path(s: &str) -> bool {
    s.len() <= MAX_TEXT
        && s.starts_with('/')
        && !s.contains(['\\', '\0'])
        && s[1..].split('/').count() <= MAX_DEPTH
        && s[1..]
            .split('/')
            .all(|c| !c.is_empty() && c != "." && c != ".." && c.encode_utf16().count() <= 4096)
}
fn validate(rows: &[Row<'_>]) -> Option<()> {
    if rows.len() > MAX_ROWS {
        return None;
    }
    let mut paths = HashMap::with_capacity(rows.len());
    let mut blobs = HashSet::with_capacity(rows.len());
    let mut total = 0i64;
    let mut budget = 0usize;
    for r in rows {
        if !valid_path(r.path)
            || r.size < 0
            || r.origin.is_some_and(|s| s.len() > MAX_TEXT)
            || paths.insert(r.path, r.dir).is_some()
        {
            return None;
        }
        budget = budget
            .checked_add(r.path.len())?
            .checked_add(r.origin.map_or(0, str::len))?;
        if budget > MAX_BYTES {
            return None;
        }
        if r.dir {
            if r.blob.is_some() || r.size != 0 {
                return None;
            }
        } else {
            let b = r.blob?;
            if !blob_name(b) || !blobs.insert(b) {
                return None;
            }
            total = total.checked_add(r.size)?;
        }
    }
    for r in rows {
        let p = r.path.rsplit_once('/')?.0;
        if !p.is_empty() && paths.get(p) != Some(&true) {
            return None;
        }
    }
    Some(())
}
fn field<'a, 'b>(v: &'a [(String, Value<'b>)], k: &str) -> Option<&'a Value<'b>> {
    v.iter().find(|(key, _)| key == k).map(|(_, v)| v)
}
fn object<'a, 'b>(v: &'a Value<'b>) -> Option<&'a [(String, Value<'b>)]> {
    match v {
        Value::Object(v) => Some(v),
        _ => None,
    }
}
fn text<'a>(v: &'a Value<'_>) -> Option<&'a str> {
    match v {
        Value::String(s) => Some(s),
        _ => None,
    }
}
fn optional_text<'a>(v: Option<&'a Value<'_>>) -> Option<Option<&'a str>> {
    match v {
        None | Some(Value::Null) => Some(None),
        Some(v) => Some(Some(text(v)?)),
    }
}
fn number(v: Option<&Value<'_>>, default: i64) -> Option<i64> {
    match v {
        None => Some(default),
        Some(Value::Number(s)) => s.parse().ok(),
        _ => None,
    }
}
fn parse_rows<'a>(document: &'a Value<'_>) -> Option<Vec<Row<'a>>> {
    let obj = object(document)?;
    if number(field(obj, "version"), 1)? != 1 {
        return None;
    }
    let values = match field(obj, "entries") {
        None => return Some(Vec::new()),
        Some(Value::Array(v)) if v.len() <= MAX_ROWS => v,
        _ => return None,
    };
    let mut rows = Vec::with_capacity(values.len());
    for v in values {
        let o = object(v)?;
        rows.push(Row {
            path: text(field(o, "path")?)?,
            dir: match field(o, "dir") {
                None => false,
                Some(Value::Bool(b)) => *b,
                _ => return None,
            },
            blob: optional_text(field(o, "blob"))?,
            size: number(field(o, "size"), 0)?,
            modified: number(field(o, "modified"), 0)?,
            added: number(field(o, "added"), 0)?,
            origin: optional_text(field(o, "origin"))?,
        });
    }
    validate(&rows)?;
    Some(rows)
}
// Strings in parsed successful documents hold path/origin metadata. Erase
// those buffers on drop (the JVM's unavoidable immutable strings are separate).
struct Document<'a>(Value<'a>);
impl Drop for Document<'_> {
    fn drop(&mut self) {
        fn wipe(v: &mut Value<'_>) {
            match v {
                Value::String(s) => s.zeroize(),
                Value::Object(fields) => {
                    for (k, v) in fields {
                        k.zeroize();
                        wipe(v);
                    }
                }
                Value::Array(values) => values.iter_mut().for_each(wipe),
                _ => {}
            }
        }
        wipe(&mut self.0);
    }
}
fn add(out: &mut Vec<u8>, data: &[u8]) -> Option<()> {
    if data.len() > MAX_BYTES.checked_sub(out.len())? {
        return None;
    }
    out.extend_from_slice(data);
    Some(())
}
fn packet_text(out: &mut Vec<u8>, s: Option<&str>) -> Option<()> {
    if let Some(s) = s {
        add(out, &(i32::try_from(s.len()).ok()?).to_be_bytes())?;
        add(out, s.as_bytes())
    } else {
        add(out, &(-1i32).to_be_bytes())
    }
}
fn packet(rows: &[Row<'_>]) -> Option<Vec<u8>> {
    let mut out = zeroize::Zeroizing::new(Vec::new());
    add(&mut out, MAGIC)?;
    add(&mut out, &(rows.len() as u32).to_be_bytes())?;
    for r in rows {
        packet_text(&mut out, Some(r.path))?;
        add(&mut out, &[r.dir as u8])?;
        packet_text(&mut out, r.blob)?;
        for v in [r.size, r.modified, r.added] {
            add(&mut out, &v.to_be_bytes())?;
        }
        packet_text(&mut out, r.origin)?;
    }
    Some(std::mem::take(&mut *out))
}
struct Reader<'a>(&'a [u8]);
impl<'a> Reader<'a> {
    fn take(&mut self, len: usize) -> Option<&'a [u8]> {
        let (a, b) = self.0.split_at_checked(len)?;
        self.0 = b;
        Some(a)
    }
    fn i32(&mut self) -> Option<i32> {
        Some(i32::from_be_bytes(self.take(4)?.try_into().ok()?))
    }
    fn i64(&mut self) -> Option<i64> {
        Some(i64::from_be_bytes(self.take(8)?.try_into().ok()?))
    }
    fn text(&mut self) -> Option<Option<&'a str>> {
        let n = self.i32()?;
        if n == -1 {
            return Some(None);
        }
        let n = usize::try_from(n).ok()?;
        if n > MAX_TEXT {
            return None;
        }
        Some(Some(std::str::from_utf8(self.take(n)?).ok()?))
    }
}
fn read_packet(bytes: &[u8]) -> Option<Vec<Row<'_>>> {
    let mut r = Reader(bytes);
    if r.take(4)? != MAGIC {
        return None;
    }
    let n = usize::try_from(r.i32()?).ok()?;
    if n > MAX_ROWS || n > r.0.len() / 37 {
        return None;
    }
    let mut rows = Vec::with_capacity(n);
    for _ in 0..n {
        rows.push(Row {
            path: r.text()??,
            dir: match r.take(1)?[0] {
                0 => false,
                1 => true,
                _ => return None,
            },
            blob: r.text()?,
            size: r.i64()?,
            modified: r.i64()?,
            added: r.i64()?,
            origin: r.text()?,
        });
    }
    if !r.0.is_empty() {
        return None;
    }
    validate(&rows)?;
    Some(rows)
}
fn json(rows: &[Row<'_>]) -> Option<Vec<u8>> {
    // Match Kotlin's defaults=false representation. Existing readers also
    // accept explicit default fields, but keeping output compact saves IO.
    struct W(Output);
    impl Drop for W {
        fn drop(&mut self) {
            self.0 .0.zeroize();
        }
    }
    let mut w = W(Output(Vec::new()));
    let out = &mut w.0;
    if rows.is_empty() {
        out.add(b"{}")?;
    } else {
        out.add(b"{\"entries\":[")?;
        for (i, r) in rows.iter().enumerate() {
            if i != 0 {
                out.add(b",")?;
            }
            out.add(b"{\"path\":")?;
            out.quote(r.path)?;
            if r.dir {
                out.add(b",\"dir\":true")?;
            }
            if let Some(b) = r.blob {
                out.add(b",\"blob\":")?;
                out.quote(b)?;
            }
            for (key, n) in [
                (",\"size\":", r.size),
                (",\"modified\":", r.modified),
                (",\"added\":", r.added),
            ] {
                if n != 0 {
                    out.add(key.as_bytes())?;
                    out.add(n.to_string().as_bytes())?;
                }
            }
            if let Some(origin) = r.origin {
                out.add(b",\"origin\":")?;
                out.quote(origin)?;
            }
            out.add(b"}")?;
        }
        out.add(b"]}")?;
    }
    Some(std::mem::take(&mut out.0))
}
pub fn transcode(data: &[u8], to_disk: bool) -> Option<Vec<u8>> {
    if data.len() > MAX_BYTES {
        return None;
    }
    if to_disk {
        json(&read_packet(data)?)
    } else {
        let doc = Document(parse_document(data, MAX_BYTES, 500_000)?);
        packet(&parse_rows(&doc.0)?)
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn compatible_json_roundtrip() {
        let bytes=br#"{"version":1,"entries":[{"path":"/folder","dir":true,"modified":9},{"path":"/folder/\u0633\u0644\u0627\u0645","blob":"00112233445566778899aabbccddeeff","size":123,"origin":"a\nb","added":-1,"future":true}]}"#;
        let p = transcode(bytes, false).unwrap();
        let out = transcode(&p, true).unwrap();
        assert_eq!(transcode(&out, false), Some(p.clone()));
        assert!(std::str::from_utf8(&out).unwrap().contains("سلام"));
        assert_eq!(
            transcode(&transcode(b"{}", false).unwrap(), true),
            Some(b"{}".to_vec())
        );
        for i in 0..p.len() {
            assert!(transcode(&p[..i], true).is_none());
        }
    }
    #[test]
    fn rejects_unsafe_inventories() {
        let blob = "00112233445566778899aabbccddeeff";
        for s in [
            format!(r#"{{"entries":[{{"path":"/missing/x","blob":"{blob}"}}]}}"#),
            format!(
                r#"{{"entries":[{{"path":"/x","blob":"{blob}"}},{{"path":"/y","blob":"{blob}"}}]}}"#
            ),
            format!(r#"{{"entries":[{{"path":"/x/../y","blob":"{blob}"}}]}}"#),
            r#"{"version":2}"#.into(),
            r#"{"entries":[{"path":"/","dir":true}]}"#.into(),
            r#"{"entries":[{"path":"/x","blob":"../../escape"}]}"#.into(),
            r#"{"entries":[{"path":"/x","dir":true,"size":1}]}"#.into(),
            r#"{"entries":[{"path":"/x","dir":true},{"path":"/x","dir":true}]}"#.into(),
        ] {
            assert!(transcode(s.as_bytes(), false).is_none(), "{s}");
        }
    }
}
