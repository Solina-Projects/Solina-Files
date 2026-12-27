//! STRAVLT1 streaming framing. One authenticated record per chunk; the final
//! bit is authenticated, even for empty and exact-multiple files. The Java
//! caller supplies the unique ID/secure random nonce prefix and lock callbacks.
use crate::crypt;
use zeroize::Zeroizing;
const MAGIC: &[u8; 8] = b"STRAVLT1";
const HEADER: usize = 64;
const TAG: usize = 16;
pub const SCRATCH: usize = 64 * 1024;
#[derive(Debug, PartialEq, Eq)]
pub enum Error {
    Io,
    Invalid,
    Auth,
    TooLarge,
    Locked,
}
type Result<T> = std::result::Result<T, Error>;
pub trait Pipe {
    fn read(&mut self, buffer: &mut [u8]) -> Result<usize>;
    fn write(&mut self, data: &[u8]) -> Result<()>;
    fn active(&mut self) -> Result<()>;
    fn progress(&mut self, total: i64) -> Result<()>;
}
fn header(id: &[u8], prefix: &[u8], log: u8) -> Result<[u8; HEADER]> {
    if id.len() != 16 || prefix.len() != 19 || !(12..=24).contains(&log) {
        return Err(Error::Invalid);
    }
    let mut h = [0; HEADER];
    h[..8].copy_from_slice(MAGIC);
    h[8] = 1;
    h[9] = log;
    h[16..32].copy_from_slice(id);
    h[32..51].copy_from_slice(prefix);
    Ok(h)
}
fn parse_header(h: &[u8; HEADER], id: &[u8]) -> Result<usize> {
    if id.len() != 16
        || &h[..8] != MAGIC
        || h[8] != 1
        || !(12..=24).contains(&h[9])
        || &h[16..32] != id
    {
        return Err(Error::Invalid);
    }
    Ok(1usize << h[9])
}
fn nonce(h: &[u8; HEADER], index: u32, last: bool) -> [u8; 24] {
    let mut n = [0; 24];
    n[..19].copy_from_slice(&h[32..51]);
    n[19..23].copy_from_slice(&index.to_be_bytes());
    n[23] = u8::from(last);
    n
}
fn fill(pipe: &mut impl Pipe, buf: &mut [u8], mut at: usize) -> Result<usize> {
    while at < buf.len() {
        pipe.active()?;
        let limit = (buf.len() - at).min(SCRATCH);
        let n = pipe.read(&mut buf[at..at + limit])?;
        if n > limit {
            return Err(Error::Io);
        }
        if n == 0 {
            break;
        }
        at += n;
    }
    Ok(at)
}
// A one-byte lookahead preserves the final tag for an exact chunk boundary
// without emitting an extra authenticated empty record.
fn records(
    pipe: &mut impl Pipe,
    h: &[u8; HEADER],
    key: &[u8],
    size: usize,
    decrypt: bool,
) -> Result<i64> {
    let mut buf = Zeroizing::new(vec![0; size]);
    let mut next = Zeroizing::new([0u8; 1]);
    let mut carried = 0;
    let mut index = 0u32;
    let mut total = 0i64;
    loop {
        pipe.active()?;
        let n = fill(pipe, &mut buf, carried)?;
        let last = if n < size {
            true
        } else {
            fill(pipe, &mut next[..], 0)? == 0
        };
        let nn = nonce(h, index, last);
        let output = Zeroizing::new(if decrypt {
            if n < TAG {
                return Err(Error::Invalid);
            }
            crypt::open(key, &nn, h, &buf[..n]).map_err(|_| Error::Auth)?
        } else {
            crypt::seal(key, &nn, h, &buf[..n]).map_err(|_| Error::Invalid)?
        });
        let plain = if decrypt { output.len() } else { n };
        total = total.checked_add(plain as i64).ok_or(Error::TooLarge)?;
        pipe.active()?;
        for chunk in output.chunks(SCRATCH) {
            pipe.active()?;
            pipe.write(chunk)?;
        }
        pipe.progress(total)?;
        if last {
            return Ok(total);
        }
        index = index.checked_add(1).ok_or(Error::TooLarge)?;
        buf[0] = next[0];
        carried = 1;
    }
}
pub fn run(
    pipe: &mut impl Pipe,
    key: &[u8],
    id: &[u8],
    prefix: &[u8],
    log: u8,
    decrypt: bool,
) -> Result<i64> {
    if key.len() != 32 {
        return Err(Error::Invalid);
    }
    pipe.active()?;
    if decrypt {
        let mut h = [0; HEADER];
        if fill(pipe, &mut h, 0)? != HEADER {
            return Err(Error::Invalid);
        }
        let size = parse_header(&h, id)?;
        records(pipe, &h, key, size + TAG, true)
    } else {
        let h = header(id, prefix, log)?;
        pipe.write(&h)?;
        records(pipe, &h, key, 1usize << log, false)
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    struct Memory {
        data: Vec<u8>,
        at: usize,
        out: Vec<u8>,
        step: usize,
        lock_at: Option<usize>,
    }
    impl Memory {
        fn new(data: Vec<u8>, step: usize) -> Self {
            Self {
                data,
                at: 0,
                out: Vec::new(),
                step,
                lock_at: None,
            }
        }
    }
    impl Pipe for Memory {
        fn read(&mut self, b: &mut [u8]) -> Result<usize> {
            let n = b.len().min(self.data.len() - self.at).min(self.step);
            b[..n].copy_from_slice(&self.data[self.at..self.at + n]);
            self.at += n;
            Ok(n)
        }
        fn write(&mut self, b: &[u8]) -> Result<()> {
            self.out.extend_from_slice(b);
            Ok(())
        }
        fn active(&mut self) -> Result<()> {
            if self.lock_at.is_some_and(|n| self.at >= n) {
                Err(Error::Locked)
            } else {
                Ok(())
            }
        }
        fn progress(&mut self, _: i64) -> Result<()> {
            Ok(())
        }
    }
    #[test]
    fn exact_boundaries_and_partial_reads() {
        for n in [0usize, 1, 4095, 4096, 4097, 8192, 9001] {
            let original: Vec<u8> = (0..n).map(|i| (i % 251) as u8).collect();
            let mut enc = Memory::new(original.clone(), 37);
            assert_eq!(
                run(&mut enc, &[1; 32], &[2; 16], &[3; 19], 12, false),
                Ok(n as i64)
            );
            let chunks = n.max(1).div_ceil(4096);
            assert_eq!(enc.out.len(), 64 + n + 16 * chunks);
            let mut dec = Memory::new(enc.out, 113);
            assert_eq!(
                run(&mut dec, &[1; 32], &[2; 16], &[], 0, true),
                Ok(n as i64)
            );
            assert_eq!(dec.out, original);
        }
    }
    #[test]
    fn final_record_authentication_and_lock() {
        let mut enc = Memory::new(vec![7; 4096 * 2], 4096);
        run(&mut enc, &[1; 32], &[2; 16], &[3; 19], 12, false).unwrap();
        let data = enc.out;
        for n in [1, 63, 64, 64 + 4096 + 16, data.len() - 1] {
            let mut dec = Memory::new(data[..n].to_vec(), 4096);
            assert!(run(&mut dec, &[1; 32], &[2; 16], &[], 0, true).is_err());
        }
        let mut bad = Memory::new(data.clone(), 4096);
        assert!(run(&mut bad, &[1; 32], &[3; 16], &[], 0, true).is_err());
        let mut blocked = Memory::new(vec![7; 8192], 1024);
        blocked.lock_at = Some(2048);
        assert_eq!(
            run(&mut blocked, &[1; 32], &[2; 16], &[3; 19], 12, false),
            Err(Error::Locked)
        );
        assert_eq!(blocked.out.len(), 64);
    }
}
