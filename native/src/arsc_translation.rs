//! Read-only translation selection over ARSC string values provided by
//! ARSCLib. Exact qualifier matching (including first duplicate wins),
//! explicit default source fallback, no target fallback. Result references
//! original resource/value indices instead of copying translated text.
const MAX_RES: usize = 250_000;
const MAX_VALUES: usize = 1_000_000;
const MAX_UNITS: usize = 8_000_000;
struct Read<'a> {
    b: &'a [u8],
    i: usize,
    units: usize,
}
impl<'a> Read<'a> {
    fn take(&mut self, n: usize) -> Option<&'a [u8]> {
        let end = self.i.checked_add(n)?;
        let v = self.b.get(self.i..end)?;
        self.i = end;
        Some(v)
    }
    fn count(&mut self, max: usize) -> Option<usize> {
        let n = u32::from_be_bytes(self.take(4)?.try_into().ok()?) as usize;
        (n <= max).then_some(n)
    }
    fn text(&mut self) -> Option<&'a [u8]> {
        let n = self.count(MAX_UNITS)?;
        self.units = self.units.checked_add(n)?;
        if self.units > MAX_UNITS {
            return None;
        }
        self.take(n.checked_mul(2)?)
    }
}
fn fold(c: u16) -> u16 {
    if (65..=90).contains(&c) {
        c + 32
    } else {
        c
    }
}
fn units(b: &[u8]) -> impl Iterator<Item = u16> + '_ {
    b.chunks_exact(2).map(|p| u16::from_be_bytes([p[0], p[1]]))
}
struct Query {
    pattern: Vec<u16>,
    prefix: Vec<usize>,
}
impl Query {
    fn new(raw: &[u8]) -> Option<Self> {
        let pattern = units(raw).map(fold).collect::<Vec<_>>();
        if pattern.len() > 4096 || pattern.iter().any(|&v| v > 127) {
            return None;
        }
        let mut prefix = vec![0; pattern.len()];
        for i in 1..pattern.len() {
            let mut j = prefix[i - 1];
            while j > 0 && pattern[i] != pattern[j] {
                j = prefix[j - 1];
            }
            if pattern[i] == pattern[j] {
                j += 1;
            }
            prefix[i] = j;
        }
        Some(Self { pattern, prefix })
    }
    fn candidate(&self, raw: &[u8]) -> bool {
        if self.pattern.is_empty() {
            return true;
        }
        let mut j = 0;
        for v in units(raw) {
            // Java's ignoreCase uses Unicode case mapping. Retain all
            // non-ASCII candidates rather than risking a false negative.
            if v > 127 {
                return true;
            }
            let v = fold(v);
            while j > 0 && v != self.pattern[j] {
                j = self.prefix[j - 1];
            }
            if v == self.pattern[j] {
                j += 1;
            }
            if j == self.pattern.len() {
                return true;
            }
        }
        false
    }
}
fn number(out: &mut Vec<u8>, n: usize) {
    out.extend_from_slice(&(n as u32).to_be_bytes());
}
pub fn plan(bytes: &[u8]) -> Option<Vec<u8>> {
    if bytes.len() > 32 * 1024 * 1024 {
        return None;
    }
    let mut r = Read {
        b: bytes,
        i: 0,
        units: 0,
    };
    if r.take(4)? != b"ATP1" {
        return None;
    }
    let src = r.text()?;
    let dst = r.text()?;
    let query = Query::new(r.text()?)?;
    let missing = match r.take(1)?[0] {
        0 => false,
        1 => true,
        _ => return None,
    };
    let count = r.count(MAX_RES)?;
    let mut budget = MAX_VALUES;
    let mut out = vec![0; 4];
    let mut rows = 0u32;
    for resource in 0..count {
        let name = r.text()?;
        let n = r.count(budget)?;
        budget -= n;
        let mut source = None;
        let mut target = None;
        let mut default = None;
        for i in 0..n {
            let qualifier = r.text()?;
            let text = r.text()?;
            if qualifier == src && source.is_none() {
                source = Some((i, text));
            }
            if qualifier == dst && target.is_none() {
                target = Some((i, text));
            }
            if qualifier.is_empty() && default.is_none() {
                default = Some((i, text));
            }
        }
        let Some((source, source_text)) = source.or(default) else {
            continue;
        };
        if missing && target.is_some() {
            continue;
        }
        if !query.candidate(name)
            && !query.candidate(source_text)
            && !target.is_some_and(|(_, v)| query.candidate(v))
        {
            continue;
        }
        number(&mut out, resource);
        number(&mut out, source);
        number(&mut out, target.map_or(u32::MAX as usize, |(i, _)| i));
        rows += 1;
    }
    if r.i != bytes.len() {
        return None;
    }
    out[..4].copy_from_slice(&rows.to_be_bytes());
    Some(out)
}
#[cfg(test)]
mod tests {
    use super::*;
    fn txt(b: &mut Vec<u8>, s: &str) {
        let s = s.encode_utf16().collect::<Vec<_>>();
        number(b, s.len());
        for v in s {
            b.extend_from_slice(&v.to_be_bytes());
        }
    }
    fn packet(source: &str, target: &str, q: &str, missing: bool) -> Vec<u8> {
        let mut b = b"ATP1".to_vec();
        for s in [source, target, q] {
            txt(&mut b, s)
        }
        b.push(missing as u8);
        number(&mut b, 3);
        for (name, values) in [
            (
                "first",
                vec![
                    ("", "default"),
                    ("-fa", "فارسی"),
                    ("-en", "English"),
                    ("-en", "duplicate"),
                ],
            ),
            ("second", vec![("", "missing target")]),
            ("third", vec![("-es", "only Spanish")]),
        ] {
            txt(&mut b, name);
            number(&mut b, values.len());
            for (q, t) in values {
                txt(&mut b, q);
                txt(&mut b, t);
            }
        }
        b
    }
    fn decode(b: Vec<u8>) -> Vec<u32> {
        b.chunks_exact(4)
            .map(|v| u32::from_be_bytes(v.try_into().unwrap()))
            .collect()
    }
    #[test]
    fn fallback_first_values_and_missing() {
        assert_eq!(
            decode(plan(&packet("-en", "-fa", "", false)).unwrap()),
            vec![2, 0, 2, 1, 1, 0, u32::MAX]
        );
        assert_eq!(
            decode(plan(&packet("-en", "-fa", "", true)).unwrap()),
            vec![1, 1, 0, u32::MAX]
        );
        assert_eq!(
            decode(plan(&packet("-en", "-fa", "missing", false)).unwrap()),
            vec![2, 0, 2, 1, 1, 0, u32::MAX]
        ); // non-ASCII candidate retained
        assert!(plan(&packet("-en", "-fa", "فارسی", false)).is_none());
        let mut bad = packet("", "", "", false);
        bad.push(0);
        assert!(plan(&bad).is_none());
    }
}
