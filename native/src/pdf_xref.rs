//! Cross-reference stream decoding, classic xref writing, and a bounded
//! repair scan. File ownership, seek and trailer resolution remain JVM-side.
const MAX_ROWS: usize = 1_000_000;
fn field(data: &[u8], at: &mut usize, width: usize) -> Option<u64> {
    let end = at.checked_add(width)?;
    let mut v = 0;
    for &b in data.get(*at..end)? {
        v = (v << 8) | u64::from(b);
    }
    *at = end;
    Some(v)
}
fn word(data: &[u8], at: &mut usize) -> Option<u32> {
    let end = at.checked_add(4)?;
    let v = u32::from_le_bytes(data.get(*at..end)?.try_into().ok()?);
    *at = end;
    Some(v)
}
fn emit(out: &mut Vec<u8>, v: u32) {
    out.extend_from_slice(&v.to_le_bytes());
}
pub fn stream(packet: &[u8]) -> Option<Vec<u8>> {
    let mut at = 0;
    let w = [
        word(packet, &mut at)? as usize,
        word(packet, &mut at)? as usize,
        word(packet, &mut at)? as usize,
    ];
    if w.iter().any(|&v| v > 8) {
        return None;
    }
    let row = w.iter().sum::<usize>();
    if row == 0 {
        return None;
    }
    let n = word(packet, &mut at)? as usize;
    if n > MAX_ROWS || n > packet.len().saturating_sub(at) / 8 {
        return None;
    }
    let mut ranges = Vec::with_capacity(n);
    let mut total = 0usize;
    for _ in 0..n {
        let start = word(packet, &mut at)?;
        let count = word(packet, &mut at)?;
        if start > i32::MAX as u32 || count > i32::MAX as u32 - start {
            return None;
        }
        total = total.checked_add(count as usize)?;
        if total > MAX_ROWS {
            return None;
        }
        ranges.push((start, count));
    }
    let data = packet.get(at..)?;
    if total.checked_mul(row)? > data.len() {
        return None;
    }
    let mut p = 0;
    let mut out = Vec::with_capacity(total * 24);
    for (start, count) in ranges {
        for i in 0..count {
            let t = if w[0] == 0 {
                1
            } else {
                field(data, &mut p, w[0])?
            };
            let f2 = field(data, &mut p, w[1])?;
            let f3 = field(data, &mut p, w[2])?;
            if start + i == 0 || t > 2 {
                continue;
            }
            if t == 1 && (f2 > i64::MAX as u64 || f3 > i32::MAX as u64)
                || t == 2 && (f2 > i32::MAX as u64 || f3 > i32::MAX as u64)
            {
                return None;
            }
            emit(&mut out, start + i);
            emit(&mut out, t as u32);
            out.extend_from_slice(&f2.to_le_bytes());
            out.extend_from_slice(&f3.to_le_bytes());
        }
    }
    Some(out)
}
pub fn classic(data: &[u8]) -> Option<Vec<u8>> {
    if data.len() % 8 != 0 || data.len() / 8 > MAX_ROWS {
        return None;
    }
    let mut out = Vec::with_capacity(data.len() / 8 * 20);
    for b in data.chunks_exact(8) {
        let offset = i64::from_le_bytes(b.try_into().ok()?);
        if offset == -1 {
            out.extend_from_slice(b"0000000000 65535 f\r\n");
        } else {
            if !(0..=9_999_999_999).contains(&offset) {
                return None;
            }
            let mut digits = [b'0'; 10];
            let mut v = offset as u64;
            for d in digits.iter_mut().rev() {
                *d += (v % 10) as u8;
                v /= 10;
            }
            out.extend_from_slice(&digits);
            out.extend_from_slice(b" 00000 n\r\n");
        }
    }
    Some(out)
}
fn white(b: u8) -> bool {
    matches!(b, 0 | 9 | 10 | 12 | 13 | 32)
}
fn digits(data: &[u8], at: &mut usize, max: usize) -> Option<u64> {
    let start = *at;
    let mut v = 0u64;
    while let Some(&b) = data.get(*at) {
        if !b.is_ascii_digit() {
            break;
        }
        *at += 1;
        if *at - start > max {
            return None;
        }
        v = v.checked_mul(10)?.checked_add(u64::from(b - b'0'))?;
    }
    (*at > start).then_some(v)
}
fn spaces(data: &[u8], at: &mut usize) -> bool {
    let start = *at;
    while data.get(*at).is_some_and(|&b| white(b)) {
        *at += 1;
    }
    *at > start
}
fn header(data: &[u8], start: usize) -> Option<(u64, u64, usize)> {
    let mut at = start;
    let num = digits(data, &mut at, 10)?;
    if !spaces(data, &mut at) {
        return None;
    }
    let gen = digits(data, &mut at, 5)?;
    if !spaces(data, &mut at)
        || data.get(at..at + 3)? != b"obj"
        || data.get(at + 3).is_some_and(u8::is_ascii_alphabetic)
    {
        return None;
    }
    Some((num, gen, at + 3))
}
/// Return matched object offsets and trailer offsets from a scan window.
/// The scan is deliberately the same heuristic as the prior JVM repair path.
pub fn repair(data: &[u8], limit: usize) -> Option<Vec<u8>> {
    if limit > data.len() {
        return None;
    }
    let mut objects = Vec::new();
    let mut at = 0;
    while at < limit {
        if data[at].is_ascii_digit() && (at == 0 || !data[at - 1].is_ascii_digit()) {
            if let Some((num, gen, end)) = header(data, at) {
                if num > 0 && num <= i32::MAX as u64 {
                    if objects.len() / 12 >= MAX_ROWS {
                        return None;
                    }
                    emit(&mut objects, at as u32);
                    emit(&mut objects, num as u32);
                    emit(&mut objects, gen as u32);
                }
                at = end;
                continue;
            }
        }
        at += 1;
    }
    let mut trailers = Vec::new();
    for at in memchr::memmem::find_iter(data, b"trailer") {
        if at >= limit {
            break;
        }
        if trailers.len() / 4 >= MAX_ROWS {
            return None;
        }
        emit(&mut trailers, at as u32);
    }
    let mut out = Vec::with_capacity(8 + objects.len() + trailers.len());
    emit(&mut out, (objects.len() / 12) as u32);
    emit(&mut out, (trailers.len() / 4) as u32);
    out.extend(objects);
    out.extend(trailers);
    Some(out)
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn classic_rows() {
        let mut d = (-1i64).to_le_bytes().to_vec();
        d.extend_from_slice(&123i64.to_le_bytes());
        assert_eq!(
            classic(&d).unwrap(),
            b"0000000000 65535 f\r\n0000000123 00000 n\r\n"
        );
    }
    #[test]
    fn stream_rows() {
        let mut p = Vec::new();
        for n in [1, 2, 1, 1, 0, 3] {
            emit(&mut p, n);
        }
        p.extend_from_slice(&[0, 0, 0, 255, 1, 0, 42, 0, 2, 0, 9, 3]);
        let out = stream(&p).unwrap();
        assert_eq!(out.len(), 48);
        assert_eq!(out[8], 42);
        assert_eq!(out[32], 9);
        assert!(stream(&p[..p.len() - 1]).is_none());
    }
    #[test]
    fn repair_ignores_nonmatching_headers() {
        let d = b"a12 0 obj 3 2 object 4\r\n5 obj trailer";
        let p = repair(d, d.len()).unwrap();
        assert_eq!(p[0], 2);
        assert_eq!(p[4], 1);
        assert_eq!(p[8], 1);
    }
}
