//! Read-only JKS v1/v2 envelope parser. Encrypted key and DER certificate
//! bytes remain in the caller's original buffer; only verified source spans
//! cross JNI. Password integrity, ASN.1 and private-key crypto stay in JVM.
use crate::queue_record::decode_modified;
const MAX_INPUT: usize = 32 * 1024 * 1024;
const MAX_ENTRIES: usize = 10_000;
const MAX_CERT: usize = 4 * 1024 * 1024;
const MAX_KEY: usize = 8 * 1024 * 1024;
const MAX_CHAIN: usize = 256;
const MAX_CERTS: usize = 100_000;
const MAGIC: u32 = 0xfeedfeed;
type Range = (usize, usize);
struct Read<'a> {
    b: &'a [u8],
    i: usize,
}
impl<'a> Read<'a> {
    fn take(&mut self, n: usize) -> Option<&'a [u8]> {
        let end = self.i.checked_add(n)?;
        let v = self.b.get(self.i..end)?;
        self.i = end;
        Some(v)
    }
    fn u16(&mut self) -> Option<usize> {
        Some(u16::from_be_bytes(self.take(2)?.try_into().ok()?) as usize)
    }
    fn u32(&mut self) -> Option<u32> {
        Some(u32::from_be_bytes(self.take(4)?.try_into().ok()?))
    }
    fn i64(&mut self) -> Option<i64> {
        Some(i64::from_be_bytes(self.take(8)?.try_into().ok()?))
    }
    fn utf(&mut self) -> Option<(Range, Vec<u16>)> {
        let start = self.i;
        let n = self.u16()?;
        let u = decode_modified(self.take(n)?)?;
        Some(((start, self.i), u))
    }
    fn bytes(&mut self, max: usize) -> Option<Range> {
        let n = self.u32()? as usize;
        if n == 0 || n > max {
            return None;
        }
        let start = self.i;
        self.take(n)?;
        Some((start, self.i))
    }
    fn cert(&mut self, version: u32) -> Option<Range> {
        if version == 2 {
            let (_, kind) = self.utf()?;
            let s = String::from_utf16(&kind).ok()?;
            if !s.eq_ignore_ascii_case("X.509") && !s.eq_ignore_ascii_case("X509") {
                return None;
            }
        }
        self.bytes(MAX_CERT)
    }
}
#[derive(Debug, PartialEq, Eq)]
struct Row {
    alias: Range,
    created: i64,
    key: Option<Range>,
    certs: Vec<Range>,
}
fn parse(bytes: &[u8]) -> Option<(usize, Vec<Row>)> {
    if bytes.len() < 32 || bytes.len() > MAX_INPUT {
        return None;
    }
    // JKS always ends with the 20-byte store integrity digest, including
    // listing operations where the user did not supply a password.
    let body = bytes.len() - 20;
    let mut r = Read {
        b: &bytes[..body],
        i: 0,
    };
    if r.u32()? != MAGIC {
        return None;
    }
    let version = r.u32()?;
    if !matches!(version, 1 | 2) {
        return None;
    }
    let count = r.u32()? as usize;
    if count > MAX_ENTRIES || count > r.b.len().saturating_sub(r.i) / 14 {
        return None;
    }
    let mut rows = Vec::with_capacity(count);
    let mut cert_budget = MAX_CERTS;
    let mut aliases = std::collections::HashSet::with_capacity(count);
    for _ in 0..count {
        let tag = r.u32()?;
        if !matches!(tag, 1 | 2) {
            return None;
        }
        let (alias, units) = r.utf()?;
        // Exact duplicates are always ambiguous. Unicode case collisions
        // are additionally checked by Kotlin using Java's comparison.
        if !aliases.insert(units) {
            return None;
        }
        let created = r.i64()?;
        let (key, n) = if tag == 1 {
            let key = r.bytes(MAX_KEY)?;
            let n = r.u32()? as usize;
            if n > MAX_CHAIN {
                return None;
            }
            (Some(key), n)
        } else {
            (None, 1)
        };
        cert_budget = cert_budget.checked_sub(n)?;
        let mut certs = Vec::with_capacity(n);
        for _ in 0..n {
            certs.push(r.cert(version)?);
        }
        rows.push(Row {
            alias,
            created,
            key,
            certs,
        });
    }
    (r.i == body).then_some((body, rows))
}
fn number(out: &mut Vec<u8>, n: usize) {
    out.extend_from_slice(&(n as u32).to_be_bytes());
}
fn range(out: &mut Vec<u8>, r: Range) {
    number(out, r.0);
    number(out, r.1);
}
pub fn packet(bytes: &[u8]) -> Option<Vec<u8>> {
    let (body, rows) = parse(bytes)?;
    let mut out = Vec::new();
    number(&mut out, body);
    number(&mut out, rows.len());
    for r in rows {
        range(&mut out, r.alias);
        out.extend_from_slice(&r.created.to_be_bytes());
        range(&mut out, r.key.unwrap_or((0, 0)));
        number(&mut out, r.certs.len());
        for c in r.certs {
            range(&mut out, c);
        }
    }
    Some(out)
}
#[cfg(test)]
mod tests {
    use super::*;
    fn num(b: &mut Vec<u8>, v: u32) {
        b.extend_from_slice(&v.to_be_bytes())
    }
    fn utf(b: &mut Vec<u8>, s: &[u8]) {
        b.extend_from_slice(&(s.len() as u16).to_be_bytes());
        b.extend_from_slice(s);
    }
    fn blob(b: &mut Vec<u8>, s: &[u8]) {
        num(b, s.len() as u32);
        b.extend_from_slice(s);
    }
    fn fixture(version: u32) -> Vec<u8> {
        let mut b = Vec::new();
        num(&mut b, MAGIC);
        num(&mut b, version);
        num(&mut b, 2);
        num(&mut b, 1);
        utf(&mut b, b"name");
        b.extend_from_slice(&123i64.to_be_bytes());
        blob(&mut b, b"key");
        num(&mut b, 1);
        if version == 2 {
            utf(&mut b, b"X.509");
        }
        blob(&mut b, b"cert");
        num(&mut b, 2);
        utf(&mut b, b"\xd8\xb3\xd9\x84\xd8\xa7\xd9\x85");
        b.extend_from_slice(&(-1i64).to_be_bytes());
        if version == 2 {
            utf(&mut b, b"X509");
        }
        blob(&mut b, b"trusted");
        b.extend_from_slice(&[0; 20]);
        b
    }
    #[test]
    fn v1_v2_ranges() {
        for version in [1, 2] {
            let b = fixture(version);
            let (end, rows) = parse(&b).unwrap();
            assert_eq!(end, b.len() - 20);
            assert_eq!(rows.len(), 2);
            let (a, z) = rows[0].key.unwrap();
            assert_eq!(&b[a..z], b"key");
            let (a, z) = rows[1].certs[0];
            assert_eq!(&b[a..z], b"trusted");
            assert_eq!(rows[1].created, -1);
        }
    }
    #[test]
    fn rejects_truncated_and_unbounded_records() {
        let b = fixture(2);
        for size in 0..b.len() {
            assert!(parse(&b[..size]).is_none());
        }
        let mut bad = b.clone();
        bad[8..12].copy_from_slice(&u32::MAX.to_be_bytes());
        assert!(parse(&bad).is_none());
        let mut bad = b.clone();
        bad[30..34].copy_from_slice(&u32::MAX.to_be_bytes());
        assert!(parse(&bad).is_none());
        let mut bad = b.clone();
        bad.push(0);
        assert!(parse(&bad).is_none());
    }
}
