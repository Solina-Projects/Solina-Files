//! Verified local directory copy with a bounded inventory and iterative
//! traversal. Only files are individually atomically published; directories
//! and already committed files may remain after a failure or cancellation.
use crate::copy::{self, stamp};
use std::fs::{self, FileTimes, Metadata, OpenOptions};
use std::io;
use std::os::unix::fs::{MetadataExt, OpenOptionsExt};
use std::path::{Path, PathBuf};

const MAX_NODES: usize = 250_000;
const MAX_DEPTH: usize = 128;
const MAX_PATH_BYTES: usize = 16 * 1024 * 1024;
const OK: u8 = 0;
const SKIPPED: u8 = 1;
const NO_SPACE: u8 = 2;
const INVALID: u8 = 3;
const FAILED: u8 = 4;

type Result<T> = io::Result<T>;
fn require(ok: bool) -> Result<()> {
    if ok {
        Ok(())
    } else {
        Err(io::ErrorKind::InvalidData.into())
    }
}
fn identity(m: &Metadata) -> (u64, u64) {
    (m.dev(), m.ino())
}
fn existing(path: &Path) -> Result<Option<Metadata>> {
    match fs::symlink_metadata(path) {
        Ok(m) => Ok(Some(m)),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(None),
        Err(e) => Err(e),
    }
}
struct Entry {
    rel: PathBuf,
    before: Metadata,
    parent: Option<usize>,
}
fn joined(base: &Path, rel: &Path) -> PathBuf {
    // A trailing slash on the empty relative name can make lstat follow a
    // symlink to a directory. Keep the root name exactly as supplied.
    if rel.as_os_str().is_empty() {
        base.to_path_buf()
    } else {
        base.join(rel)
    }
}
fn inventory(root: &Path, progress: &mut impl FnMut(i64) -> Result<()>) -> Result<Vec<Entry>> {
    let mut entries = Vec::new();
    let mut stack = vec![(PathBuf::new(), None, 0usize)];
    let mut path_bytes = 0usize;
    while let Some((rel, parent, depth)) = stack.pop() {
        progress(0)?;
        require(depth <= MAX_DEPTH && entries.len() < MAX_NODES)?;
        let path = joined(root, &rel);
        let before = fs::symlink_metadata(&path)?;
        if before.is_dir() {
            require(path.canonicalize()? == path)?;
            // Read only once and bound pending entries as well as processed entries.
            let mut children = Vec::new();
            for child in fs::read_dir(&path)? {
                progress(0)?;
                require(entries.len() + stack.len() + children.len() + 1 < MAX_NODES)?;
                let child = child?;
                let child_name = child.file_name();
                let child_rel = rel.join(child_name);
                let name = child_rel.to_str().ok_or(io::ErrorKind::InvalidData)?;
                path_bytes = path_bytes
                    .checked_add(name.len())
                    .ok_or(io::ErrorKind::InvalidData)?;
                require(path_bytes <= MAX_PATH_BYTES && depth < MAX_DEPTH)?;
                children.push(child_rel);
            }
            children.sort_unstable();
            require(stamp(&fs::symlink_metadata(&path)?) == stamp(&before))?;
            for child in children.into_iter().rev() {
                stack.push((child, Some(entries.len()), depth + 1));
            }
        }
        entries.push(Entry {
            rel,
            before,
            parent,
        });
    }
    Ok(entries)
}
#[derive(Default)]
struct State {
    directory: Option<(u64, u64)>,
    visited: bool,
    failed: bool,
}
struct Record {
    rel: PathBuf,
    status: u8,
}
struct Report {
    complete: bool,
    records: Vec<Record>,
}
impl Report {
    fn add(&mut self, entry: &Entry, status: u8) {
        if status != OK {
            self.complete = false;
        }
        self.records.push(Record {
            rel: entry.rel.clone(),
            status,
        });
    }
    fn packet(self) -> Result<Vec<u8>> {
        let mut out = vec![u8::from(self.complete)];
        out.extend_from_slice(&(self.records.len() as u32).to_le_bytes());
        for rec in self.records {
            let path = rec
                .rel
                .to_str()
                .ok_or(io::ErrorKind::InvalidData)?
                .as_bytes();
            out.push(rec.status);
            out.extend_from_slice(&(path.len() as u32).to_le_bytes());
            out.extend_from_slice(path);
        }
        Ok(out)
    }
}
fn check_dir(path: &Path, expected: (u64, u64)) -> Result<()> {
    let m = fs::symlink_metadata(path)?;
    require(m.is_dir() && identity(&m) == expected && path.canonicalize()? == path)
}
fn copy_status(e: &io::Error) -> u8 {
    if e.raw_os_error() == Some(libc::ENOSPC) {
        NO_SPACE
    } else if e.kind() == io::ErrorKind::InvalidData {
        INVALID
    } else {
        FAILED
    }
}
fn open_dir(path: &Path, expected: (u64, u64)) -> Result<std::fs::File> {
    let f = OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_DIRECTORY)
        .open(path)?;
    require(identity(&f.metadata()?) == expected)?;
    Ok(f)
}
/// The report contains a relative path and status for each regular file,
/// unsupported node or skipped/failed directory. Successful directories
/// (including empty ones) do not need a record, matching the JVM contract.
pub fn run(
    root: &Path,
    target: &Path,
    temp: &str,
    replace: bool,
    keep_time: bool,
    mut progress: impl FnMut(i64) -> Result<()>,
) -> Result<Vec<u8>> {
    require(
        temp.starts_with(".solina-")
            && temp.ends_with(".part")
            && Path::new(temp).file_name().is_some_and(|s| s == temp),
    )?;
    let root_meta = fs::symlink_metadata(root)?;
    require(root_meta.is_dir())?;
    let root = root.canonicalize()?;
    require(stamp(&fs::symlink_metadata(&root)?) == stamp(&root_meta))?;
    let parent = target
        .parent()
        .ok_or(io::ErrorKind::InvalidInput)?
        .canonicalize()?;
    let parent_id = identity(&fs::symlink_metadata(&parent)?);
    let target = parent.join(target.file_name().ok_or(io::ErrorKind::InvalidInput)?);
    require(!target.starts_with(&root) && !root.starts_with(&target))?;
    let entries = inventory(&root, &mut progress)?;
    require(stamp(&entries[0].before) == stamp(&root_meta))?;
    let mut states: Vec<State> = (0..entries.len()).map(|_| State::default()).collect();
    let mut report = Report {
        complete: true,
        records: Vec::new(),
    };
    for (i, entry) in entries.iter().enumerate() {
        progress(0)?;
        let dst = joined(&target, &entry.rel);
        let src = joined(&root, &entry.rel);
        let (parent_ok, expected_parent) = match entry.parent {
            Some(p) => {
                if !states[p].visited || states[p].directory.is_none() {
                    continue;
                }
                let dir = joined(&target, &entries[p].rel);
                let id = states[p].directory.unwrap();
                (check_dir(&dir, id), id)
            }
            None => (check_dir(&parent, parent_id), parent_id),
        };
        states[i].visited = true;
        let result = (|| -> Result<Option<u8>> {
            parent_ok?;
            let current = fs::symlink_metadata(&src)?;
            require(stamp(&current) == stamp(&entry.before))?;
            if !current.is_file() && !current.is_dir() {
                return Ok(Some(FAILED));
            }
            require(src.canonicalize()? == src)?;
            let previous = existing(&dst)?;
            if previous
                .as_ref()
                .is_some_and(|m| !m.is_file() && !m.is_dir())
            {
                return Ok(Some(FAILED));
            }
            if current.is_dir() {
                if let Some(old) = previous {
                    if !replace {
                        return Ok(Some(SKIPPED));
                    }
                    if !old.is_dir() || identity(&old) == identity(&current) {
                        return Ok(Some(FAILED));
                    }
                    require(dst.canonicalize()? == dst)?;
                    states[i].directory = Some(identity(&old));
                } else {
                    // A concurrent creator must not turn a new directory into a merge.
                    fs::create_dir(&dst)?;
                    let created = fs::symlink_metadata(&dst)?;
                    require(created.is_dir() && dst.canonicalize()? == dst)?;
                    states[i].directory = Some(identity(&created));
                }
                Ok(None)
            } else {
                if previous.as_ref().is_some_and(|m| m.is_dir()) {
                    return Ok(Some(FAILED));
                }
                if previous.is_some() && !replace {
                    return Ok(Some(SKIPPED));
                }
                let stage = dst.with_file_name(temp);
                copy::run_checked(
                    &src,
                    &dst,
                    &stage,
                    replace && previous.is_some(),
                    Some((
                        stamp(&entry.before),
                        previous.as_ref().map(stamp),
                        expected_parent,
                    )),
                    keep_time,
                    &mut progress,
                )?;
                Ok(Some(OK))
            }
        })();
        match result {
            Ok(Some(status)) => {
                report.add(entry, status);
                states[i].failed = status != OK;
            }
            Ok(None) => {}
            Err(e) if e.kind() == io::ErrorKind::Interrupted => return Err(e),
            Err(e) => {
                report.add(entry, copy_status(&e));
                states[i].failed = true;
            }
        }
    }
    // Postorder: preserve directory times only for a complete subtree, and
    // verify that a source directory did not change during traversal.
    for i in (0..entries.len()).rev() {
        let entry = &entries[i];
        if !states[i].visited {
            continue;
        }
        if let Some(expected) = states[i].directory {
            progress(0)?;
            let src = joined(&root, &entry.rel);
            let dst = joined(&target, &entry.rel);
            let result = (|| -> Result<()> {
                require(stamp(&fs::symlink_metadata(&src)?) == stamp(&entry.before))?;
                check_dir(&dst, expected)?;
                if keep_time && !states[i].failed {
                    let dir = open_dir(&dst, expected)?;
                    if let Ok(t) = entry.before.modified() {
                        let _ = dir.set_times(FileTimes::new().set_modified(t));
                    }
                }
                Ok(())
            })();
            if result.is_err() {
                report.add(entry, INVALID);
                states[i].failed = true;
            }
        }
        if states[i].failed {
            if let Some(p) = entry.parent {
                states[p].failed = true;
            }
        }
    }
    report.packet()
}

#[cfg(test)]
mod tests {
    use super::*;
    fn dir(tag: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!("solina-tree-{}-{tag}", std::process::id()));
        fs::create_dir(&dir).unwrap();
        dir
    }
    fn decode(raw: &[u8]) -> (bool, Vec<(String, u8)>) {
        let n = u32::from_le_bytes(raw[1..5].try_into().unwrap());
        let mut at = 5;
        let mut result = vec![];
        for _ in 0..n {
            let s = raw[at];
            let len = u32::from_le_bytes(raw[at + 1..at + 5].try_into().unwrap()) as usize;
            at += 5;
            result.push((String::from_utf8(raw[at..at + len].to_vec()).unwrap(), s));
            at += len;
        }
        assert_eq!(at, raw.len());
        (raw[0] != 0, result)
    }
    #[test]
    fn tree_roundtrip_merge_and_empty() {
        let dir = dir("copy");
        let a = dir.join("a");
        let b = dir.join("b");
        fs::create_dir(&a).unwrap();
        fs::create_dir(a.join("empty")).unwrap();
        fs::create_dir(a.join("nested")).unwrap();
        let data = vec![7; 300_123];
        fs::write(a.join("nested/سلام😀"), &data).unwrap();
        let mut bytes = 0;
        let result = run(&a, &b, ".solina-test.part", false, true, |n| {
            bytes += n;
            Ok(())
        })
        .unwrap();
        assert_eq!(decode(&result), (true, vec![("nested/سلام😀".into(), OK)]));
        assert_eq!(bytes, data.len() as i64);
        assert_eq!(fs::read(b.join("nested/سلام😀")).unwrap(), data);
        assert!(b.join("empty").is_dir());
        fs::write(b.join("nested/سلام😀"), b"old").unwrap();
        assert_eq!(
            decode(&run(&a, &b, ".solina-test.part", false, true, |_| Ok(())).unwrap()),
            (false, vec![("".into(), SKIPPED)])
        );
        assert_eq!(fs::read(b.join("nested/سلام😀")).unwrap(), b"old");
        assert!(decode(&run(&a, &b, ".solina-test.part", true, true, |_| Ok(())).unwrap()).0);
        assert_eq!(fs::read(b.join("nested/سلام😀")).unwrap(), data);
        assert!(run(
            &a,
            &a.join("nested/new"),
            ".solina-test.part",
            true,
            true,
            |_| Ok(())
        )
        .is_err());
        fs::remove_dir_all(dir).unwrap();
    }
    #[test]
    fn cancellation_and_links_do_not_publish_partial_file() {
        let dir = dir("fail");
        let a = dir.join("a");
        let b = dir.join("b");
        fs::create_dir(&a).unwrap();
        fs::write(a.join("file"), vec![2; 400000]).unwrap();
        std::os::unix::fs::symlink(a.join("file"), a.join("link")).unwrap();
        assert!(run(&a, &b, ".solina-test.part", false, false, |n| {
            if n > 0 {
                Err(io::ErrorKind::Interrupted.into())
            } else {
                Ok(())
            }
        })
        .is_err());
        assert!(!b.join("file").exists() && !b.join(".solina-test.part").exists());
        let result = decode(&run(&a, &b, ".solina-test.part", true, false, |_| Ok(())).unwrap());
        assert_eq!(
            result,
            (false, vec![("file".into(), OK), ("link".into(), FAILED)])
        );
        assert!(!b.join("link").exists());
        assert!(a.join("link").is_symlink());
        fs::remove_dir_all(dir).unwrap();
    }
    #[test]
    fn competing_target_not_overwritten() {
        let dir = dir("race");
        let a = dir.join("a");
        let b = dir.join("b");
        fs::create_dir(&a).unwrap();
        fs::write(a.join("file"), vec![1; 300000]).unwrap();
        let mut fired = false;
        let result = decode(
            &run(&a, &b, ".solina-test.part", true, false, |n| {
                if n > 0 && !fired {
                    fired = true;
                    fs::write(b.join("file"), b"keep")?;
                }
                Ok(())
            })
            .unwrap(),
        );
        assert!(!result.0);
        assert_eq!(fs::read(b.join("file")).unwrap(), b"keep");
        assert!(!b.join(".solina-test.part").exists());
        fs::remove_dir_all(dir).unwrap();
    }
    #[test]
    fn replaced_parent_does_not_remove_unowned_stage() {
        let dir = dir("parent-race");
        let a = dir.join("a");
        let b = dir.join("b");
        let moved = dir.join("moved");
        fs::create_dir(&a).unwrap();
        fs::write(a.join("file"), vec![2; 300000]).unwrap();
        let mut fired = false;
        let result = decode(
            &run(&a, &b, ".solina-test.part", true, false, |n| {
                if n > 0 && !fired {
                    fired = true;
                    fs::rename(&b, &moved)?;
                    fs::create_dir(&b)?;
                    fs::write(b.join(".solina-test.part"), b"unowned")?;
                    fs::write(b.join("file"), b"keep")?;
                }
                Ok(())
            })
            .unwrap(),
        );
        assert!(!result.0);
        assert!(fired);
        assert_eq!(fs::read(b.join("file")).unwrap(), b"keep");
        assert_eq!(fs::read(b.join(".solina-test.part")).unwrap(), b"unowned");
        assert!(a.join("file").is_file());
        // The moved old directory can retain its orphan staging file; do not
        // search arbitrary new locations and delete it by name.
        fs::remove_dir_all(dir).unwrap();
    }
}
