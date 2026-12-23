//! Bounded binary XML event scanner. The JVM preserves Unicode decoding and
//! renders typed values; all event offsets and attribute strides are explicit.
use crate::tooling::axml_pool;

const MAX_ROWS: usize = 200_000;
const NONE: u32 = u32::MAX;
fn u16at(b: &[u8], at: usize) -> Option<usize> {
    Some(u16::from_le_bytes(b.get(at..at.checked_add(2)?)?.try_into().ok()?) as usize)
}
fn u32at(b: &[u8], at: usize) -> Option<u32> {
    Some(u32::from_le_bytes(
        b.get(at..at.checked_add(4)?)?.try_into().ok()?,
    ))
}
fn push(out: &mut Vec<u8>, values: &[u32]) {
    for v in values {
        out.extend_from_slice(&v.to_le_bytes());
    }
}
fn index(n: u32, count: u32, optional: bool) -> Option<()> {
    (n < count || optional && n == NONE).then_some(())
}
fn value(b: &[u8], at: usize, end: usize, count: u32) -> Option<()> {
    let n = u16at(b, at)?;
    if n < 8 || at.checked_add(n)? > end || *b.get(at + 2)? != 0 {
        return None;
    }
    if *b.get(at + 3)? == 3 {
        index(u32at(b, at + 4)?, count, false)?;
    }
    Some(())
}
pub fn scan(data: &[u8]) -> Option<Vec<u8>> {
    if u16at(data, 0)? != 3 {
        return None;
    }
    let head = u16at(data, 2)?;
    let len = u32at(data, 4)? as usize;
    if head < 8 || head > len || len > data.len() {
        return None;
    }
    let mut at = head;
    let mut pool = None;
    let mut count = 0;
    let mut out = vec![0; 12];
    let mut rows = 0;
    let mut row_budget = 0usize;
    let mut elements = Vec::new();
    let mut namespaces = Vec::new();
    let mut root = false;
    while at < len {
        let c = data.get(at..len)?;
        let kind = u16at(c, 0)?;
        let hs = u16at(c, 2)?;
        let size = u32at(c, 4)? as usize;
        if hs < 8 || hs > size || size > c.len() {
            return None;
        }
        let c = &c[..size];
        if kind == 1 {
            if pool.is_some() || rows != 0 {
                return None;
            }
            axml_pool(data, at, size)?;
            count = u32at(c, 8)?;
            pool = Some((at, size));
        } else if (0x100..=0x104).contains(&kind) {
            pool?;
            if hs < 16 {
                return None;
            }
            let mut attrs = (0, 0, 0);
            let min = if kind == 0x102 {
                20
            } else if kind == 0x104 {
                12
            } else {
                8
            };
            if hs + min > size {
                return None;
            }
            let a = u32at(c, hs)?;
            let b = u32at(c, hs + 4)?;
            match kind {
                0x100 | 0x101 => {
                    index(a, count, true)?;
                    index(b, count, false)?;
                    if kind == 0x100 {
                        if namespaces.len() >= 512 {
                            return None;
                        }
                        namespaces.push((a, b, elements.len()));
                    } else if namespaces.pop()? != (a, b, elements.len()) {
                        return None;
                    }
                }
                0x102 => {
                    index(a, count, true)?;
                    index(b, count, false)?;
                    if elements.is_empty() {
                        if root {
                            return None;
                        }
                        root = true;
                    }
                    if elements.len() >= 128 {
                        return None;
                    }
                    elements.push((a, b));
                    let start = u16at(c, hs + 8)?;
                    let stride = u16at(c, hs + 10)?;
                    let n = u16at(c, hs + 12)?;
                    if start < 20 || stride < 20 {
                        return None;
                    }
                    let start = hs + start;
                    if start.checked_add(stride.checked_mul(n)?)? > size {
                        return None;
                    }
                    row_budget = row_budget.checked_add(n)?;
                    for i in 0..n {
                        let p = start + i * stride;
                        index(u32at(c, p)?, count, true)?;
                        index(u32at(c, p + 4)?, count, false)?;
                        index(u32at(c, p + 8)?, count, true)?;
                        value(c, p + 12, p + stride, count)?;
                    }
                    attrs = (start, n, stride);
                }
                0x103 => {
                    index(a, count, true)?;
                    index(b, count, false)?;
                    if elements.pop()? != (a, b) {
                        return None;
                    }
                }
                0x104 => {
                    if elements.is_empty() {
                        return None;
                    }
                    index(a, count, true)?;
                    value(c, hs + 4, size, count)?;
                }
                _ => return None,
            }
            rows += 1;
            row_budget += 1;
            if row_budget > MAX_ROWS {
                return None;
            }
            push(
                &mut out,
                &[
                    kind as u32,
                    (at + hs) as u32,
                    (at + size) as u32,
                    if attrs.0 == 0 {
                        0
                    } else {
                        (at + attrs.0) as u32
                    },
                    attrs.1 as u32,
                    attrs.2 as u32,
                ],
            );
        } else if kind == 0x180 && (pool.is_none() || (size - hs) % 4 != 0) {
            return None;
        }
        at += size;
    }
    let (start, size) = pool?;
    if !root || !elements.is_empty() || !namespaces.is_empty() {
        return None;
    }
    let mut header = Vec::new();
    push(&mut header, &[start as u32, size as u32, rows]);
    out[..12].copy_from_slice(&header);
    Some(out)
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn rejects_truncated_and_unbalanced() {
        let mut b = vec![3, 0, 8, 0, 8, 0, 0, 0];
        assert!(scan(&b).is_none());
        b[4] = 9;
        assert!(scan(&b).is_none());
        for len in 0..8 {
            assert!(scan(&b[..len]).is_none());
        }
    }
}
