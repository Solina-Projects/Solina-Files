//! Resolve numbered raw byte splits, RAR volumes and split ZIP disks without
//! confusing their order. ASCII fast path; JVM handles Unicode case folding.
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
enum Kind {
    Raw,
    RarModern,
    RarOld,
    ZipOld,
}
#[derive(Debug)]
struct Part<'a> {
    kind: Kind,
    stem: &'a str,
    extension: &'a str,
    number: Option<u32>,
}
fn digits(s: &str) -> bool {
    !s.is_empty() && s.bytes().all(|b| b.is_ascii_digit())
}
fn suffix<'a>(s: &'a str, end: &str) -> Option<&'a str> {
    let pos = s.len().checked_sub(end.len())?;
    s.get(pos..)?.eq_ignore_ascii_case(end).then(|| &s[..pos])
}
fn part(s: &str) -> Option<Part<'_>> {
    if let Some((base, n)) = s.rsplit_once('.') {
        if n.len() == 3 && digits(n) {
            for ext in [".zip", ".7z", ".rar"] {
                if let Some(stem) = suffix(base, ext) {
                    return Some(Part {
                        kind: Kind::Raw,
                        stem,
                        extension: &base[stem.len()..],
                        number: n.parse().ok(),
                    });
                }
            }
        }
        let bytes = n.as_bytes();
        if bytes.len() == 3 && digits(&n[1..]) {
            let kind = match bytes[0].to_ascii_lowercase() {
                b'r' => Some(Kind::RarOld),
                b'z' => Some(Kind::ZipOld),
                _ => None,
            };
            if let Some(kind) = kind {
                return Some(Part {
                    kind,
                    stem: base,
                    extension: if kind == Kind::RarOld { ".rar" } else { ".zip" },
                    number: n[1..].parse().ok(),
                });
            }
        }
    }
    if let Some(stem) = suffix(s, ".rar") {
        if let Some((base, tail)) = stem.rsplit_once('.') {
            if tail.len() > 4 && tail[..4].eq_ignore_ascii_case("part") && digits(&tail[4..]) {
                return Some(Part {
                    kind: Kind::RarModern,
                    stem: base,
                    extension: ".rar",
                    number: tail[4..].parse().ok(),
                });
            }
        }
    }
    None
}
const LIMIT: usize = 50_000;
fn safe(s: &str) -> bool {
    s.is_ascii() && !s.bytes().any(|b| b < 32 || b == 127 || b == b'/')
}
// Status: 0 missing/ambiguous, 1 single, 2 raw, 3 RAR, 4 disk ZIP.
fn resolve(selected: &str, names: &[&str]) -> Option<(u8, Vec<usize>)> {
    let parsed = part(selected);
    let fallback = if let Some(stem) = suffix(selected, ".rar") {
        Some((Kind::RarOld, stem, ".rar"))
    } else {
        suffix(selected, ".zip").map(|stem| (Kind::ZipOld, stem, ".zip"))
    };
    let (kind, stem, ext) = if let Some(p) = &parsed {
        (p.kind, p.stem, p.extension)
    } else if let Some(v) = fallback {
        v
    } else {
        return Some((1, vec![]));
    };
    let mut matched = Vec::new();
    for (i, s) in names.iter().enumerate() {
        if let Some(p) = part(s) {
            if p.kind == kind
                && p.stem.eq_ignore_ascii_case(stem)
                && (kind != Kind::Raw || p.extension.eq_ignore_ascii_case(ext))
            {
                let Some(n) = p.number else {
                    return Some((0, vec![]));
                };
                matched.push((n, i));
            }
        }
    }
    if matched.is_empty() {
        return Some((if parsed.is_none() { 1 } else { 0 }, vec![]));
    }
    if matched.len() > 9999 {
        return Some((0, vec![]));
    }
    matched.sort_unstable_by_key(|p| p.0);
    let begin = if kind == Kind::RarOld { 0 } else { 1 };
    if matched
        .iter()
        .enumerate()
        .any(|(i, (n, _))| *n != begin + i as u32)
    {
        return Some((0, vec![]));
    }
    let mut indices: Vec<usize> = matched.into_iter().map(|(_, i)| i).collect();
    if matches!(kind, Kind::RarOld | Kind::ZipOld) {
        let base = format!("{stem}{ext}");
        let mut first = names
            .iter()
            .enumerate()
            .filter(|(_, name)| name.eq_ignore_ascii_case(&base))
            .map(|(i, _)| i);
        let Some(index) = first.next() else {
            return Some((0, vec![]));
        };
        if first.next().is_some() {
            return Some((0, vec![]));
        }
        if kind == Kind::ZipOld {
            indices.push(index);
        } else {
            indices.insert(0, index);
        }
    }
    Some((
        match kind {
            Kind::Raw => 2,
            Kind::RarModern | Kind::RarOld => 3,
            Kind::ZipOld => 4,
        },
        indices,
    ))
}
struct Reader<'a>(&'a [u8]);
impl<'a> Reader<'a> {
    fn take(&mut self, n: usize) -> Option<&'a [u8]> {
        let (a, b) = self.0.split_at_checked(n)?;
        self.0 = b;
        Some(a)
    }
    fn count(&mut self) -> Option<usize> {
        Some(u32::from_be_bytes(self.take(4)?.try_into().ok()?) as usize)
    }
    fn string(&mut self) -> Option<&'a str> {
        let n = self.count()?;
        let s = std::str::from_utf8(self.take(n)?).ok()?;
        safe(s).then_some(s)
    }
}
pub(crate) fn plan(data: &[u8]) -> Option<Vec<u8>> {
    if data.len() > 8 * 1024 * 1024 {
        return None;
    }
    let mut r = Reader(data);
    let selected = r.string()?;
    let count = r.count()?;
    if count > LIMIT {
        return None;
    }
    let mut names = Vec::with_capacity(count);
    for _ in 0..count {
        names.push(r.string()?);
    }
    if !r.0.is_empty() {
        return None;
    }
    let (kind, indices) = resolve(selected, &names)?;
    let mut out = vec![kind];
    out.extend_from_slice(&(indices.len() as u32).to_be_bytes());
    for i in indices {
        out.extend_from_slice(&(i as u32).to_be_bytes());
    }
    Some(out)
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn raw_zip_rar_and_disk_order() {
        let names = [
            "x.zip.002",
            "x.ZIP.001",
            "x.z02",
            "x.zip",
            "x.z01",
            "x.r01",
            "x.RAR",
            "x.r00",
            "a.part2.rar",
            "A.part01.rar",
        ];
        assert_eq!(resolve("X.zip.002", &names), Some((2, vec![1, 0])));
        assert_eq!(resolve("x.zip", &names), Some((4, vec![4, 2, 3])));
        assert_eq!(resolve("x.r01", &names), Some((3, vec![6, 7, 5])));
        assert_eq!(resolve("a.part2.rar", &names), Some((3, vec![9, 8])));
        assert_eq!(resolve("plain.7z", &names), Some((1, vec![])));
    }
    #[test]
    fn gap_duplicate_and_overflow() {
        assert_eq!(
            resolve("a.zip.001", &["a.zip.001", "a.zip.003"]),
            Some((0, vec![]))
        );
        assert_eq!(
            resolve("a.part1.rar", &["a.part1.rar", "A.part01.RAR"]),
            Some((0, vec![]))
        );
        assert_eq!(
            resolve("a.part1.rar", &["a.part99999999999999999999999.rar"]),
            Some((0, vec![]))
        );
        assert_eq!(
            resolve("a.z01", &["a.z01", "a.zip", "A.ZIP"]),
            Some((0, vec![]))
        );
        assert_eq!(resolve("plain.zip", &["plain.zip"]), Some((1, vec![])));
    }
}
