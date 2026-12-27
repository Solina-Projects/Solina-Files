//! Local read-only sync inventory. Do not follow links or mistake an unreadable
//! folder for an empty one. The caller still compares a fresh snapshot before
//! applying any writes; this is not a filesystem-wide atomic snapshot.
use crate::copy::{stamp, Stamp};
use sha2::{Digest, Sha256};
use std::collections::BTreeMap;
use std::fs::{self, Metadata, OpenOptions};
use std::io::{self, Read};
use std::os::unix::fs::{MetadataExt, OpenOptionsExt};
use std::path::{Path, PathBuf};

const MAX_ENTRIES: usize = 50_000;
const MAX_CHARS: usize = 4_000_000;
const MAX_DEPTH: usize = 64;
const MAX_NAME: usize = 4096;

#[derive(Debug)]
pub enum Error {
    Io,
    Changed,
    Invalid,
    Limit,
    Artifact,
    Cancelled,
}
impl From<io::Error> for Error {
    fn from(_: io::Error) -> Self {
        Error::Io
    }
}
impl Error {
    pub fn packet(&self) -> Vec<u8> {
        vec![match self {
            Self::Io => 1,
            Self::Changed => 2,
            Self::Invalid => 3,
            Self::Limit => 4,
            Self::Artifact => 5,
            Self::Cancelled => 6,
        }]
    }
}
type Result<T> = std::result::Result<T, Error>;

#[derive(Debug, PartialEq, Eq)]
struct Entry {
    kind: u8, // FILE, DIRECTORY, UNSAFE: same order as Kotlin
    size: i64,
    modified: i64,
    stamp: Stamp,
    digest: Option<[u8; 32]>,
}
impl Entry {
    fn new(m: &Metadata) -> Result<Self> {
        let kind = if m.is_file() {
            0
        } else if m.is_dir() {
            1
        } else {
            2
        };
        Ok(Self {
            kind,
            size: if kind == 0 {
                i64::try_from(m.len()).map_err(|_| Error::Limit)?
            } else {
                0
            },
            modified: if kind == 0 {
                m.mtime()
                    .checked_mul(1000)
                    .and_then(|v| v.checked_add(m.mtime_nsec() / 1_000_000))
                    .ok_or(Error::Limit)?
            } else {
                0
            },
            stamp: stamp(m),
            digest: None,
        })
    }
}
fn valid_component(name: &str) -> bool {
    !name.is_empty()
        && name != "."
        && name != ".."
        && !name.contains(['/', '\\', '\0'])
        && name.encode_utf16().count() <= MAX_NAME
}
fn artifact(name: &str) -> bool {
    name.strip_prefix(".solina-sync-")
        .and_then(|r| r.strip_suffix(".part").or_else(|| r.strip_suffix(".bak")))
        .is_some_and(|id| {
            id.len() == 36
                && id
                    .bytes()
                    .all(|c| c.is_ascii_digit() || (b'a'..=b'f').contains(&c) || c == b'-')
        })
}
fn check_dir(path: &Path) -> Result<Metadata> {
    let m = fs::symlink_metadata(path)?;
    if !m.is_dir() || path.canonicalize()? != path {
        return Err(Error::Changed);
    }
    Ok(m)
}
fn fresh(path: &Path, expected: Stamp) -> Result<()> {
    if stamp(&fs::symlink_metadata(path)?) != expected {
        return Err(Error::Changed);
    }
    Ok(())
}
fn digest(
    path: &Path,
    expected: &Entry,
    active: &mut impl FnMut() -> Result<()>,
) -> Result<[u8; 32]> {
    if path.canonicalize()? != path {
        return Err(Error::Changed);
    }
    // O_NONBLOCK prevents waiting on a FIFO swapped in before open.
    let mut file = OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
        .open(path)?;
    let m = file.metadata()?;
    if !m.is_file() || stamp(&m) != expected.stamp {
        return Err(Error::Changed);
    }
    let mut remaining = expected.size as u64;
    let mut hasher = Sha256::new();
    let mut buffer = vec![0; 128 * 1024];
    while remaining > 0 {
        active()?;
        let limit = remaining.min(buffer.len() as u64) as usize;
        let n = file.read(&mut buffer[..limit])?;
        if n == 0 {
            return Err(Error::Changed);
        }
        hasher.update(&buffer[..n]);
        remaining -= n as u64;
    }
    if file.read(&mut buffer[..1])? != 0
        || stamp(&file.metadata()?) != expected.stamp
        || path.canonicalize()? != path
    {
        return Err(Error::Changed);
    }
    fresh(path, expected.stamp)?;
    Ok(hasher.finalize().into())
}

fn inventory(
    root: &Path,
    active: &mut impl FnMut() -> Result<()>,
) -> Result<(Stamp, BTreeMap<String, Entry>)> {
    let root_stamp = stamp(&check_dir(root)?);
    let mut rows = BTreeMap::new();
    let mut pending = vec![(PathBuf::new(), 0usize)];
    let mut chars = 0usize;
    while let Some((relative, depth)) = pending.pop() {
        active()?;
        let dir = if relative.as_os_str().is_empty() {
            root.to_path_buf()
        } else {
            root.join(&relative)
        };
        let before = stamp(&check_dir(&dir)?);
        if depth != 0 {
            let previous: &Entry = rows
                .get(relative.to_str().ok_or(Error::Invalid)?)
                .ok_or(Error::Changed)?;
            if previous.stamp != before {
                return Err(Error::Changed);
            }
        } else if before != root_stamp {
            return Err(Error::Changed);
        }
        for item in fs::read_dir(&dir)? {
            active()?;
            if rows.len() >= MAX_ENTRIES || depth >= MAX_DEPTH {
                return Err(Error::Limit);
            }
            let item = item?;
            let name = item.file_name();
            let name = name.to_str().ok_or(Error::Invalid)?;
            if !valid_component(name) {
                return Err(Error::Invalid);
            }
            if artifact(name) {
                return Err(Error::Artifact);
            }
            let rel = relative.join(name);
            let path = rel.to_str().ok_or(Error::Invalid)?;
            let units = path.encode_utf16().count();
            chars = chars.checked_add(units).ok_or(Error::Limit)?;
            if units > MAX_NAME || chars > MAX_CHARS {
                return Err(Error::Limit);
            }
            let m = fs::symlink_metadata(root.join(&rel))?;
            let entry = Entry::new(&m)?;
            if entry.kind == 1 {
                pending.push((rel.clone(), depth + 1));
            }
            if rows.insert(path.to_owned(), entry).is_some() {
                return Err(Error::Changed);
            }
        }
        fresh(&dir, before)?;
    }
    fresh(root, root_stamp)?;
    Ok((root_stamp, rows))
}
pub fn snapshot(
    root: &Path,
    hashes: bool,
    mut active: impl FnMut() -> Result<()>,
) -> Result<Vec<u8>> {
    let (root_stamp, mut rows) = inventory(root, &mut active)?;
    if hashes {
        for (rel, row) in &mut rows {
            active()?;
            if row.kind == 0 {
                row.digest = Some(digest(&root.join(rel), row, &mut active)?);
            }
        }
    }
    // Compare high-resolution timestamps, extended identity and type after
    // opening all directories and (optionally) reading all file content.
    let (after_root, after) = inventory(root, &mut active)?;
    if root_stamp != after_root
        || rows.len() != after.len()
        || rows.iter().any(|(path, row)| {
            !after
                .get(path)
                .is_some_and(|other| other.stamp == row.stamp && other.kind == row.kind)
        })
    {
        return Err(Error::Changed);
    }
    // DataInputStream compatible lengths, signed longs and ASCII hashes.
    let mut out = vec![0];
    out.extend_from_slice(&(rows.len() as u32).to_be_bytes());
    for (path, row) in rows {
        out.extend_from_slice(&(path.len() as u32).to_be_bytes());
        out.extend_from_slice(path.as_bytes());
        out.push(row.kind);
        out.extend_from_slice(&row.size.to_be_bytes());
        out.extend_from_slice(&row.modified.to_be_bytes());
        if let Some(hash) = row.digest {
            out.extend_from_slice(&hash);
        }
    }
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::os::unix::fs::symlink;
    struct Temp(PathBuf);
    impl Temp {
        fn new(tag: &str) -> Self {
            let p = std::env::temp_dir().join(format!("solina-sync-{}-{tag}", std::process::id()));
            fs::create_dir(&p).unwrap();
            Self(p)
        }
    }
    impl Drop for Temp {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.0);
        }
    }
    #[test]
    fn hashes_empty_dirs_and_never_follows_links() {
        let t = Temp::new("snapshot");
        fs::create_dir(t.0.join("empty")).unwrap();
        fs::write(t.0.join("سلام"), b"abc").unwrap();
        symlink("/nonexistent", t.0.join("link")).unwrap();
        let data = snapshot(&t.0, true, || Ok(())).unwrap();
        assert_eq!(&data[..5], &[0, 0, 0, 0, 3]);
        assert!(data
            .windows(32)
            .any(|s| s == Sha256::digest(b"abc").as_slice()));
        assert!(snapshot(&t.0.join("link"), true, || Ok(())).is_err());
    }
    #[test]
    fn artifacts_and_cancellation_are_not_empty_success() {
        let t = Temp::new("artifact");
        fs::write(
            t.0.join(".solina-sync-00000000-0000-0000-0000-000000000000.bak"),
            b"x",
        )
        .unwrap();
        assert!(matches!(
            snapshot(&t.0, false, || Ok(())),
            Err(Error::Artifact)
        ));
        assert!(matches!(
            snapshot(&t.0, true, || Err(Error::Cancelled)),
            Err(Error::Cancelled)
        ));
    }
    #[test]
    fn reject_invalid_names_and_changed_files() {
        let t = Temp::new("changed");
        fs::write(t.0.join("a\\b"), b"x").unwrap();
        assert!(matches!(
            snapshot(&t.0, true, || Ok(())),
            Err(Error::Invalid)
        ));
        fs::remove_file(t.0.join("a\\b")).unwrap();
        let p = t.0.join("file");
        fs::write(&p, vec![7; 256 * 1024]).unwrap();
        let e = Entry::new(&fs::symlink_metadata(&p).unwrap()).unwrap();
        let mut first = true;
        assert!(matches!(
            digest(&p, &e, &mut || {
                if first {
                    first = false;
                    fs::write(&p, b"new").unwrap();
                }
                Ok(())
            }),
            Err(Error::Changed)
        ));
    }
}
