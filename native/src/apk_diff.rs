//! Structural comparison of two decoded APK inventories. Big-endian UTF-16
//! preserves Java String.compareTo ordering and unpaired surrogate units.
//! Resource values are length-delimited tuples, never delimiter-joined text.
use std::collections::BTreeMap;
const MAX_ROWS: usize = 250_000;
const MAX_VALUES: usize = 500_000;
const MAX_PACKET: usize = 24 * 1024 * 1024;
struct Reader<'a> {
    rest: &'a [u8],
    rows: usize,
    values: usize,
}
impl<'a> Reader<'a> {
    fn take(&mut self, n: usize) -> Option<&'a [u8]> {
        let (data, rest) = self.rest.split_at_checked(n)?;
        self.rest = rest;
        Some(data)
    }
    fn word(&mut self) -> Option<u32> {
        Some(u32::from_be_bytes(self.take(4)?.try_into().ok()?))
    }
    fn text(&mut self) -> Option<&'a [u8]> {
        let units = self.word()? as usize;
        self.take(units.checked_mul(2)?)
    }
    fn count(&mut self) -> Option<usize> {
        let n = self.word()? as usize;
        self.rows = self.rows.checked_sub(n)?;
        Some(n)
    }
    fn resources(&mut self) -> Option<BTreeMap<i32, Record<'a>>> {
        let mut rows = BTreeMap::new();
        for index in 0..self.count()? {
            let id = self.word()? as i32;
            let name = self.text()?;
            let ty = self.text()?;
            let n = self.word()? as usize;
            self.values = self.values.checked_sub(n)?;
            if n > self.rest.len() / 12 {
                return None;
            }
            let mut values = Vec::with_capacity(n);
            for _ in 0..n {
                values.push((self.text()?, self.text()?, self.text()?));
            }
            // Configuration order can differ between equivalent APKs.
            // Retain duplicate tuples so changes in multiplicity are visible.
            values.sort_unstable();
            let record = Record {
                index,
                name,
                ty,
                values,
            };
            if rows.insert(id, record).is_some() {
                return None;
            }
        }
        Some(rows)
    }
    fn classes(&mut self) -> Option<BTreeMap<&'a [u8], Record<'a>>> {
        let mut rows = BTreeMap::new();
        for index in 0..self.count()? {
            let name = self.text()?;
            let fingerprint = self.text()?;
            let record = Record {
                index,
                name,
                ty: fingerprint,
                values: Vec::new(),
            };
            if rows.insert(name, record).is_some() {
                return None;
            }
        }
        Some(rows)
    }
}
type Value<'a> = (&'a [u8], &'a [u8], &'a [u8]);
struct Record<'a> {
    index: usize,
    name: &'a [u8],
    ty: &'a [u8],
    values: Vec<Value<'a>>,
}
impl Record<'_> {
    fn equivalent(&self, other: &Self) -> bool {
        self.name == other.name && self.ty == other.ty && self.values == other.values
    }
}
fn emit(out: &mut Vec<u8>, left: Option<usize>, right: Option<usize>) {
    for index in [left, right] {
        out.extend_from_slice(&index.map_or(u32::MAX, |i| i as u32).to_be_bytes());
    }
}
// Consume sorted maps in lockstep. The JVM retains previews and display
// names, so returning two source indices per difference is sufficient.
fn compare<'a, K: Ord>(a: BTreeMap<K, Record<'a>>, b: BTreeMap<K, Record<'a>>) -> Vec<u8> {
    let mut left = a.into_iter().peekable();
    let mut right = b.into_iter().peekable();
    let mut out = Vec::new();
    use std::cmp::Ordering::*;
    loop {
        let ordering = match (left.peek(), right.peek()) {
            (None, None) => break,
            (Some(_), None) => Less,
            (None, Some(_)) => Greater,
            (Some((a, _)), Some((b, _))) => a.cmp(b),
        };
        match ordering {
            Less => emit(&mut out, left.next().map(|(_, r)| r.index), None),
            Greater => emit(&mut out, None, right.next().map(|(_, r)| r.index)),
            Equal => {
                if let (Some((_, l)), Some((_, r))) = (left.next(), right.next()) {
                    if !l.equivalent(&r) {
                        emit(&mut out, Some(l.index), Some(r.index));
                    }
                }
            }
        }
    }
    out
}
pub fn diff(bytes: &[u8], kind: i32) -> Option<Vec<u8>> {
    if bytes.len() > MAX_PACKET {
        return None;
    }
    let mut reader = Reader {
        rest: bytes,
        rows: MAX_ROWS,
        values: MAX_VALUES,
    };
    let out = match kind {
        0 => compare(reader.classes()?, reader.classes()?),
        1 => compare(reader.resources()?, reader.resources()?),
        _ => return None,
    };
    reader.rest.is_empty().then_some(out)
}
#[cfg(test)]
mod tests {
    use super::*;
    fn word(b: &mut Vec<u8>, n: u32) {
        b.extend_from_slice(&n.to_be_bytes());
    }
    fn text(b: &mut Vec<u8>, s: &str) {
        word(b, s.encode_utf16().count() as u32);
        for c in s.encode_utf16() {
            b.extend_from_slice(&c.to_be_bytes());
        }
    }
    fn resource(b: &mut Vec<u8>, name: &str, values: &[(&str, &str)]) {
        word(b, 1);
        word(b, 0x7f010012);
        text(b, name);
        text(b, "string");
        word(b, values.len() as u32);
        for (q, v) in values {
            text(b, q);
            text(b, "STRING");
            text(b, v);
        }
    }
    #[test]
    fn tuple_boundaries_and_resource_names() {
        let mut b = Vec::new();
        resource(&mut b, "label", &[("", "a|-fa=STRING:b")]);
        resource(&mut b, "label", &[("", "a"), ("-fa", "b")]);
        assert_eq!(diff(&b, 1), Some(vec![0; 8]));
        b.clear();
        resource(&mut b, "old", &[]);
        resource(&mut b, "new", &[]);
        assert_eq!(diff(&b, 1), Some(vec![0; 8]));
    }
    #[test]
    fn order_independent_and_bounded() {
        let mut b = Vec::new();
        resource(&mut b, "x", &[("", "a"), ("-fa", "سلام")]);
        resource(&mut b, "x", &[("-fa", "سلام"), ("", "a")]);
        assert_eq!(diff(&b, 1), Some(vec![]));
        for n in 0..b.len() {
            assert!(diff(&b[..n], 1).is_none());
        }
        b.push(0);
        assert!(diff(&b, 1).is_none());
        assert!(diff(&[255; 8], 0).is_none());
    }
    #[test]
    fn class_merge_preserves_source_indices() {
        let mut b = Vec::new();
        for side in [[("z", "1"), ("a", "2")], [("b", "3"), ("a", "4")]] {
            word(&mut b, 2);
            for (name, hash) in side {
                text(&mut b, name);
                text(&mut b, hash);
            }
        }
        let mut expected = Vec::new();
        emit(&mut expected, Some(1), Some(1));
        emit(&mut expected, None, Some(0));
        emit(&mut expected, Some(0), None);
        assert_eq!(diff(&b, 0), Some(expected));
    }
}
