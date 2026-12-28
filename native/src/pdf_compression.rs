//! Lossless PDF stream filters. No output is published until the end marker
//! and all code references have been checked.
const LIMIT: usize = 64 * 1024 * 1024;

pub fn run_length(mut input: &[u8]) -> Option<Vec<u8>> {
    let mut out = Vec::new();
    while let Some((&control, rest)) = input.split_first() {
        match control {
            128 => return Some(out),
            0..=127 => {
                let n = control as usize + 1;
                if n > LIMIT - out.len() {
                    return None;
                }
                out.extend_from_slice(rest.get(..n)?);
                input = &rest[n..];
            }
            _ => {
                let n = 257 - control as usize;
                if n > LIMIT - out.len() {
                    return None;
                }
                out.resize(out.len() + n, *rest.first()?);
                input = &rest[1..];
            }
        }
    }
    None
}

struct Codes<'a> {
    bytes: &'a [u8],
    pending: u32,
    bits: u32,
}

impl Codes<'_> {
    // PDF packs variable-width LZW codes most significant bit first.
    fn read(&mut self, width: u32) -> Option<usize> {
        while self.bits < width {
            let (&next, rest) = self.bytes.split_first()?;
            self.bytes = rest;
            self.pending = (self.pending << 8) | next as u32;
            self.bits += 8;
        }
        self.bits -= width;
        let code = self.pending >> self.bits;
        self.pending &= (1 << self.bits) - 1;
        Some(code as usize)
    }
}

const CLEAR: usize = 256;
const END: usize = 257;
const FIRST: usize = 258;
const CAP: usize = 4096;

// Store dictionary entries as ranges into already decoded output. Each
// new entry is the previous phrase followed by the next phrase's first byte.
pub fn lzw(data: &[u8], early: i32) -> Option<Vec<u8>> {
    if !matches!(early, 0 | 1) {
        return None;
    }
    let mut input = Codes {
        bytes: data,
        pending: 0,
        bits: 0,
    };
    let mut dict = vec![0..0; CAP];
    let mut next = FIRST;
    let mut width = 9;
    let mut previous = None;
    let mut out = Vec::new();
    loop {
        let code = input.read(width)?;
        let start = out.len();
        match code {
            CLEAR => {
                next = FIRST;
                width = 9;
                previous = None;
                continue;
            }
            END => return Some(out),
            0..=255 => {
                if start == LIMIT {
                    return None;
                }
                out.push(code as u8);
            }
            _ if code < next => {
                let range = dict[code].clone();
                if range.len() > LIMIT - start {
                    return None;
                }
                out.extend_from_within(range);
            }
            _ if code == next => {
                // KwKwK: the encoder refers to the entry being defined.
                let from = previous?;
                if start - from >= LIMIT - start {
                    return None;
                }
                out.extend_from_within(from..start);
                out.push(out[from]);
            }
            _ => return None,
        }
        if let Some(from) = previous {
            if next < CAP {
                dict[next] = from..start + 1;
                next += 1;
                if width < 12 && next + early as usize == 1 << width {
                    width += 1
                }
            }
        }
        previous = Some(start);
    }
}

/// TIFF predictor 2 operates on samples, not bytes. Packed rows restart
/// at byte boundaries and padding bits must not participate in prediction.
pub fn tiff(data: &[u8], columns: i32, format: i32) -> Option<Vec<u8>> {
    let bits = (format & 255) as usize;
    let channels = usize::try_from(format >> 8).ok()?;
    if !matches!(bits, 1 | 2 | 4 | 16) || !(1..=32).contains(&channels) || columns <= 0 {
        return None;
    }
    let samples = (columns as usize).checked_mul(channels)?;
    let stride = samples.checked_mul(bits)?.div_ceil(8);
    if stride > 32 * 1024 * 1024 || data.len() % stride != 0 {
        return None;
    }
    let mut out = data.to_vec();
    for row in out.chunks_exact_mut(stride) {
        if bits == 16 {
            for i in channels..samples {
                let at = 2 * i;
                let prev = at - 2 * channels;
                let base = u16::from_be_bytes([row[prev], row[prev + 1]]);
                let delta = u16::from_be_bytes([row[at], row[at + 1]]);
                row[at..at + 2].copy_from_slice(&base.wrapping_add(delta).to_be_bytes());
            }
        } else {
            let mask = (1u8 << bits) - 1;
            for i in channels..samples {
                let bit = i * bits;
                let prev = bit - channels * bits;
                let shift = 8 - bits - bit % 8;
                let base = (row[prev / 8] >> (8 - bits - prev % 8)) & mask;
                let delta = (row[bit / 8] >> shift) & mask;
                let value = (base + delta) & mask;
                row[bit / 8] = (row[bit / 8] & !(mask << shift)) | (value << shift);
            }
        }
    }
    Some(out)
}

#[cfg(test)]
mod tests {
    use super::*;
    fn pack(codes: &[(u16, usize)]) -> Vec<u8> {
        let mut bytes = Vec::new();
        let mut at = 0;
        for &(code, width) in codes {
            for bit in (0..width).rev() {
                if at % 8 == 0 {
                    bytes.push(0)
                }
                bytes[at / 8] |= (((code >> bit) & 1) as u8) << (7 - at % 8);
                at += 1;
            }
        }
        bytes
    }
    #[test]
    fn lzw_phrases_and_reset() {
        let codes = [256, 65, 66, 258, 260, 256, 90, 258, 257].map(|v| (v, 9));
        assert_eq!(lzw(&pack(&codes), 1).unwrap(), b"ABABABAZZZ");
        for i in 0..codes.len() {
            assert!(lzw(&pack(&codes[..i]), 1).is_none())
        }
        assert!(lzw(&pack(&[(256, 9), (258, 9), (257, 9)]), 1).is_none());
        assert!(lzw(&pack(&[(65, 9), (259, 9)]), 0).is_none());
    }
    #[test]
    fn lzw_all_widths_and_clear() {
        for early in 0..=1 {
            let mut codes = vec![(256, 9)];
            for i in 0..4200 {
                let width = if i < 255 - early {
                    9
                } else if i < 767 - early {
                    10
                } else if i < 1791 - early {
                    11
                } else {
                    12
                };
                codes.push(((i % 251) as u16, width));
            }
            codes.extend([(256, 12), (90, 9), (257, 9)]);
            let mut plain: Vec<_> = (0..4200).map(|i| (i % 251) as u8).collect();
            plain.push(90);
            assert_eq!(lzw(&pack(&codes), early).unwrap(), plain);
        }
    }
    #[test]
    fn runs_and_truncation() {
        assert_eq!(
            run_length(&[1, 65, 66, 254, 90, 128, 255]).unwrap(),
            b"ABZZZ"
        );
        assert_eq!(run_length(&[129, 1, 128]).unwrap().len(), 128);
        for bad in [&[0u8][..], &[1, 3], &[129], &[0, 65]] {
            assert!(run_length(bad).is_none())
        }
    }
    #[test]
    fn sample_precision_and_padding() {
        assert_eq!(
            tiff(&[0b11100011, 0b10000001], 3, 257).unwrap(),
            [0b10100011, 0b11100001]
        );
        assert_eq!(tiff(&[0x55], 4, 258).unwrap(), [0x6c]);
        assert_eq!(
            tiff(&[0x12, 0x34, 0x56], 3, 516).unwrap(),
            [0x12, 0x46, 0x9c]
        );
        assert_eq!(tiff(&[0xff, 0xff, 0, 2], 2, 272).unwrap(), [255, 255, 0, 1]);
        assert!(tiff(&[1], 1, 272).is_none());
        assert!(tiff(&[], i32::MAX, 8208).is_none());
    }
}

/// A filter plan uses six signed little-endian fields per stage. Process
/// intermediate buffers locally instead of copying each through Java.
struct Stage {
    codec: i32,
    early: i32,
    prediction: i32,
    channels: i32,
    bits: i32,
    columns: i32,
}
impl Stage {
    fn parse(record: &[u8]) -> Option<Self> {
        let mut words = record
            .chunks_exact(4)
            .map(|p| i32::from_le_bytes(p.try_into().unwrap()));
        Some(Self {
            codec: words.next()?,
            early: words.next()?,
            prediction: words.next()?,
            channels: words.next()?,
            bits: words.next()?,
            columns: words.next()?,
        })
    }

    fn decode(&self, input: &[u8]) -> Option<Vec<u8>> {
        use crate::tooling::{pdf_ascii85, pdf_hex, pdf_inflate};
        match self.codec {
            7 => pdf_hex(input),
            8 => pdf_ascii85(input),
            69 => run_length(input),
            70 => lzw(input, self.early),
            // Leave raw deflate or truncated zlib to the recovery path.
            15 => pdf_inflate(input, true).filter(|v| !v.is_empty()),
            _ => None,
        }
    }

    fn predict(&self, decoded: Vec<u8>) -> Option<Vec<u8>> {
        if self.prediction <= 1 {
            return Some(decoded);
        }
        if !matches!(self.codec, 15 | 70)
            || !(1..=32).contains(&self.channels)
            || !matches!(self.bits, 1 | 2 | 4 | 8 | 16)
            || self.columns <= 0
        {
            return None;
        }
        let pixel = (self.channels * self.bits) as usize;
        let row = (self.columns as usize).checked_mul(pixel)?.div_ceil(8);
        if row > 32 * 1024 * 1024 {
            return None;
        }
        let bytes = pixel.div_ceil(8);
        match self.prediction {
            2 if self.bits != 8 => tiff(&decoded, self.columns, (self.channels << 8) | self.bits),
            2 => crate::tooling::predict_owned(decoded, row, bytes, false),
            10..=15 => crate::tooling::predict_owned(decoded, row, bytes, true),
            _ => None,
        }
    }
}

pub fn pipeline(packet: &[u8], count: i32) -> Option<Vec<u8>> {
    if !(1..=8).contains(&count) {
        return None;
    }
    let header = 24 * count as usize;
    let mut current = std::borrow::Cow::Borrowed(packet.get(header..)?);
    let mut budget = 128 * 1024 * 1024usize;
    for record in packet[..header].chunks_exact(24) {
        let stage = Stage::parse(record)?;
        let decoded = stage.decode(&current)?;
        budget = budget.checked_sub(decoded.len())?;
        drop(current);
        current = std::borrow::Cow::Owned(stage.predict(decoded)?);
    }
    Some(current.into_owned())
}

#[cfg(test)]
mod pipeline_tests {
    use super::*;
    fn plan(stages: &[[i32; 6]], data: &[u8]) -> Option<Vec<u8>> {
        let mut packet: Vec<_> = stages
            .iter()
            .flatten()
            .flat_map(|x| x.to_le_bytes())
            .collect();
        packet.extend(data);
        pipeline(&packet, stages.len() as i32)
    }
    #[test]
    fn chain_and_empty_stream() {
        let hex = [7, 1, 1, 1, 8, 1];
        let rl = [69, 1, 1, 1, 8, 1];
        assert_eq!(plan(&[hex, rl], b"FE 41 80>").unwrap(), b"AAA");
        assert_eq!(plan(&[hex, rl], b"80>").unwrap(), b"");
        assert!(plan(&[hex, rl], b"FE>").is_none());
        assert!(pipeline(&[0; 23], 1).is_none());
        assert!(pipeline(&[], 9).is_none());
    }
    #[test]
    fn flate_with_png_rows() {
        use std::io::Write;
        let mut encoder = flate2::write::ZlibEncoder::new(Vec::new(), flate2::Compression::fast());
        encoder.write_all(&[1, 10, 5, 3, 2, 1, 2, 3]).unwrap();
        let compressed = encoder.finish().unwrap();
        assert_eq!(
            plan(&[[15, 1, 15, 1, 8, 3]], &compressed).unwrap(),
            [10, 15, 18, 11, 17, 21]
        );
        assert!(plan(&[[15, 1, 15, 32, 16, i32::MAX]], &compressed).is_none());
    }
}

#[cfg(test)]
mod scanline_tests {
    use crate::tooling::{predict_owned, predictor};

    // Build filtered rows from independent uncompressed source bytes.
    // The encoder uses the nearest of three candidates for Paeth, with
    // left, above, upper-left tie priority.
    fn encode(plain: &[u8], row: usize, pixel: usize) -> Vec<u8> {
        let mut bytes = Vec::new();
        for (r, chunk) in plain.chunks(row).enumerate() {
            let filter = (r % 5) as u8;
            bytes.push(filter);
            for (i, &sample) in chunk.iter().enumerate() {
                let at = r * row + i;
                let a = if i >= pixel { plain[at - pixel] } else { 0 };
                let b = if r > 0 { plain[at - row] } else { 0 };
                let c = if r > 0 && i >= pixel {
                    plain[at - row - pixel]
                } else {
                    0
                };
                let estimate = i32::from(a) + i32::from(b) - i32::from(c);
                let predicted = match filter {
                    0 => 0,
                    1 => a,
                    2 => b,
                    3 => ((a as usize + b as usize) / 2) as u8,
                    _ => [a, b, c]
                        .into_iter()
                        .min_by_key(|v| (estimate - i32::from(*v)).abs())
                        .unwrap(),
                };
                bytes.push(sample.wrapping_sub(predicted));
            }
        }
        bytes
    }

    #[test]
    fn every_filter_and_partial_last_row() {
        for row in [1, 2, 3, 7, 32, 63, 128] {
            for pixel in 1..=8.min(row) {
                let plain: Vec<_> = (0..row * 15)
                    .map(|i| ((i * 137) ^ (i * i + 17)) as u8)
                    .collect();
                for cut in 0..row {
                    let part = &plain[..plain.len() - cut];
                    let encoded = encode(part, row, pixel);
                    let before = encoded.as_ptr();
                    let decoded = predict_owned(encoded, row, pixel, true).unwrap();
                    assert_eq!(decoded.as_ptr(), before);
                    assert_eq!(decoded, part);
                }
            }
        }
    }

    #[test]
    fn short_input_does_not_allocate_untrusted_row_width() {
        assert_eq!(
            predictor(&[4, 9, 10], 32 * 1024 * 1024, 1, true).unwrap(),
            [9, 19]
        );
        assert!(predict_owned(vec![1], 0, 1, true).is_none());
        assert!(predict_owned(vec![1], 1, 2, true).is_none());
        assert_eq!(
            predict_owned(vec![255, 7, 9, 0], 2, 1, true).unwrap(),
            [7, 9]
        );
    }
}
