//! Read-only resource identifier inventory. Keep resource values, aliases,
//! framework resolution, and edits in the existing Android resource library.
use std::collections::{BTreeMap, HashSet};

const MAX_INPUT: usize = 32 * 1024 * 1024;
const MAX_OUTPUT: usize = 16 * 1024 * 1024;
const MAX_RESOURCES: usize = 250_000;
const MAX_ROWS: usize = 2_000_000;

fn u16at(b: &[u8], p: usize) -> Option<usize> {
    Some(u16::from_le_bytes(b.get(p..p.checked_add(2)?)?.try_into().ok()?) as usize)
}
fn u32at(b: &[u8], p: usize) -> Option<usize> {
    Some(u32::from_le_bytes(b.get(p..p.checked_add(4)?)?.try_into().ok()?) as usize)
}
struct Chunk<'a> {
    kind: usize,
    header: usize,
    data: &'a [u8],
}
fn chunk(b: &[u8], p: usize) -> Option<Chunk<'_>> {
    let kind = u16at(b, p)?;
    let header = u16at(b, p + 2)?;
    let size = u32at(b, p + 4)?;
    if header < 8 || size < header || size % 4 != 0 || header % 4 != 0 {
        return None;
    }
    Some(Chunk {
        kind,
        header,
        data: b.get(p..p.checked_add(size)?)?,
    })
}
fn len8(b: &[u8], p: usize) -> Option<(usize, usize)> {
    let x = *b.get(p)? as usize;
    if x & 128 == 0 {
        Some((x, p + 1))
    } else {
        Some(((x & 127) * 256 + *b.get(p + 1)? as usize, p + 2))
    }
}
fn pool(c: &Chunk<'_>) -> Option<Vec<String>> {
    let b = c.data;
    if c.kind != 1 || c.header != 28 {
        return None;
    }
    let count = u32at(b, 8)?;
    let styles = u32at(b, 12)?;
    let flags = u32at(b, 16)?;
    let start = u32at(b, 20)?;
    let style_start = u32at(b, 24)?;
    if count > MAX_RESOURCES
        || styles != 0
        || style_start != 0
        || flags & !0x101 != 0
        || start < 28 + count * 4
        || start > b.len()
    {
        return None;
    }
    let mut result = Vec::with_capacity(count);
    let mut total = 0usize;
    for i in 0..count {
        let p = start.checked_add(u32at(b, 28 + i * 4)?)?;
        let s = if flags & 0x100 != 0 {
            let (units, q) = len8(b, p)?;
            let (bytes, q) = len8(b, q)?;
            let end = q.checked_add(bytes)?;
            if *b.get(end)? != 0 {
                return None;
            }
            let s = std::str::from_utf8(b.get(q..end)?).ok()?;
            if s.encode_utf16().count() != units {
                return None;
            }
            s.to_owned()
        } else {
            let n = u16at(b, p)?;
            let (units, q) = if n & 0x8000 != 0 {
                (((n & 0x7fff) << 16) | u16at(b, p + 2)?, p + 4)
            } else {
                (n, p + 2)
            };
            if units > 65535 {
                return None;
            }
            let end = q.checked_add(units.checked_mul(2)?)?;
            if u16at(b, end)? != 0 {
                return None;
            }
            let raw = b.get(q..end)?;
            String::from_utf16(
                &raw.chunks_exact(2)
                    .map(|p| u16::from_le_bytes([p[0], p[1]]))
                    .collect::<Vec<_>>(),
            )
            .ok()?
        };
        total = total.checked_add(s.len())?;
        if total > MAX_OUTPUT || s.contains('\0') {
            return None;
        }
        result.push(s);
    }
    Some(result)
}
fn emit_u32(out: &mut Vec<u8>, n: usize) -> Option<()> {
    if out.len().checked_add(4)? > MAX_OUTPUT {
        return None;
    }
    out.extend_from_slice(&u32::try_from(n).ok()?.to_be_bytes());
    Some(())
}
fn emit_str(out: &mut Vec<u8>, s: &str) -> Option<()> {
    emit_u32(out, s.len())?;
    if out.len().checked_add(s.len())? > MAX_OUTPUT {
        return None;
    }
    out.extend_from_slice(s.as_bytes());
    Some(())
}
fn type_rows(
    c: &Chunk<'_>,
    package_id: usize,
    type_offset: usize,
    types: &[String],
    keys: &[String],
    rows: &mut BTreeMap<usize, (usize, usize)>,
    budget: &mut usize,
) -> Option<()> {
    let b = c.data;
    if c.header < 24 {
        return None;
    }
    let id = *b.get(8)? as usize;
    let flags = *b.get(9)?;
    if id == 0 || id + type_offset > 255 || id > types.len() || u16at(b, 10)? != 0 || flags > 2 {
        return None;
    }
    let count = u32at(b, 12)?;
    let start = u32at(b, 16)?;
    let config_size = u32at(b, 20)?;
    if count > 65536
        || config_size < 4
        || config_size % 4 != 0
        || 20 + config_size > c.header
        || start % 4 != 0
        || start > b.len()
    {
        return None;
    }
    let stride = if flags == 2 { 2 } else { 4 };
    if c.header.checked_add(count.checked_mul(stride)?)? > start {
        return None;
    }
    *budget = budget.checked_add(count)?;
    if *budget > MAX_ROWS {
        return None;
    }
    let mut previous = None;
    let mut spans = Vec::with_capacity(count);
    for i in 0..count {
        let at = c.header + i * stride;
        let (index, relative) = match flags {
            1 => {
                let idx = u16at(b, at)?;
                if previous.is_some_and(|p| p >= idx) {
                    return None;
                }
                previous = Some(idx);
                (idx, u16at(b, at + 2)? * 4)
            }
            2 => {
                let n = u16at(b, at)?;
                if n == 0xffff {
                    continue;
                }
                (i, n * 4)
            }
            _ => {
                let n = u32at(b, at)?;
                if n == 0xffff_ffff {
                    continue;
                }
                (i, n)
            }
        };
        if relative % 4 != 0 {
            return None;
        }
        let p = start.checked_add(relative)?;
        let size = u16at(b, p)?;
        let entry_flags = u16at(b, p + 2)?;
        let key = u32at(b, p + 4)?;
        // Compact entries, unknown flags and extended layouts use compatibility.
        if key >= keys.len() || entry_flags & !7 != 0 {
            return None;
        }
        let end = p.checked_add(size)?;
        let record_end = if entry_flags & 1 == 0 {
            if size != 8 || u16at(b, end)? != 8 || *b.get(end + 2)? != 0 {
                return None;
            }
            b.get(end..end.checked_add(8)?)?;
            end + 8
        } else {
            if size != 16 {
                return None;
            }
            let n = u32at(b, p + 12)?;
            let map_end = end.checked_add(n.checked_mul(12)?)?;
            let maps = b.get(end..map_end)?;
            *budget = budget.checked_add(n)?;
            if *budget > MAX_ROWS {
                return None;
            }
            for m in maps.chunks_exact(12) {
                if u16at(m, 4)? != 8 || m[6] != 0 {
                    return None;
                }
            }
            map_end
        };
        spans.push((p, record_end));
        let rid = (package_id << 24) | ((id + type_offset) << 16) | index;
        if let Some(old) = rows.insert(rid, (id - 1, key)) {
            if old != (id - 1, key) {
                return None;
            }
        }
        if rows.len() > MAX_RESOURCES {
            return None;
        }
    }
    spans.sort_unstable();
    if spans.windows(2).any(|w| w[0].1 > w[1].0) {
        return None;
    }
    Some(())
}
fn package(
    c: &Chunk<'_>,
    out: &mut Vec<u8>,
    seen: &mut HashSet<usize>,
    budget: &mut usize,
) -> Option<()> {
    let b = c.data;
    if !matches!(c.header, 284 | 288) {
        return None;
    }
    let id = u32at(b, 8)?;
    if id == 0 || id > 255 || !seen.insert(id) {
        return None;
    }
    let name_raw = b.get(12..268)?;
    let units: Vec<u16> = name_raw
        .chunks_exact(2)
        .map(|p| u16::from_le_bytes([p[0], p[1]]))
        .collect();
    let terminator = units.iter().position(|&x| x == 0)?;
    if terminator == 0 || units[terminator..].iter().any(|&x| x != 0) {
        return None;
    }
    let name = String::from_utf16(&units[..terminator]).ok()?;
    let types_at = u32at(b, 268)?;
    let keys_at = u32at(b, 276)?;
    let offset = if c.header == 288 { u32at(b, 284)? } else { 0 };
    if offset > 254 || types_at == keys_at || types_at < c.header || keys_at < c.header {
        return None;
    }
    let mut types = None;
    let mut keys = None;
    let mut chunks = Vec::new();
    let mut p = c.header;
    while p < b.len() {
        let ch = chunk(b, p)?;
        let n = ch.data.len();
        match ch.kind {
            1 if p == types_at => types = Some(pool(&ch)?),
            1 if p == keys_at => keys = Some(pool(&ch)?),
            0x201 => chunks.push(ch),
            0x202 if ch.header == 16 => {
                let count = u32at(ch.data, 12)?;
                if count > 65536 || 16 + count * 4 != n {
                    return None;
                }
            }
            // Dynamic reference libraries, staged aliases and overlay metadata
            // can affect resource identity: leave those packages to the JVM.
            _ => return None,
        }
        if chunks.len() > 32768 {
            return None;
        }
        p += n;
    }
    let types = types?;
    let keys = keys?;
    let mut rows = BTreeMap::new();
    for ch in &chunks {
        type_rows(ch, id, offset, &types, &keys, &mut rows, budget)?;
    }
    emit_u32(out, id)?;
    emit_str(out, &name)?;
    emit_u32(out, rows.len())?;
    for (rid, (t, k)) in rows {
        emit_u32(out, rid)?;
        emit_str(out, &types[t])?;
        emit_str(out, &keys[k])?;
    }
    Some(())
}
pub(crate) fn inventory(b: &[u8]) -> Option<Vec<u8>> {
    if b.len() > MAX_INPUT {
        return None;
    }
    let table = chunk(b, 0)?;
    if table.kind != 2 || table.header != 12 || table.data.len() != b.len() {
        return None;
    }
    let count = u32at(b, 8)?;
    if count > 255 {
        return None;
    }
    let mut out = Vec::new();
    emit_u32(&mut out, count)?;
    let mut p = 12;
    let mut global = false;
    let mut seen = HashSet::new();
    let mut budget = 0;
    while p < b.len() {
        let c = chunk(b, p)?;
        match c.kind {
            1 if !global && seen.is_empty() && c.header == 28 => {
                crate::tooling::axml_pool(b, p, c.data.len())?;
                global = true;
            }
            0x200 if global => package(&c, &mut out, &mut seen, &mut budget)?,
            _ => return None,
        }
        p += c.data.len();
    }
    if !global || seen.len() != count {
        return None;
    }
    Some(out)
}

#[cfg(test)]
mod tests {
    use super::*;
    fn put16(b: &mut [u8], p: usize, n: u16) {
        b[p..p + 2].copy_from_slice(&n.to_le_bytes());
    }
    fn put32(b: &mut [u8], p: usize, n: u32) {
        b[p..p + 4].copy_from_slice(&n.to_le_bytes());
    }
    #[test]
    fn rejects_overlapping_and_compact_entries() {
        let mut b = vec![0u8; 48];
        put16(&mut b, 0, 0x201);
        put16(&mut b, 2, 24);
        put32(&mut b, 4, 48);
        b[8] = 1;
        put32(&mut b, 12, 2);
        put32(&mut b, 16, 32);
        put32(&mut b, 20, 4);
        put16(&mut b, 32, 8);
        put16(&mut b, 40, 8);
        let mut rows = BTreeMap::new();
        let mut budget = 0;
        assert!(type_rows(
            &chunk(&b, 0).unwrap(),
            127,
            0,
            &["string".into()],
            &["key".into()],
            &mut rows,
            &mut budget
        )
        .is_none());
        put32(&mut b, 12, 1);
        put16(&mut b, 34, 8);
        assert!(type_rows(
            &chunk(&b, 0).unwrap(),
            127,
            0,
            &["string".into()],
            &["key".into()],
            &mut BTreeMap::new(),
            &mut 0
        )
        .is_none());
    }
    #[test]
    fn empty_table_and_malformed_global_pool() {
        let mut b = vec![0u8; 40];
        put16(&mut b, 0, 2);
        put16(&mut b, 2, 12);
        put32(&mut b, 4, 40);
        put16(&mut b, 12, 1);
        put16(&mut b, 14, 28);
        put32(&mut b, 16, 28);
        put32(&mut b, 32, 28);
        assert_eq!(inventory(&b), Some(vec![0, 0, 0, 0]));
        put32(&mut b, 20, 999);
        assert!(inventory(&b).is_none());
    }
}
