//! Decoders never receive an output path. The sink decides which entries
//! to materialize, and only commits on End after size and CRC verification.
use crate::archive_codec::Codec;
use std::fs::File;
use std::io::{self, Read, Seek, SeekFrom};
use std::path::Path;
use zip::{CompressionMethod, ZipArchive};

pub enum Event<'a> {
    Header(&'a str, i64, i64, i64, i32),
    Data(&'a [u8]),
    End,
    Check,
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
pub(crate) fn zip_count(file: &mut File) -> io::Result<usize> {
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

const MAX_FILE: u64 = 4 << 30;
const MAX_TOTAL: u64 = 8 << 30;
const MAX_TAR_BYTES: u64 = MAX_TOTAL + (256 << 20);

fn drain(input: &mut impl Read, buf: &mut [u8], sink: &mut Sink) -> io::Result<()> {
    while input.read(buf)? != 0 {
        sink(Event::Check).ok_or_else(invalid)?;
    }
    Ok(())
}

trait TarRecords: Read {
    fn skip_exact(&mut self, size: u64, buf: &mut [u8], sink: &mut Sink) -> io::Result<()>;
}

struct PlainTar<'a> {
    file: &'a mut File,
    len: u64,
}
impl Read for PlainTar<'_> {
    fn read(&mut self, b: &mut [u8]) -> io::Result<usize> {
        self.file.read(b)
    }
}
impl TarRecords for PlainTar<'_> {
    fn skip_exact(&mut self, size: u64, _: &mut [u8], _: &mut Sink) -> io::Result<()> {
        let end = self
            .file
            .stream_position()?
            .checked_add(size)
            .ok_or_else(invalid)?;
        require(end <= self.len)?;
        self.file.seek(SeekFrom::Start(end))?;
        Ok(())
    }
}
struct StreamTar<R>(R);
impl<R: Read> Read for StreamTar<R> {
    fn read(&mut self, b: &mut [u8]) -> io::Result<usize> {
        self.0.read(b)
    }
}
impl<R: Read> TarRecords for StreamTar<R> {
    fn skip_exact(&mut self, mut size: u64, buf: &mut [u8], sink: &mut Sink) -> io::Result<()> {
        while size > 0 {
            let take = size.min(buf.len() as u64) as usize;
            self.read_exact(&mut buf[..take])?;
            size -= take as u64;
            sink(Event::Check).ok_or_else(invalid)?;
        }
        Ok(())
    }
}

// TAR has header checksums but no per-file payload checksum. Require both
// zero end records, and drain zero padding through the codec's EOF/checksum.
fn preflight_tar(input: &mut impl TarRecords, sink: &mut Sink, buf: &mut [u8]) -> io::Result<()> {
    let mut block = [0; 512];
    let mut physical = 0u64;
    let mut count = 0;
    let mut content = 0u64;
    let mut pax_size = None;
    loop {
        sink(Event::Check).ok_or_else(invalid)?;
        input.read_exact(&mut block)?;
        physical += 512;
        if block.iter().all(|&b| b == 0) {
            require(pax_size.is_none())?;
            input.read_exact(&mut block)?;
            require(block.iter().all(|&b| b == 0))?;
            physical += 512;
            loop {
                let n = input.read(buf)?;
                if n == 0 {
                    return Ok(());
                }
                physical += n as u64;
                require(physical <= MAX_TAR_BYTES && buf[..n].iter().all(|&b| b == 0))?;
                sink(Event::Check).ok_or_else(invalid)?;
            }
        }
        count += 1;
        require(count <= 100000)?;
        let h = tar::Header::from_byte_slice(&block);
        let unsigned: u32 = block[..148]
            .iter()
            .chain(&block[156..])
            .map(|&b| b as u32)
            .sum::<u32>()
            + 256;
        let signed: i64 = block[..148]
            .iter()
            .chain(&block[156..])
            .map(|&b| b as i8 as i64)
            .sum::<i64>()
            + 256;
        let checksum = h.cksum()?;
        require(checksum == unsigned || checksum as i64 == signed)?;
        let ty = h.entry_type();
        let size = h.entry_size()?;
        if ty.is_file() || ty.is_dir() {
            require(pax_size.take().is_none_or(|value| value == size))?;
            require(size <= MAX_TOTAL - content && (!ty.is_dir() || size == 0))?;
            content += size;
        } else {
            require(
                (ty.is_gnu_longname()
                    || ty.is_pax_local_extensions()
                    || ty.is_pax_global_extensions())
                    && size <= 65536,
            )?;
        }
        let padded = size.checked_add(511).ok_or_else(invalid)? & !511;
        physical = physical.checked_add(padded).ok_or_else(invalid)?;
        require(physical <= MAX_TAR_BYTES)?;
        // A PAX size override can change the boundary seen by the second
        // parser. Reject conflicting sizes and sparse directives here.
        if ty.is_pax_local_extensions() || ty.is_pax_global_extensions() {
            input.read_exact(&mut buf[..size as usize])?;
            for extension in tar::PaxExtensions::new(&buf[..size as usize]) {
                let extension = extension?;
                let key = extension.key().map_err(|_| invalid())?;
                require(!key.starts_with("GNU.sparse.") && key != "SCHILY.realsize")?;
                if key == "size" {
                    require(!ty.is_pax_global_extensions() && pax_size.is_none())?;
                    pax_size = Some(
                        extension
                            .value()
                            .map_err(|_| invalid())?
                            .parse::<u64>()
                            .map_err(|_| invalid())?,
                    );
                }
            }
            input.skip_exact(padded - size, buf, sink)?;
        } else {
            input.skip_exact(padded, buf, sink)?;
        }
    }
}

fn tar_entries<R: Read>(
    entries: tar::Entries<'_, R>,
    extract: bool,
    seekable: bool,
    sink: &mut Sink,
    buf: &mut [u8],
) -> io::Result<()> {
    let mut scanned = 0u64;
    let mut count = 0;
    for e in entries {
        count += 1;
        require(count <= 100000)?;
        let mut e = e?;
        let ty = e.header().entry_type();
        if ty.is_pax_global_extensions() {
            continue;
        }
        require(ty.is_file() || ty.is_dir())?;
        let name = e.path_bytes();
        let name = std::str::from_utf8(&name).map_err(|_| invalid())?;
        let size = e.size();
        require(size <= MAX_TOTAL - scanned)?;
        scanned += size;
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
            stream(&mut e, size, None, sink, buf)?;
        } else if !seekable {
            // Skipped entries still need cancellation checks while decoding.
            drain(&mut e, buf, sink)?;
        }
    }
    Ok(())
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
        let codec = Codec::from_name(path).ok_or(io::ErrorKind::Unsupported)?;
        let stamp = crate::copy::stamp(&file.metadata()?);
        // Validate physical records and the full codec trailer before publishing
        // any entry. Compressed streams are reopened on the same descriptor.
        if codec == Codec::Plain {
            let len = file.metadata()?.len();
            preflight_tar(
                &mut PlainTar {
                    file: &mut file,
                    len,
                },
                &mut sink,
                &mut buf,
            )?;
        } else {
            preflight_tar(
                &mut StreamTar(codec.decoder(&mut file)?),
                &mut sink,
                &mut buf,
            )?;
        }
        require(stamp == crate::copy::stamp(&file.metadata()?))?;
        file.rewind()?;
        if codec == Codec::Plain {
            let mut archive = tar::Archive::new(&mut file);
            tar_entries(
                archive.entries_with_seek()?,
                extract,
                true,
                &mut sink,
                &mut buf,
            )?;
        } else {
            let mut archive = tar::Archive::new(codec.decoder(&mut file)?);
            tar_entries(archive.entries()?, extract, false, &mut sink, &mut buf)?;
        }
        require(stamp == crate::copy::stamp(&file.metadata()?))?;
    } else if let Some(codec) = Codec::from_name(path).filter(|c| *c != Codec::Plain) {
        let name = Path::new(path)
            .file_name()
            .and_then(|n| n.to_str())
            .ok_or_else(invalid)?;
        let base = name
            .rsplit_once('.')
            .map(|(n, _)| n)
            .filter(|n| !n.is_empty());
        let fallback = format!("{name}.out");
        if sink(Event::Header(
            base.unwrap_or(&fallback),
            -1,
            file.metadata()?.len() as i64,
            0,
            0,
        ))
        .ok_or_else(invalid)?
            && extract
        {
            let stamp = crate::copy::stamp(&file.metadata()?);
            let mut input = codec.decoder(&mut file)?;
            let mut total = 0u64;
            loop {
                let n = input.read(&mut buf)?;
                if n == 0 {
                    break;
                }
                total += n as u64;
                require(total <= MAX_FILE)?;
                sink(Event::Data(&buf[..n])).ok_or_else(invalid)?;
            }
            drop(input);
            require(stamp == crate::copy::stamp(&file.metadata()?))?;
            sink(Event::End).ok_or_else(invalid)?;
        }
    } else {
        let stamp = crate::copy::stamp(&file.metadata()?);
        let count = zip_count(&mut file)?;
        let mut zip = ZipArchive::new(&mut file).map_err(|_| invalid())?;
        require(count == zip.len())?;
        let mut compatibility = false;
        for i in 0..count {
            sink(Event::Check).ok_or_else(invalid)?;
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
        drop(zip);
        require(stamp == crate::copy::stamp(&file.metadata()?))?;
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
