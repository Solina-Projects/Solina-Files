//! Shared streaming codecs for standalone and TAR compression.
use std::io::{self, Read, Write};

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Codec {
    Plain,
    Gzip,
    Xz,
    Zstd,
}

impl Codec {
    pub fn from_name(name: &str) -> Option<Self> {
        let n = name.to_ascii_lowercase();
        if n.ends_with(".gz") || n.ends_with(".tgz") {
            Some(Self::Gzip)
        } else if n.ends_with(".xz") || n.ends_with(".txz") {
            Some(Self::Xz)
        } else if n.ends_with(".zst") || n.ends_with(".zstd") {
            Some(Self::Zstd)
        } else if n.ends_with(".tar") {
            Some(Self::Plain)
        } else {
            None
        }
    }

    pub fn decoder<'a, R: Read + 'a>(self, input: R) -> io::Result<Box<dyn Read + 'a>> {
        Ok(match self {
            Self::Plain => Box::new(input),
            Self::Gzip => Box::new(flate2::read::MultiGzDecoder::new(input)),
            Self::Xz => Box::new(liblzma::read::XzDecoder::new_stream(
                input,
                liblzma::stream::Stream::new_stream_decoder(
                    64 * 1024 * 1024,
                    liblzma::stream::CONCATENATED,
                )?,
            )),
            Self::Zstd => {
                let mut decoder = zstd::stream::read::Decoder::new(input)?;
                decoder.window_log_max(25)?; // 32 MiB maximum history.
                Box::new(decoder)
            }
        })
    }
}

/// Finish is mandatory: buffered content and codec trailers may fail to write.
pub enum Encoder<W: Write> {
    Plain(W),
    Gzip(flate2::write::GzEncoder<W>),
    Xz(liblzma::write::XzEncoder<W>),
    Zstd(zstd::stream::write::Encoder<'static, W>),
}

impl<W: Write> Encoder<W> {
    pub fn new(codec: Codec, output: W, level: usize) -> io::Result<Self> {
        if level > 5 {
            return Err(io::ErrorKind::InvalidInput.into());
        }
        Ok(match codec {
            Codec::Plain => Self::Plain(output),
            Codec::Gzip => Self::Gzip(flate2::write::GzEncoder::new(
                output,
                flate2::Compression::new([0, 1, 3, 6, 8, 9][level]),
            )),
            Codec::Xz => Self::Xz(liblzma::write::XzEncoder::new_stream(
                output,
                liblzma::stream::Stream::new_easy_encoder(
                    [0, 0, 3, 5, 6, 6][level],
                    liblzma::stream::Check::Crc64,
                )?,
            )),
            Codec::Zstd => {
                let mut encoder =
                    zstd::stream::write::Encoder::new(output, [1, 1, 2, 3, 8, 12][level])?;
                encoder.window_log(23)?;
                encoder.include_checksum(true)?;
                Self::Zstd(encoder)
            }
        })
    }

    pub fn finish(self) -> io::Result<W> {
        match self {
            Self::Plain(w) => Ok(w),
            Self::Gzip(w) => w.finish(),
            Self::Xz(w) => w.finish(),
            Self::Zstd(w) => w.finish(),
        }
    }
}

impl<W: Write> Write for Encoder<W> {
    fn write(&mut self, data: &[u8]) -> io::Result<usize> {
        match self {
            Self::Plain(w) => w.write(data),
            Self::Gzip(w) => w.write(data),
            Self::Xz(w) => w.write(data),
            Self::Zstd(w) => w.write(data),
        }
    }

    fn flush(&mut self) -> io::Result<()> {
        match self {
            Self::Plain(w) => w.flush(),
            Self::Gzip(w) => w.flush(),
            Self::Xz(w) => w.flush(),
            Self::Zstd(w) => w.flush(),
        }
    }
}
