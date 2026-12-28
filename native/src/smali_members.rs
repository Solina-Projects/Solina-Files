//! UTF-16 source ranges for the Smali editor. Preserve JVM column offsets,
//! including surrogate pairs and unpaired units, without disassembly or
//! bytecode mutation. Only source metadata crosses this interface.
const MAX_UNITS: usize = 4_000_000;
const MAX_ROWS: usize = 100_000;
const MAX_LINE: usize = 65_536;
const MAX_OUTPUT: usize = 16 * 1024 * 1024;
type Range = (usize, usize);

fn ascii(u: u16) -> Option<u8> {
    u8::try_from(u).ok()
}
fn eq(s: &[u16], a: &str) -> bool {
    s.iter().copied().eq(a.bytes().map(u16::from))
}
fn starts(s: &[u16], a: &str) -> bool {
    s.get(..a.len()).is_some_and(|x| eq(x, a))
}
fn find(s: &[u16], a: &str, from: usize) -> Option<usize> {
    s.get(from..)?
        .windows(a.len())
        .position(|v| eq(v, a))
        .map(|i| i + from)
}
fn contains(chars: &[u8], c: u16) -> bool {
    ascii(c).is_some_and(|v| chars.contains(&v))
}
fn ws(c: u16) -> bool {
    contains(b" \t\r\n\x0b\x0c", c)
}
fn trimmed(s: &[u16]) -> Range {
    let l = s.iter().position(|&x| !ws(x)).unwrap_or(s.len());
    let r = s.iter().rposition(|&x| !ws(x)).map_or(l, |i| i + 1).max(l);
    (l, r)
}
// Kotlin WhiteSpace for uncommon codepoints is not identical to Rust's
// Unicode database. Leave such source lines to the original parser.
fn unusual_space(s: &[u16]) -> bool {
    s.iter().any(|&u|matches!(u,0x1c..=0x1f|0x85|0xa0|0x1680|0x2000..=0x200a|0x2028|0x2029|0x202f|0x205f|0x3000))
}
fn descriptor_end(s: &[u16], from: usize, limit: usize) -> Option<usize> {
    let mut i = from;
    while i < limit && s[i] == b'[' as u16 {
        i += 1;
    }
    if i >= limit {
        return None;
    }
    if contains(b"ZBSCIJFDV", s[i]) {
        return (!(s[i] == b'V' as u16 && i > from)).then_some(i + 1);
    }
    if s[i] != b'L' as u16 {
        return None;
    }
    let mut j = i + 1;
    while j < limit && s[j] != b';' as u16 {
        if contains(b" \t;(),{}\":<>@=", s[j]) {
            return None;
        }
        j += 1;
    }
    (j < limit && j > i + 1).then_some(j + 1)
}
fn class_type(s: &[u16], r: Range) -> Option<Range> {
    let mut i = r.0;
    while i < r.1 && s[i] == b'[' as u16 {
        i += 1;
    }
    (r.1 - i > 2 && s[i] == b'L' as u16 && s[r.1 - 1] == b';' as u16).then_some((i, r.1))
}
#[derive(Clone, Debug, PartialEq, Eq)]
struct Ref {
    kind: u32,
    span: Range,
    owner: Range,
    name: Range,
    ty: Range,
}
fn push_type(s: &[u16], r: Range, out: &mut Vec<Ref>) {
    if let Some(owner) = class_type(s, r) {
        out.push(Ref {
            kind: 0,
            span: r,
            owner,
            name: (0, 0),
            ty: (0, 0),
        });
    }
}
fn proto(s: &[u16], open: usize, limit: usize) -> Option<(Vec<Ref>, usize)> {
    if *s.get(open)? != b'(' as u16 {
        return None;
    }
    let mut out = Vec::new();
    let mut i = open + 1;
    while i < limit && s[i] != b')' as u16 {
        let end = descriptor_end(s, i, limit)?;
        push_type(s, (i, end), &mut out);
        i = end;
    }
    if i >= limit {
        return None;
    }
    let end = descriptor_end(s, i + 1, limit)?;
    push_type(s, (i + 1, end), &mut out);
    Some((out, end))
}
// Mask literal *starts*, including unfinished literals. The JVM only marks
// closed literals for spans; comments never begin inside an open quote.
fn lexical(s: &[u16]) -> (usize, Vec<bool>) {
    let mut mask = vec![false; s.len()];
    let mut i = 0;
    let mut literal = None;
    while i < s.len() {
        match literal {
            None => match s[i] {
                35 => return (i, mask),
                34 => {
                    literal = Some(i);
                    i += 1;
                }
                _ => i += 1,
            },
            Some(begin) => match s[i] {
                92 => i = (i + 2).min(s.len()),
                34 => {
                    mask[begin..=i].fill(true);
                    literal = None;
                    i += 1;
                }
                _ => i += 1,
            },
        }
    }
    (s.len(), mask)
}
fn refs(s: &[u16]) -> Option<Vec<Ref>> {
    if s.len() > MAX_LINE || unusual_space(s) {
        return None;
    }
    let (limit, mask) = lexical(s);
    let mut covered = vec![false; s.len()];
    let mut out = Vec::new();
    let mut from = 0;
    let mut budget = 1_000_000usize;
    const DELIM: &[u8] = b" \t,{}()=:@";
    while let Some(arrow) = find(s, "->", from) {
        if arrow >= limit {
            break;
        }
        from = arrow + 2;
        if mask[arrow] {
            continue;
        }
        let mut start = arrow;
        while start > 0 && !contains(DELIM, s[start - 1]) {
            budget = budget.checked_sub(1)?;
            start -= 1;
        }
        if start == arrow || descriptor_end(s, start, arrow) != Some(arrow) {
            continue;
        }
        let ns = arrow + 2;
        let mut ne = ns;
        while ne < limit && !contains(b"(: \t", s[ne]) {
            budget = budget.checked_sub(1)?;
            ne += 1;
        }
        if ne == ns || ne >= limit {
            continue;
        }
        let owner = class_type(s, (start, arrow)).unwrap_or((start, arrow));
        budget = budget.checked_sub(limit - ne)?;
        let (mut spans, end, kind, ty) = if s[ne] == b'(' as u16 {
            let Some((spans, end)) = proto(s, ne, limit) else {
                continue;
            };
            (spans, end, 1, (ne, end))
        } else if s[ne] == b':' as u16 {
            let Some(end) = descriptor_end(s, ne + 1, limit) else {
                continue;
            };
            let mut spans = Vec::new();
            push_type(s, (ne + 1, end), &mut spans);
            (spans, end, 2, (ne + 1, end))
        } else {
            continue;
        };
        push_type(s, (start, arrow), &mut out);
        out.append(&mut spans);
        out.push(Ref {
            kind,
            span: (arrow, end),
            owner,
            name: (ns, ne),
            ty,
        });
        covered[start..end].fill(true);
        if out.len() > MAX_ROWS {
            return None;
        }
    }
    let (lead, _) = trimmed(s);
    if starts(&s[lead..], ".method") {
        if let Some(open) = find(s, "(", 0) {
            if open < limit {
                if let Some((mut spans, end)) = proto(s, open, limit) {
                    covered[open..end].fill(true);
                    out.append(&mut spans);
                }
            }
        }
    }
    let mut i = 0;
    while i < limit {
        if contains(b"L[", s[i]) && (i == 0 || contains(DELIM, s[i - 1])) && !covered[i] && !mask[i]
        {
            if let Some(end) = descriptor_end(s, i, limit) {
                push_type(s, (i, end), &mut out);
                i = end;
                continue;
            }
        }
        i += 1;
    }
    (out.len() <= MAX_ROWS).then_some(out)
}

#[derive(Clone, Debug, PartialEq, Eq)]
struct Member {
    kind: u32,
    name: Range,
    ty: Range,
    static_: bool,
}
fn static_flag(s: &[u16]) -> bool {
    let (a, z) = trimmed(s);
    s[a..z].split(|&v| v == 32).any(|x| eq(x, "static"))
}

fn member(s: &[u16]) -> Option<Option<Member>> {
    if unusual_space(s) {
        return None;
    }
    let (lead, _) = trimmed(s);
    let t = &s[lead..];
    if starts(t, ".method ") {
        let Some(open) = find(t, "(", 0) else {
            return Some(None);
        };
        let ns = t[..open]
            .iter()
            .rposition(|&u| u == 32)
            .map_or(0, |i| i + 1);
        let Some(close) = find(t, ")", open) else {
            return None;
        };
        let Some(end) = descriptor_end(t, close + 1, t.len()) else {
            return Some(None);
        };
        if ns < 8 || ns == open {
            return Some(None);
        }
        let kind = if eq(&t[ns..open], "<init>") || eq(&t[ns..open], "<clinit>") {
            1
        } else {
            2
        };
        Some(Some(Member {
            kind,
            name: (lead + ns, lead + open),
            ty: (lead + open, lead + end),
            static_: static_flag(&t[8..ns]),
        }))
    } else if starts(t, ".field ") {
        let body = &t[7..];
        let end = find(body, " = ", 0).unwrap_or(body.len());
        let Some(colon) = body[..end].iter().rposition(|&u| u == 58) else {
            return Some(None);
        };
        let ns = body[..colon]
            .iter()
            .rposition(|&u| u == 32)
            .map_or(0, |i| i + 1);
        let (l, r) = trimmed(&body[colon + 1..end]);
        if ns == colon || l == r {
            return Some(None);
        }
        Some(Some(Member {
            kind: 0,
            name: (lead + 7 + ns, lead + 7 + colon),
            ty: (lead + 7 + colon + 1 + l, lead + 7 + colon + 1 + r),
            static_: static_flag(&body[..ns]),
        }))
    } else {
        Some(None)
    }
}
fn lines(s: &[u16]) -> Option<Vec<Range>> {
    let mut out = Vec::new();
    let mut start = 0;
    let mut i = 0;
    while i < s.len() {
        if s[i] == 10 || s[i] == 13 {
            if i - start > MAX_LINE {
                return None;
            }
            out.push((start, i));
            if s[i] == 13 && s.get(i + 1) == Some(&10) {
                i += 1;
            }
            start = i + 1;
        }
        i += 1;
        if out.len() > MAX_ROWS {
            return None;
        }
    }
    if s.len() - start > MAX_LINE {
        return None;
    }
    out.push((start, s.len()));
    Some(out)
}
fn number(out: &mut Vec<u8>, n: usize) -> Option<()> {
    if out.len() + 4 > MAX_OUTPUT {
        return None;
    }
    out.extend_from_slice(&u32::try_from(n).ok()?.to_be_bytes());
    Some(())
}
fn range(out: &mut Vec<u8>, r: Range) -> Option<()> {
    number(out, r.0)?;
    number(out, r.1)
}
fn units(b: &[u8]) -> Option<Vec<u16>> {
    if b.len() % 2 != 0 || b.len() / 2 > MAX_UNITS {
        return None;
    }
    Some(
        b.chunks_exact(2)
            .map(|p| u16::from_be_bytes([p[0], p[1]]))
            .collect(),
    )
}
pub fn reference_packet(b: &[u8]) -> Option<Vec<u8>> {
    let s = units(b)?;
    let rows = refs(&s)?;
    let mut out = Vec::new();
    number(&mut out, rows.len())?;
    for r in rows {
        number(&mut out, r.kind as usize)?;
        range(&mut out, r.span)?;
        range(&mut out, r.owner)?;
        range(&mut out, r.name)?;
        range(&mut out, r.ty)?;
    }
    Some(out)
}
pub fn outline_packet(b: &[u8]) -> Option<Vec<u8>> {
    let s = units(b)?;
    let mut out = vec![0; 4];
    let mut count = 0u32;
    for (line, (a, z)) in lines(&s)?.into_iter().enumerate() {
        if let Some(m) = member(&s[a..z])? {
            count += 1;
            number(&mut out, line + 1)?;
            number(&mut out, m.kind as usize)?;
            range(&mut out, (a + m.name.0, a + m.name.1))?;
            range(&mut out, (a + m.ty.0, a + m.ty.1))?;
            number(&mut out, m.static_ as usize)?;
            number(&mut out, m.name.0)?;
        }
    }
    out[..4].copy_from_slice(&count.to_be_bytes());
    Some(out)
}

#[cfg(test)]
mod tests {
    use super::*;
    fn u(s: &str) -> Vec<u16> {
        s.encode_utf16().collect()
    }
    fn text(s: &[u16], r: Range) -> String {
        String::from_utf16(&s[r.0..r.1]).unwrap()
    }
    #[test]
    fn reference_ranges_skip_literals_and_comments() {
        let s = u("invoke-static {v0}, Lفارسی/کلاس;->name([Lx;I)Ly; # La;->ignored()V");
        let v = refs(&s).unwrap();
        assert_eq!(v.len(), 4);
        assert_eq!(text(&s, v[0].owner), "Lفارسی/کلاس;");
        assert_eq!(text(&s, v[1].owner), "Lx;");
        assert_eq!(text(&s, v[3].name), "name");
        assert_eq!(text(&s, v[3].ty), "([Lx;I)Ly;");
        assert!(refs(&u("const-string v0, \"Lfoo;->bad()V\""))
            .unwrap()
            .is_empty());
    }
    #[test]
    fn outline_and_unicode_offsets() {
        let s = u("    .method public static <init>([I)V");
        let m = member(&s).unwrap().unwrap();
        assert_eq!(m.kind, 1);
        assert!(m.static_);
        assert_eq!(text(&s, m.name), "<init>");
        let s = u(".field public static نام:Ljava/lang/String; = \"abc\"");
        let m = member(&s).unwrap().unwrap();
        assert_eq!(text(&s, m.name), "نام");
        assert_eq!(text(&s, m.ty), "Ljava/lang/String;");
        assert_eq!(
            lines(&u("x\r\ny\rz\n")).unwrap(),
            vec![(0, 1), (3, 4), (5, 6), (7, 7)]
        );
    }
}

pub(crate) fn declaration(line: &[u16]) -> Option<Option<(bool, usize, usize)>> {
    Some(member(line)?.map(|m| (m.kind == 0, m.name.0, m.name.1)))
}
pub(crate) fn source_lines(text: &[u16]) -> Option<Vec<(usize, usize)>> {
    lines(text)
}
