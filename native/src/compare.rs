use crate::cancellation::is_cancelled;
use crate::copy::{stamp, Stamp};
use sha2::{Digest, Sha256};
use std::collections::HashMap;
use std::fs::{self, File, OpenOptions};
use std::io::{self, Read};
use std::os::unix::fs::OpenOptionsExt;
use std::path::Path;

fn check(token: i64) -> io::Result<()> {
    if is_cancelled(token) {
        Err(io::ErrorKind::Interrupted.into())
    } else {
        Ok(())
    }
}

pub(crate) fn open(path: &Path) -> io::Result<File> {
    let file = OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
        .open(path)?;
    if !file.metadata()?.is_file() {
        return Err(io::ErrorKind::InvalidInput.into());
    }
    Ok(file)
}

// A short read is not necessarily EOF. Fill each block before comparing.
pub(crate) fn block(file: &mut File, buf: &mut [u8]) -> io::Result<usize> {
    let mut n = 0;
    while n < buf.len() {
        match file.read(&mut buf[n..])? {
            0 => break,
            k => n += k,
        }
    }
    Ok(n)
}

fn stream(
    a: &mut File,
    b: &mut File,
    token: i64,
    hashes: bool,
    buffers: &mut [Vec<u8>; 2],
) -> io::Result<Vec<u8>> {
    let (mut ha, mut hb) = (Sha256::new(), Sha256::new());
    let mut same = true;
    let [x, y] = buffers;
    loop {
        check(token)?;
        let n = block(a, x)?;
        let m = block(b, y)?;
        if n == 0 && m == 0 {
            break;
        }
        if x[..n] != y[..m] {
            same = false;
            if !hashes {
                break;
            }
        }
        if hashes {
            ha.update(&x[..n]);
            hb.update(&y[..m]);
        }
    }
    let mut result = vec![same as u8];
    if hashes {
        result.extend(ha.finalize());
        result.extend(hb.finalize());
    }
    Ok(result)
}

#[derive(Clone, Copy, PartialEq)]
enum Kind {
    Missing,
    Dir,
    Regular(Stamp),
    Unknown,
}
use Kind::*;

fn kind(path: &Path) -> Kind {
    match fs::symlink_metadata(path) {
        Ok(m) if m.is_dir() => Dir,
        Ok(m) if m.is_file() => Regular(stamp(&m)),
        _ => Unknown,
    }
}

// A folder result describes the entry observed during enumeration. A new
// inode of the same size must not inherit that entry's comparison status.
struct Observed<'a> {
    path: &'a Path,
    expected: Kind,
    file: Option<File>,
}

impl<'a> Observed<'a> {
    fn new(path: &'a Path, expected: Kind) -> io::Result<Self> {
        let file = match expected {
            Regular(id) => {
                let f = open(path)?;
                if stamp(&f.metadata()?) != id {
                    return Err(io::Error::other("entry changed before comparison"));
                }
                Some(f)
            }
            _ => None,
        };
        Ok(Self {
            path,
            expected,
            file,
        })
    }

    fn verify(&self) -> io::Result<()> {
        let stable = match (self.expected, &self.file) {
            (Regular(id), Some(f)) => {
                stamp(&f.metadata()?) == id && kind(self.path) == self.expected
            }
            (Missing, None) => {
                matches!(fs::symlink_metadata(self.path), Err(e) if e.kind()==io::ErrorKind::NotFound)
            }
            (Dir, None) => kind(self.path) == Dir,
            _ => false,
        };
        if stable {
            Ok(())
        } else {
            Err(io::Error::other("entry changed during comparison"))
        }
    }
}

fn compare_entry(
    left: &Path,
    right: &Path,
    l: Kind,
    r: Kind,
    token: i64,
    buffers: &mut [Vec<u8>; 2],
) -> io::Result<u8> {
    check(token)?;
    if l == Unknown || r == Unknown {
        return Ok(4);
    }
    let mut x = Observed::new(left, l)?;
    let mut y = Observed::new(right, r)?;
    let status = match (l, r) {
        (Dir, Dir) | (Dir, Missing) | (Missing, Dir) => 5,
        (Missing, _) => 0,
        (_, Missing) => 1,
        (Regular(a), Regular(b)) if a.2 == b.2 => {
            let (Some(first), Some(second)) = (&mut x.file, &mut y.file) else {
                return Err(io::ErrorKind::InvalidData.into());
            };
            2 + stream(first, second, token, false, buffers)?[0]
        }
        _ => 2,
    };
    check(token)?;
    x.verify()?;
    y.verify()?;
    Ok(status)
}

fn children(
    path: &Path,
    side: usize,
    map: &mut HashMap<String, [Kind; 2]>,
    token: i64,
) -> io::Result<()> {
    for entry in fs::read_dir(path)? {
        check(token)?;
        let e = entry?;
        let name = e
            .file_name()
            .into_string()
            .map_err(|_| io::ErrorKind::InvalidData)?;
        map.entry(name).or_insert([Missing; 2])[side] = kind(&e.path());
    }
    Ok(())
}

fn size(k: Kind) -> i64 {
    if let Regular(n) = k {
        n.2 as i64
    } else {
        -1
    }
}
// Keep paths in the output buffer. Only move compact offsets while ordering
// complete relative paths, including separators and supplementary characters.
#[derive(Default)]
struct FolderRows {
    data: Vec<u8>,
    spans: Vec<(u32, u32)>,
}
impl FolderRows {
    fn push(&mut self, name: &str, status: u8, a: Kind, b: Kind) -> io::Result<()> {
        let start = self.data.len();
        row(&mut self.data, name, status, a, b)?;
        self.spans.push((start as u32, self.data.len() as u32));
        Ok(())
    }

    fn finish(mut self, token: i64) -> io::Result<Vec<u8>> {
        check(token)?;
        let data = &self.data;
        let key = |&(start, end): &(u32, u32)| {
            std::str::from_utf8(&data[start as usize + 21..end as usize])
                .expect("record path was copied from str")
        };
        let compare =
            |a: &(u32, u32), b: &(u32, u32)| key(a).encode_utf16().cmp(key(b).encode_utf16());
        if self.spans.windows(2).all(|p| compare(&p[0], &p[1]).is_le()) {
            check(token)?;
            return Ok(self.data);
        }
        self.spans.sort_unstable_by(compare);
        check(token)?;
        let mut ordered = Vec::with_capacity(data.len());
        for (i, (start, end)) in self.spans.into_iter().enumerate() {
            if i % 1024 == 0 {
                check(token)?;
            }
            ordered.extend_from_slice(&data[start as usize..end as usize]);
        }
        check(token)?;
        Ok(ordered)
    }
}

fn row(out: &mut Vec<u8>, name: &str, status: u8, a: Kind, b: Kind) -> io::Result<()> {
    if out.len() + 21 + name.len() > 32 * 1024 * 1024 {
        return Err(io::ErrorKind::InvalidData.into());
    }
    out.push(status);
    out.extend(size(a).to_be_bytes());
    out.extend(size(b).to_be_bytes());
    out.extend((name.len() as u32).to_be_bytes());
    out.extend(name.as_bytes());
    Ok(())
}

// A one-byte rejection is distinct from an unavailable native implementation.
// Never retry a changed snapshot as if it were the original pair.
const BINARY_REJECTED: u8 = 2;

fn binary_snapshot(
    left: &Path,
    right: &Path,
    token: i64,
    buffers: &mut [Vec<u8>; 2],
    after_read: impl FnOnce(),
) -> io::Result<Vec<u8>> {
    check(token)?;
    let a = kind(left);
    let b = kind(right);
    if !matches!((a, b), (Regular(_), Regular(_))) {
        return Err(io::ErrorKind::InvalidInput.into());
    }
    let mut x = Observed::new(left, a)?;
    let mut y = Observed::new(right, b)?;
    let (Some(first), Some(second)) = (&mut x.file, &mut y.file) else {
        return Err(io::ErrorKind::InvalidData.into());
    };
    let packet = stream(first, second, token, true, buffers)?;
    after_read();
    check(token)?;
    x.verify()?;
    y.verify()?;
    Ok(packet)
}

const TEXT_LIMIT: usize = 4 * 1024 * 1024;
const HEAD: usize = 8192;

fn binary_head(data: &[u8]) -> bool {
    !data.starts_with(&[0xff, 0xfe]) && !data.starts_with(&[0xfe, 0xff]) && data.contains(&0)
}

fn read_until(file: &mut File, data: &mut Vec<u8>, end: usize, token: i64) -> io::Result<()> {
    while data.len() < end {
        check(token)?;
        let start = data.len();
        data.resize(end.min(start + 65536), 0);
        file.read_exact(&mut data[start..])?;
    }
    Ok(())
}

// 0 selects binary comparison. 1 carries two length-delimited byte strings.
// A read failure is reported separately so a stale pair cannot be retried.
pub fn text_pair(left: &Path, right: &Path, token: i64) -> io::Result<Vec<u8>> {
    check(token)?;
    let (a, b) = (kind(left), kind(right));
    let (Regular(x), Regular(y)) = (a, b) else {
        return Err(io::ErrorKind::InvalidInput.into());
    };
    if x.2 > TEXT_LIMIT as u64 || y.2 > TEXT_LIMIT as u64 {
        return Ok(vec![0]);
    }
    let mut first = Observed::new(left, a)?;
    let mut second = Observed::new(right, b)?;
    let mut parts = [Vec::new(), Vec::new()];
    let lengths = [x.2 as usize, y.2 as usize];
    let (Some(f), Some(g)) = (&mut first.file, &mut second.file) else {
        return Err(io::ErrorKind::InvalidInput.into());
    };
    let files = [f, g];
    for i in 0..2 {
        read_until(files[i], &mut parts[i], lengths[i].min(HEAD), token)?;
        if binary_head(&parts[i]) {
            return Ok(vec![0]);
        }
    }
    for i in 0..2 {
        read_until(files[i], &mut parts[i], lengths[i], token)?;
        if files[i].read(&mut [0u8; 1])? != 0 {
            return Err(io::ErrorKind::InvalidData.into());
        }
    }
    check(token)?;
    first.verify()?;
    second.verify()?;
    let mut packet = Vec::with_capacity(9 + lengths[0] + lengths[1]);
    packet.push(1);
    for part in parts {
        packet.extend_from_slice(&(part.len() as u32).to_be_bytes());
        packet.extend_from_slice(&part);
    }
    Ok(packet)
}

pub fn run(left: &Path, right: &Path, folders: bool, token: i64) -> io::Result<Vec<u8>> {
    let mut buffers = [vec![0; 65536], vec![0; 65536]];
    if !folders {
        return match binary_snapshot(left, right, token, &mut buffers, || {}) {
            Ok(packet) => Ok(packet),
            Err(e) if e.kind() == io::ErrorKind::Interrupted => Err(e),
            Err(_) => Ok(vec![BINARY_REJECTED]),
        };
    }
    let mut out = FolderRows::default();
    let mut stack = vec![(String::new(), kind(left), kind(right))];
    while let Some((rel, a, b)) = stack.pop() {
        check(token)?;
        let mut names = HashMap::new();
        // Never infer absence from a partial directory listing.
        if (rel.is_empty() && (a != Dir || b != Dir))
            || (a == Dir && children(&left.join(&rel), 0, &mut names, token).is_err())
            || (b == Dir && children(&right.join(&rel), 1, &mut names, token).is_err())
        {
            check(token)?;
            out.push(if rel.is_empty() { "." } else { &rel }, 4, a, b)?;
            continue;
        }
        if names.is_empty() && (a == Missing || b == Missing) {
            out.push(&rel, if a == Missing { 0 } else { 1 }, a, b)?;
        }
        for (name, [l, r]) in names {
            check(token)?;
            let path = if rel.is_empty() {
                name
            } else {
                format!("{rel}/{name}")
            };
            let result = compare_entry(
                &left.join(&path),
                &right.join(&path),
                l,
                r,
                token,
                &mut buffers,
            )
            .unwrap_or(4);
            if result == 5 {
                stack.push((path, l, r));
            } else {
                out.push(&path, result, l, r)?;
            }
        }
    }
    out.finish(token)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn complete_paths_use_java_order_and_keep_metadata() {
        let mut rows = FolderRows::default();
        for (i, path) in ["a0", "a/z", "😀", "a-", "\u{e000}", "a/سند", "a/سند/x"]
            .iter()
            .enumerate()
        {
            rows.push(path, 2, Regular((0, 0, i as u64, 0, 0, 0, 0)), Missing)
                .unwrap();
        }
        let mut expected = Vec::new();
        for (i, path) in [
            (3, "a-"),
            (1, "a/z"),
            (5, "a/سند"),
            (6, "a/سند/x"),
            (0, "a0"),
            (2, "😀"),
            (4, "\u{e000}"),
        ] {
            row(
                &mut expected,
                path,
                2,
                Regular((0, 0, i as u64, 0, 0, 0, 0)),
                Missing,
            )
            .unwrap();
        }
        assert_eq!(rows.finish(0).unwrap(), expected);
        assert!(FolderRows::default().finish(0).unwrap().is_empty());
    }
    #[test]
    fn rejects_same_size_replacement_and_changed_contents() {
        let dir = std::env::temp_dir().join(format!("solina-observed-{}", std::process::id()));
        fs::create_dir(&dir).unwrap();
        let path = dir.join("file");
        let replacement = dir.join("replacement");
        fs::write(&path, b"before").unwrap();
        let expected = kind(&path);
        let opened = Observed::new(&path, expected).unwrap();
        fs::write(&replacement, b"after!").unwrap();
        fs::rename(&replacement, &path).unwrap();
        assert!(opened.verify().is_err());
        assert!(Observed::new(&path, expected).is_err());
        let next = Observed::new(&path, kind(&path)).unwrap();
        fs::write(&path, b"short").unwrap();
        assert!(next.verify().is_err());
        fs::remove_dir_all(dir).unwrap();
    }
    #[test]
    fn missing_entry_must_still_be_absent() {
        let dir = std::env::temp_dir().join(format!("solina-missing-{}", std::process::id()));
        fs::create_dir(&dir).unwrap();
        let path = dir.join("new");
        let absent = Observed::new(&path, Missing).unwrap();
        absent.verify().unwrap();
        std::os::unix::fs::symlink(dir.join("missing"), &path).unwrap();
        assert!(absent.verify().is_err());
        fs::remove_dir_all(dir).unwrap();
    }
    #[test]
    fn binary_snapshot_rejects_replacement_after_read() {
        let d = std::env::temp_dir().join(format!("solina-binary-{}", std::process::id()));
        fs::create_dir(&d).unwrap();
        let a = d.join("a");
        let b = d.join("b");
        let replacement = d.join("other");
        for path in [&a, &b, &replacement] {
            fs::write(path, b"same").unwrap();
        }
        let mut buffers = [vec![0; 2], vec![0; 2]];
        let result = binary_snapshot(&a, &b, 0, &mut buffers, || {
            fs::rename(&replacement, &b).unwrap();
        });
        assert!(result.is_err());
        assert_eq!(run(&a, &b, false, 0).unwrap().len(), 65);
        assert!(binary_snapshot(&a, &b, 0, &mut buffers, || fs::remove_file(&a).unwrap()).is_err());
        assert_eq!(run(&a, &b, false, 0).unwrap(), [BINARY_REJECTED]);
        fs::remove_dir_all(d).unwrap();
    }
    #[test]
    fn binary_snapshot_cancellation_does_not_return_rejection() {
        let token = 15123;
        assert!(crate::cancellation::begin(token));
        crate::cancellation::cancel(token);
        assert_eq!(
            run(Path::new("."), Path::new("."), false, token)
                .unwrap_err()
                .kind(),
            io::ErrorKind::Interrupted
        );
        crate::cancellation::finish(token);
    }
    #[test]
    fn text_pair_limits_and_binary_detection() {
        let dir = std::env::temp_dir().join(format!("solina-text-{}", std::process::id()));
        fs::create_dir(&dir).unwrap();
        let a = dir.join("a");
        let b = dir.join("b");
        fs::write(&a, []).unwrap();
        fs::write(&b, [0xff, 0xfe, 0, 1]).unwrap();
        assert_eq!(
            text_pair(&a, &b, 0).unwrap(),
            [1, 0, 0, 0, 0, 0, 0, 0, 4, 255, 254, 0, 1]
        );
        let mut data = vec![42; TEXT_LIMIT];
        data[HEAD] = 0;
        fs::write(&a, &data).unwrap();
        assert_eq!(text_pair(&a, &b, 0).unwrap().len(), TEXT_LIMIT + 13);
        data[HEAD - 1] = 0;
        fs::write(&a, &data).unwrap();
        assert_eq!(text_pair(&a, &b, 0).unwrap(), [0]);
        fs::write(&a, vec![42; TEXT_LIMIT + 1]).unwrap();
        assert_eq!(text_pair(&a, &b, 0).unwrap(), [0]);
        fs::remove_dir_all(dir).unwrap();
        assert!(text_pair(&a, &b, 0).is_err());
    }
    #[test]
    fn cancelled_before_traversal() {
        let t = 15015;
        assert!(crate::cancellation::begin(t));
        crate::cancellation::cancel(t);
        assert_eq!(
            run(Path::new("."), Path::new("."), true, t)
                .unwrap_err()
                .kind(),
            io::ErrorKind::Interrupted
        );
        crate::cancellation::finish(t);
    }
}
