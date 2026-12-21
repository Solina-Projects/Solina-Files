use crate::cancellation::is_cancelled;
use sha2::{Digest, Sha256};
use std::collections::BTreeMap;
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
    mut a: File,
    mut b: File,
    token: i64,
    hashes: bool,
    buffers: &mut [Vec<u8>; 2],
) -> io::Result<Vec<u8>> {
    let (mut ha, mut hb) = (Sha256::new(), Sha256::new());
    let mut same = true;
    let [x, y] = buffers;
    loop {
        check(token)?;
        let n = block(&mut a, x)?;
        let m = block(&mut b, y)?;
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
    Regular(i64),
    Unknown,
}
use Kind::*;

fn kind(path: &Path) -> Kind {
    match fs::symlink_metadata(path) {
        Ok(m) if m.is_dir() => Dir,
        Ok(m) if m.is_file() => Regular(m.len() as i64),
        _ => Unknown,
    }
}

fn children(
    path: &Path,
    side: usize,
    map: &mut BTreeMap<String, [Kind; 2]>,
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
        n
    } else {
        -1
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

pub fn run(left: &Path, right: &Path, folders: bool, token: i64) -> io::Result<Vec<u8>> {
    let mut buffers = [vec![0; 65536], vec![0; 65536]];
    if !folders {
        return stream(open(left)?, open(right)?, token, true, &mut buffers);
    }
    let mut out = Vec::new();
    let mut stack = vec![(String::new(), kind(left), kind(right))];
    while let Some((rel, a, b)) = stack.pop() {
        check(token)?;
        let mut names = BTreeMap::new();
        // Never infer absence from a partial directory listing.
        if (rel.is_empty() && (a != Dir || b != Dir))
            || (a == Dir && children(&left.join(&rel), 0, &mut names, token).is_err())
            || (b == Dir && children(&right.join(&rel), 1, &mut names, token).is_err())
        {
            check(token)?;
            row(&mut out, if rel.is_empty() { "." } else { &rel }, 4, a, b)?;
            continue;
        }
        if names.is_empty() && (a == Missing || b == Missing) {
            row(&mut out, &rel, if a == Missing { 0 } else { 1 }, a, b)?;
        }
        for (name, [l, r]) in names {
            check(token)?;
            let path = if rel.is_empty() {
                name
            } else {
                format!("{rel}/{name}")
            };
            let result = (|| -> io::Result<u8> {
                let x = if matches!(l, Regular(_)) {
                    Some(open(&left.join(&path))?)
                } else {
                    None
                };
                let y = if matches!(r, Regular(_)) {
                    Some(open(&right.join(&path))?)
                } else {
                    None
                };
                Ok(match (l, r) {
                    (Unknown, _) | (_, Unknown) => 4,
                    (Dir, Dir) | (Dir, Missing) | (Missing, Dir) => 5,
                    (Missing, _) => 0,
                    (_, Missing) => 1,
                    (Regular(n), Regular(m)) if n == m => {
                        let equal = stream(x.unwrap(), y.unwrap(), token, false, &mut buffers)?[0];
                        2 + equal
                    }
                    _ => 2,
                })
            })()
            .unwrap_or(4);
            if result == 5 {
                stack.push((path, l, r));
            } else {
                row(&mut out, &path, result, l, r)?;
            }
        }
    }
    check(token)?;
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;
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
