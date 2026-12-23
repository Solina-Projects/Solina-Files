//! Android OTA v2 manifest reader (update_engine/update_metadata.proto).
//! This only returns metadata, never opens or changes a partition image.
const MAX_PARTITIONS: usize = 4096;
const MAX_OPERATIONS: usize = 200_000;
const MAX_EXTENTS: usize = 1_000_000;
const MAX_PACKET: usize = 32 * 1024 * 1024;
struct Proto<'a> {
    bytes: &'a [u8],
    at: usize,
}
impl<'a> Proto<'a> {
    fn new(bytes: &'a [u8]) -> Self {
        Self { bytes, at: 0 }
    }
    fn end(&self) -> bool {
        self.at == self.bytes.len()
    }
    fn var(&mut self) -> Option<u64> {
        let mut v = 0u64;
        for shift in (0..=63).step_by(7) {
            let b = *self.bytes.get(self.at)?;
            self.at += 1;
            if shift == 63 && b > 1 {
                return None;
            }
            v |= u64::from(b & 127) << shift;
            if b & 128 == 0 {
                return Some(v);
            }
        }
        None
    }
    fn long(&mut self) -> Option<u64> {
        let v = self.var()?;
        (v <= i64::MAX as u64).then_some(v)
    }
    fn tag(&mut self) -> Option<(u32, u8)> {
        let t = u32::try_from(self.var()?).ok()?;
        let f = t >> 3;
        let w = (t & 7) as u8;
        (f != 0 && matches!(w, 0 | 1 | 2 | 5)).then_some((f, w))
    }
    fn take(&mut self, n: usize) -> Option<&'a [u8]> {
        let end = self.at.checked_add(n)?;
        let b = self.bytes.get(self.at..end)?;
        self.at = end;
        Some(b)
    }
    fn bytes(&mut self) -> Option<&'a [u8]> {
        let len = usize::try_from(self.var()?).ok()?;
        self.take(len)
    }
    fn skip(&mut self, w: u8) -> Option<()> {
        match w {
            0 => {
                self.var()?;
            }
            1 => {
                self.take(8)?;
            }
            2 => {
                self.bytes()?;
            }
            5 => {
                self.take(4)?;
            }
            _ => return None,
        }
        Some(())
    }
}
fn u32out(out: &mut Vec<u8>, v: u32) {
    out.extend_from_slice(&v.to_le_bytes());
}
fn u64out(out: &mut Vec<u8>, v: u64) {
    out.extend_from_slice(&v.to_le_bytes());
}
fn count_at(out: &mut [u8], at: usize, n: usize) {
    out[at..at + 4].copy_from_slice(&(n as u32).to_le_bytes());
}
fn extent(data: &[u8]) -> Option<(u64, u64)> {
    let mut p = Proto::new(data);
    let (mut start, mut count) = (0, 0);
    while !p.end() {
        match p.tag()? {
            (1, 0) => start = p.var()?, // sparse holes can be u64::MAX
            (2, 0) => count = p.long()?,
            (_, w) => p.skip(w)?,
        }
    }
    Some((start, count))
}
fn partition_size(data: &[u8]) -> Option<u64> {
    let mut p = Proto::new(data);
    let mut size = 0;
    while !p.end() {
        match p.tag()? {
            (1, 0) => size = p.long()?,
            (_, w) => p.skip(w)?,
        }
    }
    Some(size)
}
struct Budget {
    ops: usize,
    extents: usize,
}
fn operation(data: &[u8], out: &mut Vec<u8>, budget: &mut Budget) -> Option<()> {
    budget.ops += 1;
    if budget.ops > MAX_OPERATIONS {
        return None;
    }
    let mut p = Proto::new(data);
    let (mut kind, mut offset, mut length, mut dst) = (None, 0, 0, 0);
    let mut hash = None;
    let mut extents = Vec::new();
    while !p.end() {
        match p.tag()? {
            (1, 0) => kind = Some(u32::try_from(p.long()?).ok()?),
            (2, 0) => offset = p.long()?,
            (3, 0) => length = p.long()?,
            (6, 2) => {
                budget.extents += 1;
                if budget.extents > MAX_EXTENTS {
                    return None;
                }
                extents.push(extent(p.bytes()?)?);
            }
            (7, 0) => dst = p.long()?,
            (8, 2) => {
                let h = p.bytes()?;
                if !h.is_empty() && h.len() != 32 {
                    return None;
                };
                hash = Some(h);
            }
            (_, w) => p.skip(w)?,
        }
    }
    u32out(out, kind?);
    for v in [offset, length, dst] {
        u64out(out, v);
    }
    let h = hash.unwrap_or_default();
    u32out(out, h.len() as u32);
    out.extend_from_slice(h);
    u32out(out, extents.len() as u32);
    for (start, count) in extents {
        u64out(out, start);
        u64out(out, count);
    }
    (out.len() <= MAX_PACKET).then_some(())
}
fn partition(data: &[u8], out: &mut Vec<u8>, budget: &mut Budget) -> Option<()> {
    let mut p = Proto::new(data);
    let (mut name, mut size) = (None, 0);
    let mut ops = Vec::new();
    while !p.end() {
        match p.tag()? {
            (1, 2) => {
                let n = p.bytes()?;
                if n.len() > 255 || std::str::from_utf8(n).is_err() {
                    return None;
                }
                name = Some(n);
            }
            (7, 2) => size = partition_size(p.bytes()?)?,
            (8, 2) => {
                if ops.len() + budget.ops >= MAX_OPERATIONS {
                    return None;
                }
                ops.push(p.bytes()?);
            }
            (_, w) => p.skip(w)?,
        }
    }
    let name = name?;
    if name.is_empty() {
        return None;
    }
    u32out(out, name.len() as u32);
    out.extend_from_slice(name);
    u64out(out, size);
    u32out(out, ops.len() as u32);
    for op in ops {
        operation(op, out, budget)?;
    }
    Some(())
}
/// Packet: block size, partition count, then sized name, size, op count,
/// each op's type, data offset/length/dst length, hash, and extents.
pub fn manifest(data: &[u8]) -> Option<Vec<u8>> {
    let mut p = Proto::new(data);
    let mut block = 4096;
    let mut n = 0;
    let mut budget = Budget { ops: 0, extents: 0 };
    let mut out = vec![0; 12];
    while !p.end() {
        match p.tag()? {
            (3, 0) => block = p.long()?,
            (13, 2) => {
                n += 1;
                if n > MAX_PARTITIONS {
                    return None;
                }
                partition(p.bytes()?, &mut out, &mut budget)?;
            }
            (_, w) => p.skip(w)?,
        }
    }
    if n == 0 || block == 0 || block > u32::MAX as u64 {
        return None;
    }
    out[..8].copy_from_slice(&block.to_le_bytes());
    count_at(&mut out, 8, n);
    Some(out)
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn v2_manifest_fields_and_malformed_varint() {
        // block 4096, one partition "a", new size 4096, zero op, extent 0/1
        let p = [
            0x18, 0x80, 0x20, 0x6a, 18, 0x0a, 1, b'a', 0x3a, 3, 8, 0x80, 0x20, 0x42, 8, 8, 6, 0x32,
            4, 8, 0, 16, 1,
        ];
        let packet = manifest(&p).unwrap();
        assert_eq!(&packet[..12], &[0, 16, 0, 0, 0, 0, 0, 0, 1, 0, 0, 0]);
        assert!(manifest(&p[..p.len() - 1]).is_none());
        assert!(
            manifest(&[0x18, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 2]).is_none()
        );
    }
}
