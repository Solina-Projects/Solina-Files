//! Android boot.img structural planning and locally staged reconstruction.
//! No block devices, root, signing, or flashing are handled here.
//! Layout follows AOSP mkbootimg header v0-v4; legacy dt_size at v0 is
//! retained for older vendor images. AVB/footer and vendor_boot are separate.
use sha1::{Digest, Sha1};
use std::fs::{File, OpenOptions};
use std::io::{self, Read, Seek, SeekFrom, Write};
use std::os::unix::fs::OpenOptionsExt;
use std::path::Path;

pub const NAMES: [&str; 6] = [
    "kernel",
    "ramdisk",
    "second",
    "recovery_dtbo",
    "dtb",
    "signature",
];
const HEADER_MAX: usize = 1660;
const MAX_PAGE: u32 = 1 << 20;
#[derive(Clone, Debug)]
pub struct Header {
    version: u32,
    header_size: u32,
    page: u32,
    os: u32,
    kernel_addr: u32,
    ramdisk_addr: u32,
    sizes: [u64; 6],
    recovery_offset: u64,
}
fn u32at(data: &[u8], at: usize) -> Option<u32> {
    Some(u32::from_le_bytes(
        data.get(at..at.checked_add(4)?)?.try_into().ok()?,
    ))
}
fn u64at(data: &[u8], at: usize) -> Option<u64> {
    Some(u64::from_le_bytes(
        data.get(at..at.checked_add(8)?)?.try_into().ok()?,
    ))
}
fn put32(data: &mut [u8], at: usize, n: u64) -> Option<()> {
    data.get_mut(at..at.checked_add(4)?)?
        .copy_from_slice(&u32::try_from(n).ok()?.to_le_bytes());
    Some(())
}
fn put64(data: &mut [u8], at: usize, n: u64) -> Option<()> {
    data.get_mut(at..at.checked_add(8)?)?
        .copy_from_slice(&n.to_le_bytes());
    Some(())
}
fn valid_page(h: &Header) -> bool {
    h.page >= h.header_size && h.page <= MAX_PAGE && h.page % 512 == 0
}
fn size_fields(version: u32) -> Option<[bool; 6]> {
    Some(match version {
        0 => [true, true, true, false, true, false],
        1 => [true, true, true, true, false, false],
        2 => [true, true, true, true, true, false],
        3 => [true, true, false, false, false, false],
        4 => [true, true, false, false, false, true],
        _ => return None,
    })
}
fn align(n: u64, page: u64) -> Option<u64> {
    if page == 0 {
        return None;
    }
    Some(n.checked_add(page - 1)? / page * page)
}
pub fn parse(data: &[u8]) -> Option<Header> {
    if data.get(..8)? != b"ANDROID!" {
        return None;
    }
    let field = u32at(data, 40)?;
    let (version, hs) = match field {
        3 if u32at(data, 20)? == 1580 => (3, 1580),
        4 if u32at(data, 20)? == 1584 => (4, 1584),

        1 if u32at(data, 1644) == Some(1648) => (1, 1648),
        2 if u32at(data, 1644) == Some(1660) => (2, 1660),
        1..=4 => return None,
        _ => (0, 1632),
    };
    if data.len() < hs as usize {
        return None;
    }
    let (page, os, kernel_addr, ramdisk_addr, sizes, recovery_offset) = if version >= 3 {
        (
            4096,
            u32at(data, 16)?,
            0,
            0,
            [
                u32at(data, 8)? as u64,
                u32at(data, 12)? as u64,
                0,
                0,
                0,
                if version == 4 {
                    u32at(data, 1580)? as u64
                } else {
                    0
                },
            ],
            0,
        )
    } else {
        let rec = if version > 0 {
            u32at(data, 1632)? as u64
        } else {
            0
        };
        (
            u32at(data, 36)?,
            u32at(data, 44)?,
            u32at(data, 12)?,
            u32at(data, 20)?,
            [
                u32at(data, 8)? as u64,
                u32at(data, 16)? as u64,
                u32at(data, 24)? as u64,
                rec,
                if version == 2 {
                    u32at(data, 1648)? as u64
                } else if version == 0 {
                    field as u64
                } else {
                    0
                },
                0,
            ],
            if rec > 0 { u64at(data, 1636)? } else { 0 },
        )
    };
    let h = Header {
        version,
        header_size: hs,
        page,
        os,
        kernel_addr,
        ramdisk_addr,
        sizes,
        recovery_offset,
    };
    valid_page(&h).then_some(h)
}
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
struct Part {
    id: usize,
    offset: u64,
    size: u64,
}
impl Header {
    fn layout(&self) -> Option<Vec<Part>> {
        if !valid_page(self) {
            return None;
        }
        let allowed = size_fields(self.version)?;
        let mut at = self.page as u64;
        let mut parts = Vec::new();
        for (i, &size) in self.sizes.iter().enumerate() {
            if size > u32::MAX as u64 || (!allowed[i] && size != 0) {
                return None;
            }
            if size == 0 {
                continue;
            }
            if i == 3 {
                // Stored offsets are explicit. Permit aligned vendor padding,
                // but never permit overlap with the preceding components.
                if self.recovery_offset < at || self.recovery_offset % self.page as u64 != 0 {
                    return None;
                }
                at = self.recovery_offset;
            }
            if at > i64::MAX as u64 || at.checked_add(align(size, self.page as u64)?)? > i64::MAX as u64 {
                return None;
            }
            parts.push(Part {
                id: i,
                offset: at,
                size,
            });
            at = at.checked_add(align(size, self.page as u64)?)?;
        }
        Some(parts)
    }
}
/// Header metadata and checked 64-bit part layout in one response. The
/// Kotlin side retains the original UTF-8 string decoding for name/cmdline.
pub fn info(data: &[u8]) -> Option<Vec<u8>> {
    let h = parse(data)?;
    let parts = h.layout()?;
    let mut out = Vec::new();
    for x in [
        h.version,
        h.header_size,
        h.page,
        h.os,
        h.kernel_addr,
        h.ramdisk_addr,
    ] {
        out.extend_from_slice(&x.to_le_bytes());
    }
    for n in h.sizes {
        out.extend_from_slice(&n.to_le_bytes());
    }
    out.extend_from_slice(&h.recovery_offset.to_le_bytes());
    out.extend_from_slice(&(parts.len() as u32).to_le_bytes());
    for p in parts {
        out.extend_from_slice(&(p.id as u32).to_le_bytes());
        out.extend_from_slice(&p.offset.to_le_bytes());
        out.extend_from_slice(&p.size.to_le_bytes());
    }
    Some(out)
}
fn invalid() -> io::Error {
    io::ErrorKind::InvalidData.into()
}
fn open_regular(path: &Path) -> io::Result<File> {
    let file = OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
        .open(path)?;
    if !file.metadata()?.is_file() {
        return Err(invalid());
    }
    Ok(file)
}
/// Extract only into the caller's new private staging directory. Validate
/// all ranges before creating any file and reject a changed source/header.
/// The caller publishes (and cleans up) the staging directory.
pub fn unpack(source: &Path, stage: &Path, expected: &[u8]) -> io::Result<()> {
    if !std::fs::symlink_metadata(stage)?.file_type().is_dir() {return Err(invalid());}
    let mut file=open_regular(source)?;
    let metadata=file.metadata()?;
    let stamp=crate::copy::stamp(&metadata);
    let len=metadata.len();
    let n=HEADER_MAX.min(usize::try_from(len).unwrap_or(usize::MAX));
    let mut head=vec![0;n];
    file.read_exact(&mut head)?;
    if head!=expected {return Err(invalid());}
    let h=parse(&head).ok_or_else(invalid)?;
    let parts=h.layout().ok_or_else(invalid)?;
    if len<h.page as u64 || parts.iter().any(|p| p.offset>len || p.size>len-p.offset) {
        return Err(invalid());
    }
    let create=|name:&str| OpenOptions::new().write(true).create_new(true)
        .custom_flags(libc::O_NOFOLLOW).open(stage.join(name));
    let mut buf=vec![0;128*1024];
    for p in parts {
        file.seek(SeekFrom::Start(p.offset))?;
        let mut out=create(NAMES[p.id])?;
        let mut left=p.size;
        while left>0 {
            let n=left.min(buf.len() as u64) as usize;
            file.read_exact(&mut buf[..n])?;
            out.write_all(&buf[..n])?;
            left-=n as u64;
        }
        out.sync_all()?;
    }
    if stamp!=crate::copy::stamp(&file.metadata()?) {return Err(invalid());}
    let mut header=create("header.bin")?;
    header.write_all(&head[..h.header_size as usize])?;
    header.sync_all()?;
    Ok(())
}

fn zeros(out: &mut impl Write, mut size: u64) -> io::Result<()> {
    let buf = [0u8; 65536];
    while size > 0 {
        let n = size.min(buf.len() as u64) as usize;
        out.write_all(&buf[..n])?;
        size -= n as u64;
    }
    Ok(())
}
fn patch(original: &[u8], h: &Header, digest: &[u8; 20]) -> Option<Vec<u8>> {
    let mut bytes = original.get(..h.header_size as usize)?.to_vec();
    put32(&mut bytes, 8, h.sizes[0])?;
    if h.version >= 3 {
        put32(&mut bytes, 12, h.sizes[1])?;
        if h.version == 4 {
            put32(&mut bytes, 1580, 0)?;
        } // no stale signature
    } else {
        put32(&mut bytes, 16, h.sizes[1])?;
        put32(&mut bytes, 24, h.sizes[2])?;
        if h.version == 0 {
            // Old vendor v0 dt_size shares the modern header_version slot.
            if (1..=4).contains(&h.sizes[4]) {
                return None;
            }
            put32(&mut bytes, 40, h.sizes[4])?;
        } else {
            put32(&mut bytes, 1632, h.sizes[3])?;
            put64(&mut bytes, 1636, h.recovery_offset)?;
            if h.version == 2 {
                put32(&mut bytes, 1648, h.sizes[4])?;
            }
        }
        bytes[576..608].fill(0);
        bytes[576..596].copy_from_slice(digest);
    }
    Some(bytes)
}
fn digest_slot(version: u32, id: usize, old_dt: bool) -> bool {
    // Official v0 hashes kernel, ramdisk and second, including zero lengths.
    // Older vendor v0 DTB variants generally append DTB bytes and its length.
    version < 3 && (id < 3 || id == 3 && version > 0 || id == 4 && (version == 2 || old_dt))
}
/// Create the caller's private stage file exclusively. Stream each part once,
/// updating the legacy SHA-1 ID; the caller alone publishes the checked file.
/// We never re-use the old v4 boot signature or promise AVB validity.
pub fn repack(dir: &Path, stage: &Path) -> io::Result<()> {
    let header_file = open_regular(&dir.join("header.bin"))?;
    if header_file.metadata()?.len() > HEADER_MAX as u64 {
        return Err(invalid());
    }
    let mut original = Vec::new();
    header_file
        .take((HEADER_MAX + 1) as u64)
        .read_to_end(&mut original)?;
    let mut h = parse(&original).ok_or_else(invalid)?;
    h.layout().ok_or_else(invalid)?;
    if original.len() != h.header_size as usize {
        return Err(invalid());
    }
    let allowed = size_fields(h.version).ok_or_else(invalid)?;
    let old_dt = h.version == 0 && h.sizes[4] > 0;
    let mut files: Vec<Option<(File, u64, std::time::SystemTime)>> = Vec::with_capacity(6);
    for (i, name) in NAMES.iter().enumerate() {
        let path = dir.join(name);
        let old = h.sizes[i];
        if i == 5 {
            h.sizes[i] = 0;
            files.push(None);
            continue; // unsigned v4 output
        }
        match open_regular(&path) {
            Ok(f) => {
                if !allowed[i] {
                    return Err(invalid());
                }
                let m = f.metadata()?;
                if m.len() > u32::MAX as u64 || i == 0 && m.len() == 0 && h.version < 3 {
                    return Err(invalid());
                }
                h.sizes[i] = m.len();
                files.push(Some((f, m.len(), m.modified()?)));
            }
            Err(e) if e.kind() == io::ErrorKind::NotFound => {
                if (i == 0 && h.version < 3) || old != 0 {
                    return Err(invalid());
                }
                h.sizes[i] = 0;
                files.push(None);
            }
            Err(e) => return Err(e),
        }
    }
    if h.sizes[0] == 0 && h.sizes[1] == 0 {
        return Err(invalid());
    }
    h.recovery_offset = if h.sizes[3] == 0 {
        0
    } else {
        let mut at = h.page as u64;
        for &n in &h.sizes[..3] {
            at = at
                .checked_add(align(n, h.page as u64).ok_or_else(invalid)?)
                .ok_or_else(invalid)?;
        }
        at
    };
    h.layout().ok_or_else(invalid)?;
    let mut out = OpenOptions::new()
        .write(true)
        .create_new(true)
        .custom_flags(libc::O_NOFOLLOW)
        .open(stage)?;
    let mut sha = Sha1::new();
    let mut buf = vec![0u8; 128 * 1024];
    // Reserve the header page; after the parts have been read exactly,
    // patch all size/offset fields and the legacy ID in place.
    zeros(&mut out, h.page as u64)?;
    for (i, file) in files.iter_mut().enumerate() {
        let hash = digest_slot(h.version, i, old_dt || h.sizes[4] > 0 && h.version == 0);
        let mut left = h.sizes[i];
        if let Some((f, len, stamp)) = file {
            while left > 0 {
                let n = left.min(buf.len() as u64) as usize;
                f.read_exact(&mut buf[..n])?;
                out.write_all(&buf[..n])?;
                if hash {
                    sha.update(&buf[..n]);
                }
                left -= n as u64;
            }
            let m = f.metadata()?;
            if m.len() != *len || m.modified()? != *stamp {
                return Err(invalid());
            }
        }
        if hash {
            sha.update((h.sizes[i] as u32).to_le_bytes());
        }
        zeros(
            &mut out,
            align(h.sizes[i], h.page as u64).ok_or_else(invalid)? - h.sizes[i],
        )?;
    }
    let digest: [u8; 20] = sha.finalize().into();
    let header = patch(&original, &h, &digest).ok_or_else(invalid)?;
    out.seek(SeekFrom::Start(0))?;
    out.write_all(&header)?;
    out.sync_all()?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    fn header(version: u32) -> Vec<u8> {
        let n = [1632, 1648, 1660, 1580, 1584][version as usize];
        let mut b = vec![0; n];
        b[..8].copy_from_slice(b"ANDROID!");
        put32(&mut b, 40, version as u64).unwrap();
        if version >= 3 {
            put32(&mut b, 20, n as u64).unwrap();
        } else {
            put32(&mut b, 36, 4096).unwrap();
            if version > 0 {
                put32(&mut b, 1644, n as u64).unwrap();
            }
        }
        b
    }
    #[test]
    fn v2_layout_recovery_and_dtb() {
        let mut b = header(2);
        put32(&mut b, 8, 7).unwrap();
        put32(&mut b, 16, 8).unwrap();
        put32(&mut b, 1632, 9).unwrap();
        put64(&mut b, 1636, 12288).unwrap();
        put32(&mut b, 1648, 10).unwrap();
        let h = parse(&b).unwrap();
        assert_eq!(
            h.layout().unwrap(),
            [
                Part {
                    id: 0,
                    offset: 4096,
                    size: 7
                },
                Part {
                    id: 1,
                    offset: 8192,
                    size: 8
                },
                Part {
                    id: 3,
                    offset: 12288,
                    size: 9
                },
                Part {
                    id: 4,
                    offset: 16384,
                    size: 10
                }
            ]
        );
        put64(&mut b, 1636, 4096).unwrap();
        assert!(info(&b).is_none());
    }
    #[test]
    fn all_headers_and_v4_unsigned() {
        for v in 0..=4 {
            let b = header(v);
            let h = parse(&b).unwrap();
            assert_eq!(h.version, v);
            let mut n = h.clone();
            n.sizes[0] = 16;
            let out = patch(&b, &n, &[3; 20]).unwrap();
            assert_eq!(parse(&out).unwrap().sizes[0], 16);
        }
        let mut b = header(4);
        put32(&mut b, 1580, 100).unwrap();
        let h = parse(&b).unwrap();
        assert_eq!(h.sizes[5], 100);
        assert_eq!(
            parse(&patch(&b, &h, &[0; 20]).unwrap()).unwrap().sizes[5],
            0
        );
    }
}
