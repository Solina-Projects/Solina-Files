//! Download representation checks and DLJ1 journal codec. Network/TLS, Android
//! storage grants and durable writes remain platform-owned. A rejected packet
//! returns an explicit empty response, not an invitation to accept it in Java.
use sha2::{Digest, Sha256};

const MAGIC: &[u8] = b"DLJ1";
const MAX_RECORD: usize = 16_384;
const MAX_REQUEST: usize = 128 * 1024;
type Hash = [u8; 32];

struct Reader<'a> {
    data: &'a [u8],
    at: usize,
}
impl<'a> Reader<'a> {
    fn new(data: &'a [u8]) -> Self {
        Self { data, at: 0 }
    }
    fn take(&mut self, n: usize) -> Option<&'a [u8]> {
        let end = self.at.checked_add(n)?;
        let result = self.data.get(self.at..end)?;
        self.at = end;
        Some(result)
    }
    fn u8(&mut self) -> Option<u8> {
        Some(self.take(1)?[0])
    }
    fn long(&mut self) -> Option<i64> {
        Some(i64::from_be_bytes(self.take(8)?.try_into().ok()?))
    }
    fn int(&mut self) -> Option<i32> {
        Some(i32::from_be_bytes(self.take(4)?.try_into().ok()?))
    }
    fn ascii(&mut self) -> Option<&'a str> {
        let len = u16::from_be_bytes(self.take(2)?.try_into().ok()?) as usize;
        let s = self.take(len)?;
        s.iter()
            .all(|b| (1..=127).contains(b))
            .then(|| std::str::from_utf8(s).ok())
            .flatten()
    }
    fn opt_string(&mut self) -> Option<Option<&'a str>> {
        match self.u8()? {
            0 => Some(None),
            1 => {
                let n = usize::try_from(self.int()?).ok()?;
                Some(Some(std::str::from_utf8(self.take(n)?).ok()?))
            }
            _ => None,
        }
    }
    fn hash(&mut self) -> Option<Hash> {
        self.take(32)?.try_into().ok()
    }
    fn end(&self) -> bool {
        self.at == self.data.len()
    }
}

pub fn strong(tag: &str) -> bool {
    let v = tag.as_bytes();
    (2..=4096).contains(&v.len())
        && v.first() == Some(&b'"')
        && v.last() == Some(&b'"')
        && v[1..v.len() - 1]
            .iter()
            .all(|&b| b == 33 || (35..=126).contains(&b))
}
fn from_hex(text: &str) -> Option<Hash> {
    if text.len() != 64 {
        return None;
    }
    let byte = |v| match v {
        b'0'..=b'9' => Some(v - b'0'),
        b'a'..=b'f' => Some(v - b'a' + 10),
        _ => None,
    };
    let mut res = [0; 32];
    for (i, pair) in text.as_bytes().chunks_exact(2).enumerate() {
        res[i] = byte(pair[0])? * 16 + byte(pair[1])?;
    }
    Some(res)
}
fn ascii(out: &mut Vec<u8>, value: &str) -> Option<()> {
    if !value.bytes().all(|b| (1..=127).contains(&b)) {
        return None;
    }
    out.extend_from_slice(&u16::try_from(value.len()).ok()?.to_be_bytes());
    out.extend_from_slice(value.as_bytes());
    Some(())
}
#[derive(Clone, Debug, PartialEq, Eq)]
struct Checkpoint<'a> {
    offset: i64,
    total: i64,
    tag: &'a str,
    resource: Hash,
    hash: Hash,
    complete: bool,
}
impl<'a> Checkpoint<'a> {
    fn parse(data: &'a [u8], disk: bool) -> Option<Self> {
        if data.len() > MAX_RECORD {
            return None;
        }
        let mut r = Reader::new(data);
        if r.take(4)? != MAGIC {
            return None;
        }
        let offset = r.long()?;
        let total = r.long()?;
        let tag = r.ascii()?;
        let resource = if disk {
            from_hex(r.ascii()?)?
        } else {
            r.hash()?
        };
        let hash = if disk {
            from_hex(r.ascii()?)?
        } else {
            r.hash()?
        };
        let complete = match r.u8()? {
            0 => false,
            1 => true,
            _ => return None,
        };
        if !r.end()
            || offset < 0
            || total < -1
            || (total >= 0 && offset > total)
            || (complete && offset != total)
            || (!tag.is_empty() && !strong(tag))
        {
            return None;
        }
        Some(Self {
            offset,
            total,
            tag,
            resource,
            hash,
            complete,
        })
    }
    fn encode(&self, disk: bool) -> Option<Vec<u8>> {
        let mut out = MAGIC.to_vec();
        out.extend_from_slice(&self.offset.to_be_bytes());
        out.extend_from_slice(&self.total.to_be_bytes());
        ascii(&mut out, self.tag)?;
        if disk {
            ascii(&mut out, &crate::hex(&self.resource))?;
            ascii(&mut out, &crate::hex(&self.hash))?;
        } else {
            out.extend_from_slice(&self.resource);
            out.extend_from_slice(&self.hash);
        }
        out.push(u8::from(self.complete));
        Some(out)
    }
}
pub fn transcode(data: &[u8], to_disk: bool) -> Vec<u8> {
    Checkpoint::parse(data, !to_disk)
        .and_then(|c| c.encode(to_disk))
        .unwrap_or_default()
}

fn decimal(s: &str) -> Option<i64> {
    if s.is_empty() || !s.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    s.parse().ok()
}
fn full_size(offset: i64, length: i64, range: &str) -> Option<i64> {
    let (interval, size) = range.strip_prefix("bytes ")?.split_once('/')?;
    let (start, end) = interval.split_once('-')?;
    let (start, end, size) = (decimal(start)?, decimal(end)?, decimal(size)?);
    if offset <= 0
        || start != offset
        || size <= offset
        || end != size - 1
        || (length >= 0 && length != size - offset)
    {
        return None;
    }
    Some(size)
}
struct Accepted<'a> {
    total: i64,
    tag: &'a str,
    resource: Hash,
    complete: bool,
}
fn accept<'a>(
    offset: i64,
    prior_total: i64,
    prior_tag: Option<&str>,
    prior_resource: Option<Hash>,
    code: i32,
    length: i64,
    range: Option<&str>,
    tag: Option<&'a str>,
    url: &str,
    encoding: Option<&str>,
) -> Option<Accepted<'a>> {
    if offset < 0 || prior_total < -1 || (prior_total >= 0 && offset > prior_total) || length < -1 {
        return None;
    }
    if encoding.is_some_and(|s| !s.trim().is_empty() && !s.eq_ignore_ascii_case("identity")) {
        return None;
    }
    let resource: Hash = Sha256::digest(url.as_bytes()).into();
    let tag = tag.filter(|s| strong(s)).unwrap_or("");
    let (total, complete) = if offset > 0 {
        if tag.is_empty() || prior_tag != Some(tag) || prior_resource != Some(resource) {
            return None;
        }
        if code == 416 {
            let size = decimal(range?.strip_prefix("bytes */")?)?;
            if size != offset || (prior_total >= 0 && prior_total != size) {
                return None;
            }
            (size, true)
        } else {
            if code != 206 {
                return None;
            }
            let size = full_size(offset, length, range?)?;
            if prior_total >= 0 && prior_total != size {
                return None;
            }
            (size, false)
        }
    } else {
        if code != 200 || range.is_some() {
            return None;
        }
        (length, false)
    };
    Some(Accepted {
        total,
        tag,
        resource,
        complete,
    })
}
pub fn response(data: &[u8]) -> Vec<u8> {
    fn parse(data: &[u8]) -> Option<Vec<u8>> {
        if data.len() > MAX_REQUEST {
            return None;
        }
        let mut r = Reader::new(data);
        let offset = r.long()?;
        let total = r.long()?;
        let old_tag = r.opt_string()?;
        let old_resource = match r.opt_string()? {
            Some(s) => Some(from_hex(s)?),
            None => None,
        };
        let code = r.int()?;
        let length = r.long()?;
        let range = r.opt_string()?;
        let tag = r.opt_string()?;
        let url = r.opt_string()??;
        let encoding = r.opt_string()?;
        if !r.end() {
            return None;
        }
        let accepted = accept(
            offset,
            total,
            old_tag,
            old_resource,
            code,
            length,
            range,
            tag,
            url,
            encoding,
        )?;
        let mut out = Vec::new();
        out.extend_from_slice(&accepted.total.to_be_bytes());
        ascii(&mut out, accepted.tag)?;
        out.extend_from_slice(&accepted.resource);
        out.push(u8::from(accepted.complete));
        Some(out)
    }
    parse(data).unwrap_or_default()
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn exact_checkpoint_bytes_and_corruption() {
        let c = Checkpoint {
            offset: 2,
            total: 3,
            tag: "\"v1\"",
            resource: [1; 32],
            hash: [2; 32],
            complete: false,
        };
        let disk = c.encode(true).unwrap();
        let wire = c.encode(false).unwrap();
        assert_eq!(
            &disk[..26],
            b"DLJ1\0\0\0\0\0\0\0\x02\0\0\0\0\0\0\0\x03\0\x04\"v1\""
        );
        assert_eq!(transcode(&wire, true), disk);
        assert_eq!(transcode(&disk, false), wire);
        for n in 0..disk.len() {
            assert!(transcode(&disk[..n], false).is_empty());
        }
        let mut invalid = disk.clone();
        *invalid.last_mut().unwrap() = 2;
        assert!(transcode(&invalid, false).is_empty());
        invalid = disk.clone();
        *invalid.last_mut().unwrap() = 1;
        assert!(transcode(&invalid, false).is_empty());
        invalid[0] = 0;
        assert!(transcode(&invalid, false).is_empty());
    }
    #[test]
    fn strong_etags_and_ranges() {
        for bad in ["foo", "W/\"v\"", "\"x y\"", "\"\n\"", "\"x\"y\"", "\"é\""] {
            assert!(!strong(bad));
        }
        assert!(strong("\"\""));
        assert_eq!(full_size(5, 7, "bytes 5-11/12"), Some(12));
        for bad in [
            "bytes 4-11/12",
            "bytes 5-10/12",
            "bytes 5-11/13",
            "bytes 5-11/*",
            "bytes 5-11/9223372036854775808",
            "bytes +5-11/12",
        ] {
            assert_eq!(full_size(5, 7, bad), None);
        }
    }
    #[test]
    fn no_resume_without_exact_identity() {
        let url = "https://example.test/a";
        let hash = Sha256::digest(url.as_bytes()).into();
        let tag = Some("\"abc\"");
        let ok = |code, range, length, url, actual| {
            accept(
                5,
                12,
                tag,
                Some(hash),
                code,
                length,
                range,
                actual,
                url,
                Some("identity"),
            )
        };
        assert_eq!(
            ok(206, Some("bytes 5-11/12"), 7, url, tag).unwrap().total,
            12
        );
        assert!(ok(206, Some("bytes 5-11/12"), 7, "https://example.test/b", tag).is_none());
        assert!(ok(206, Some("bytes 5-11/12"), 7, url, Some("\"xyz\"")).is_none());
        assert!(ok(200, None, 12, url, tag).is_none());
        assert!(
            accept(
                12,
                12,
                tag,
                Some(hash),
                416,
                0,
                Some("bytes */12"),
                tag,
                url,
                None
            )
            .unwrap()
            .complete
        );
        assert!(accept(
            0,
            -1,
            None,
            None,
            206,
            1,
            Some("bytes 0-0/1"),
            tag,
            url,
            None
        )
        .is_none());
        assert!(accept(0, -1, None, None, 200, -1, None, tag, url, Some("gzip")).is_none());
    }
}
