//! Decoders never receive an output path. The sink decides which entries
//! to materialize, and only commits on End after size and CRC verification.
use std::fs::File;
use std::io::{self, Read, Seek, SeekFrom};
use zip::{CompressionMethod, ZipArchive};

pub enum Event<'a> {
    Header(&'a str, i64, i64, i64, i32),
    Data(&'a [u8]),
    End,
}
type Sink<'s> = dyn for<'a> FnMut(Event<'a>) -> Option<bool> + 's;
fn invalid() -> io::Error {
    io::ErrorKind::InvalidData.into()
}
fn require(b: bool) -> io::Result<()> {
    if b {
        Ok(())
    } else {
        Err(invalid())
    }
}

fn stream(
    input: &mut impl Read,
    size: u64,
    crc: Option<u32>,
    sink: &mut Sink,
    buf: &mut [u8],
) -> io::Result<()> {
    let mut left = size;
    let mut hash = crc32fast::Hasher::new();
    loop {
        let n = input.read(buf)?;
        if n == 0 {
            break;
        }
        left = left.checked_sub(n as u64).ok_or_else(invalid)?;
        if crc.is_some() {
            hash.update(&buf[..n]);
        }
        sink(Event::Data(&buf[..n])).ok_or_else(invalid)?;
    }
    require(left == 0 && crc.is_none_or(|v| v == hash.finalize()))?;
    sink(Event::End).ok_or_else(invalid)?;
    Ok(())
}

// Bound central-directory allocations before constructing ZipArchive.
// Route ZIP64 and unsupported codecs to the compatibility reader before any writes.
fn zip_count(file: &mut File) -> io::Result<usize> {
    let len = file.metadata()?.len().min(65557) as usize;
    let mut tail = vec![0; len];
    file.seek(SeekFrom::End(-(len as i64)))?;
    file.read_exact(&mut tail)?;
    let pos = tail
        .windows(4)
        .rposition(|w| w == b"PK\x05\x06")
        .ok_or_else(invalid)?;
    let e = &tail[pos..];
    require(e.len() >= 22)?;
    let count = u16::from_le_bytes([e[10], e[11]]);
    let bytes = u32::from_le_bytes(e[12..16].try_into().unwrap());
    if count == u16::MAX
        || bytes == u32::MAX
        || (pos >= 20 && &tail[pos - 20..pos - 16] == b"PK\x06\x07")
    {
        return Err(io::ErrorKind::Unsupported.into());
    }
    require(bytes <= 16 * 1024 * 1024 && count <= 50000)?;
    file.rewind()?;
    Ok(count as usize)
}

pub fn walk(
    path: &str,
    tar: bool,
    extract: bool,
    mut sink: impl FnMut(Event<'_>) -> Option<bool>,
) -> io::Result<()> {
    let mut file = File::open(path)?;
    let mut buf = vec![0u8; 65536];
    if tar {
        // Bound GNU long-name and PAX extension buffers before expansion.
        for (i, e) in tar::Archive::new(&mut file)
            .entries_with_seek()?
            .raw(true)
            .enumerate()
        {
            let e = e?;
            let ty = e.header().entry_type();
            require(
                i < 100000
                    && (ty.is_file()
                        || ty.is_dir()
                        || ((ty.is_gnu_longname()
                            || ty.is_pax_local_extensions()
                            || ty.is_pax_global_extensions())
                            && e.size() <= 65536)),
            )?;
        }
        file.rewind()?;
        for e in tar::Archive::new(file).entries_with_seek()? {
            let mut e = e?;
            let ty = e.header().entry_type();
            if ty.is_pax_global_extensions() {
                continue;
            }
            require(ty.is_file() || ty.is_dir())?;
            let name = e.path_bytes();
            let name = std::str::from_utf8(&name).map_err(|_| invalid())?;
            let size = e.size();
            let time = e.header().mtime().unwrap_or(0).saturating_mul(1000);
            let take = sink(Event::Header(
                name,
                size as i64,
                -1,
                time as i64,
                ty.is_dir() as i32,
            ))
            .ok_or_else(invalid)?;
            if take && extract && !ty.is_dir() {
                stream(&mut e, size, None, &mut sink, &mut buf)?;
            }
        }
    } else {
        let count = zip_count(&mut file)?;
        let mut zip = ZipArchive::new(file).map_err(|_| invalid())?;
        require(count == zip.len())?;
        let mut compatibility = false;
        for i in 0..count {
            let e = zip.by_index_raw(i).map_err(|_| invalid())?;
            require(
                !e.is_symlink()
                    && matches!(
                        e.unix_mode().unwrap_or(0) & 0o170000,
                        0 | 0o100000 | 0o040000
                    ),
            )?;
            compatibility |= e.encrypted()
                || !matches!(
                    e.compression(),
                    CompressionMethod::Stored | CompressionMethod::Deflated
                );
        }
        if compatibility && extract {
            return Err(io::ErrorKind::Unsupported.into());
        }
        for i in 0..count {
            let e = zip.by_index_raw(i).map_err(|_| invalid())?;
            let flags = e.is_dir() as i32
                | ((e.encrypted() as i32) << 1)
                | (((e.compression() == CompressionMethod::Stored) as i32) << 2);
            let time = e
                .last_modified()
                .map_or(0, |t| ((t.datepart() as i64) << 16) | t.timepart() as i64);
            let size = e.size();
            let crc = e.crc32();
            let take = sink(Event::Header(
                e.name(),
                size as i64,
                e.compressed_size() as i64,
                time,
                flags,
            ))
            .ok_or_else(invalid)?;
            if take && extract && !e.is_dir() {
                drop(e);
                let mut input = zip.by_index(i).map_err(|_| invalid())?;
                stream(&mut input, size, Some(crc), &mut sink, &mut buf)?;
            }
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn truncated_or_overlong_stream_cannot_commit() {
        for size in [2, 4] {
            let mut committed = false;
            let mut sink = |event: Event<'_>| {
                committed |= matches!(event, Event::End);
                Some(true)
            };
            let mut input = &b"abc"[..];
            assert!(stream(&mut input, size, None, &mut sink, &mut [0; 2]).is_err());
            assert!(!committed);
        }
    }

    #[test]
    fn cancelled_sink_stops_before_end() {
        let mut input = &b"abcdef"[..];
        let mut sink = |event: Event<'_>| match event {
            Event::Data(_) => None,
            _ => panic!("unexpected callback after cancellation"),
        };
        assert!(stream(&mut input, 6, None, &mut sink, &mut [0; 2]).is_err());
        assert_eq!(input, b"cdef");
    }
}
