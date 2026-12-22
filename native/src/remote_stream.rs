//! Bounded, protocol-independent stream framing. Network authentication and
//! stream lifetime stay in the Android adapters; Rust owns count validation
//! and optional SHA-256 for the bytes crossing the stream.
use std::io;

pub const CHUNK: usize = 64 * 1024;
const MAX_EMPTY: u8 = 16;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ReadStep {
    End,
    Again,
    Bytes(usize),
}

pub struct Counter {
    expected: Option<i64>,
    total: i64,
    empty: u8,
}

impl Counter {
    pub fn new(expected: i64) -> io::Result<Self> {
        if expected < -1 {
            return Err(invalid());
        }
        Ok(Self {
            expected: (expected >= 0).then_some(expected),
            total: 0,
            empty: 0,
        })
    }

    pub fn accept(&mut self, n: i32) -> io::Result<ReadStep> {
        match n {
            -1 if self.expected.is_none_or(|size| size == self.total) => Ok(ReadStep::End),
            -1 => Err(io::ErrorKind::UnexpectedEof.into()),
            0 => {
                self.empty += 1;
                if self.empty >= MAX_EMPTY {
                    Err(invalid())
                } else {
                    Ok(ReadStep::Again)
                }
            }
            n if n > 0 && n as usize <= CHUNK => {
                self.empty = 0;
                let next = self.total.checked_add(n as i64).ok_or_else(invalid)?;
                if self.expected.is_some_and(|size| next > size) {
                    return Err(invalid());
                }
                self.total = next;
                Ok(ReadStep::Bytes(n as usize))
            }
            _ => Err(invalid()),
        }
    }

    pub fn total(&self) -> i64 {
        self.total
    }
}

fn invalid() -> io::Error {
    io::ErrorKind::InvalidData.into()
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn exact_length_and_short_or_extra_bytes() {
        let mut c = Counter::new(4).unwrap();
        assert_eq!(c.accept(2).unwrap(), ReadStep::Bytes(2));
        assert!(c.accept(-1).is_err());
        assert!(c.accept(3).is_err());
        assert_eq!(c.total(), 2);
        assert_eq!(c.accept(2).unwrap(), ReadStep::Bytes(2));
        assert_eq!(c.accept(-1).unwrap(), ReadStep::End);
        let mut zero = Counter::new(0).unwrap();
        assert!(zero.accept(1).is_err());
        assert_eq!(zero.accept(-1).unwrap(), ReadStep::End);
    }
    #[test]
    fn counts_unknown_size_and_rejects_stalling_or_invalid_reads() {
        let mut c = Counter::new(-1).unwrap();
        for _ in 0..15 {
            assert_eq!(c.accept(0).unwrap(), ReadStep::Again);
        }
        assert!(c.accept(0).is_err());
        let mut c = Counter::new(-1).unwrap();
        assert!(c.accept(-2).is_err());
        assert!(c.accept(CHUNK as i32 + 1).is_err());
        assert_eq!(c.accept(CHUNK as i32).unwrap(), ReadStep::Bytes(CHUNK));
        assert_eq!(c.accept(-1).unwrap(), ReadStep::End);
        assert_eq!(c.total(), CHUNK as i64);
        c.total = i64::MAX;
        assert!(c.accept(1).is_err());
    }
}
