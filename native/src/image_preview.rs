//! Bounded image dimensions and lossless PNG row encoding. Pixel decoding,
//! color profiles, EXIF orientation and tiled viewing remain in Android.
use crc32fast::Hasher;
use flate2::{write::ZlibEncoder, Compression};
use std::io::{self, Write};

pub const MAX_SOURCE_SIDE: i32 = 65_536;
pub const MAX_SOURCE_PIXELS: i64 = 256 * 1024 * 1024;
pub const MAX_PNG_SIDE: i32 = 4098; // a 4096px nine-patch plus its markers
pub const MAX_PNG_PIXELS: i64 = 4_202_500; // 2050 x 2050, incl. marker border
pub const MAX_EXTRA: usize = 64 * 1024;
const MAX_PNG_BYTES: usize = 24 * 1024 * 1024;
const IDAT_CHUNK: usize = 64 * 1024;
const SIGNATURE: &[u8] = b"\x89PNG\r\n\x1a\n";

pub fn sample_size(w: i32, h: i32, side: i32, pixels: i64) -> i32 {
    if w <= 0 || h <= 0 || w > MAX_SOURCE_SIDE || h > MAX_SOURCE_SIDE
        || i64::from(w) * i64::from(h) > MAX_SOURCE_PIXELS || side <= 0 || pixels <= 0
    { return 0; }
    let mut sample = 1i64;
    let (w, h) = (i64::from(w), i64::from(h));
    loop {
        let sw = (w + sample - 1) / sample;
        let sh = (h + sample - 1) / sample;
        if sw <= i64::from(side) && sh <= i64::from(side) && sw * sh <= pixels {
            return sample as i32;
        }
        sample *= 2;
    }
}

pub fn png_pixels(width: i32, height: i32) -> Option<usize> {
    let count = i64::from(width) * i64::from(height);
    (width > 0 && height > 0 && width <= MAX_PNG_SIDE && height <= MAX_PNG_SIDE
        && count <= MAX_PNG_PIXELS).then_some(count as usize)
}

fn invalid() -> io::Error { io::ErrorKind::InvalidData.into() }

fn append_chunk(out: &mut Vec<u8>, kind: &[u8; 4], bytes: &[u8]) -> io::Result<()> {
    let end = out.len().checked_add(12).and_then(|n| n.checked_add(bytes.len())).ok_or_else(invalid)?;
    if end > MAX_PNG_BYTES { return Err(invalid()); }
    out.extend_from_slice(&(bytes.len() as u32).to_be_bytes());
    out.extend_from_slice(kind);
    out.extend_from_slice(bytes);
    let mut crc = Hasher::new();
    crc.update(kind);
    crc.update(bytes);
    out.extend_from_slice(&crc.finalize().to_be_bytes());
    Ok(())
}

// The Java side supplies only bounded ancillary chunks. Revalidate at the
// native boundary; critical chunks and invalid PNG type flags are rejected.
fn append_extras(out: &mut Vec<u8>, mut extras: &[u8]) -> io::Result<()> {
    if extras.len() > MAX_EXTRA { return Err(invalid()); }
    let mut count = 0;
    while !extras.is_empty() {
        count += 1;
        if extras.len() < 8 || count > 16 { return Err(invalid()); }
        let kind: &[u8; 4] = extras[..4].try_into().map_err(|_| invalid())?;
        if !kind.iter().all(u8::is_ascii_alphabetic) || !kind[0].is_ascii_lowercase() || !kind[2].is_ascii_uppercase() {
            return Err(invalid());
        }
        let size = u32::from_be_bytes(extras[4..8].try_into().map_err(|_| invalid())?) as usize;
        let end = 8usize.checked_add(size).ok_or_else(invalid)?;
        let data = extras.get(8..end).ok_or_else(invalid)?;
        append_chunk(out, kind, data)?;
        extras = &extras[end..];
    }
    Ok(())
}

struct IdatWriter<'a> {
    out: &'a mut Vec<u8>,
    pending: Vec<u8>,
}
impl IdatWriter<'_> {
    fn emit(&mut self) -> io::Result<()> {
        if !self.pending.is_empty() {
            append_chunk(self.out, b"IDAT", &self.pending)?;
            self.pending.clear();
        }
        Ok(())
    }
}
impl Write for IdatWriter<'_> {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        for part in buf.chunks(IDAT_CHUNK) {
            let first = part.len().min(IDAT_CHUNK - self.pending.len());
            self.pending.extend_from_slice(&part[..first]);
            if self.pending.len() == IDAT_CHUNK { self.emit()?; }
            self.pending.extend_from_slice(&part[first..]);
        }
        Ok(buf.len())
    }
    fn flush(&mut self) -> io::Result<()> { self.emit() }
}

/// One Java/Rust pixel row and one compressed output block, rather than a
/// full-sized uncompressed RGBA buffer. ARGB words are straight alpha.
pub fn encode_png(
    width: i32, height: i32, extras: &[u8],
    mut read_row: impl FnMut(i32, &mut [i32]) -> io::Result<()>,
) -> io::Result<Vec<u8>> {
    png_pixels(width, height).ok_or_else(invalid)?;
    let mut out = SIGNATURE.to_vec();
    let mut ihdr = [0u8; 13];
    ihdr[..4].copy_from_slice(&width.to_be_bytes());
    ihdr[4..8].copy_from_slice(&height.to_be_bytes());
    ihdr[8] = 8;
    ihdr[9] = 6; // RGBA, non-interlaced
    append_chunk(&mut out, b"IHDR", &ihdr)?;
    append_extras(&mut out, extras)?;
    let mut pixels = vec![0i32; width as usize];
    let mut row = vec![0u8; 1 + width as usize * 4];
    let writer = IdatWriter { out: &mut out, pending: Vec::with_capacity(IDAT_CHUNK) };
    // Default compression avoids the steep CPU cost of level 9 on photos.
    let mut encoder = ZlibEncoder::new(writer, Compression::default());
    for y in 0..height {
        read_row(y, &mut pixels)?;
        for (src, dst) in pixels.iter().zip(row[1..].chunks_exact_mut(4)) {
            let [a, r, g, b] = src.to_be_bytes();
            dst.copy_from_slice(&[r, g, b, a]);
        }
        encoder.write_all(&row)?;
    }
    encoder.finish()?.emit()?;
    append_chunk(&mut out, b"IEND", &[])?;
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Read;

    #[test]
    fn sample_is_bounded_even_for_odd_or_huge_dimensions() {
        assert_eq!(sample_size(4097, 1, 2048, 4_194_304), 4);
        assert_eq!(sample_size(4096, 4096, 4096, 8_388_608), 2);
        assert_eq!(sample_size(1, 1, 1, 1), 1);
        assert_eq!(sample_size(i32::MAX, 1, 512, 262_144), 0);
        assert_eq!(sample_size(65_536, 65_536, 512, 262_144), 0);
        assert_eq!(sample_size(1, 1, 0, 1), 0);
    }

    #[test]
    fn png_crc_metadata_and_exact_rgba() {
        let mut extra = b"npTc".to_vec();
        extra.extend_from_slice(&3u32.to_be_bytes());
        extra.extend_from_slice(&[1, 2, 3]);
        let png = encode_png(2, 2, &extra, |y, row| {
            row.copy_from_slice(if y == 0 { &[0x00112233, 0x7f445566] } else { &[-1, 0x01000000] });
            Ok(())
        }).unwrap();
        assert_eq!(&png[..8], SIGNATURE);
        let mut at = 8;
        let mut idat = Vec::new();
        let mut found = false;
        while at < png.len() {
            let n = u32::from_be_bytes(png[at..at + 4].try_into().unwrap()) as usize;
            let kind = &png[at + 4..at + 8];
            let data = &png[at + 8..at + 8 + n];
            assert_eq!(crc32fast::hash(&png[at+4..at+8+n]), u32::from_be_bytes(png[at+8+n..at+12+n].try_into().unwrap()));
            if kind == b"npTc" { assert_eq!(data, [1,2,3]); found = true; }
            if kind == b"IDAT" { idat.extend_from_slice(data); }
            at += n + 12;
        }
        assert!(found);
        let mut raw = Vec::new();
        flate2::read::ZlibDecoder::new(idat.as_slice()).read_to_end(&mut raw).unwrap();
        assert_eq!(raw, [0,17,34,51,0,68,85,102,127,0,255,255,255,255,0,0,0,1]);
    }

    #[test]
    fn limits_extras_and_row_errors() {
        assert!(encode_png(4098, 4098, &[], |_, _| unreachable!()).is_err());
        assert!(encode_png(1, 1, b"IHDR\0\0\0\0", |_, _| unreachable!()).is_err());
        assert!(encode_png(1, 1, b"npTc\0\0\0\x01", |_, _| unreachable!()).is_err());
        assert!(encode_png(1, 1, &[], |_, _| Err(invalid())).is_err());
    }
}
