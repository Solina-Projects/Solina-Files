//! Stable local cleanup inventory for copy-based moves across provider boundaries.
//! Capture only regular files/directories. All deletion is non-recursive and
//! anchored to the captured parent directory, without following symlinks.
use crate::copy::{stamp, Stamp};
use std::collections::{HashMap, HashSet};
use std::ffi::CString;
use std::fs::{self, File, Metadata, OpenOptions};
use std::io;
use std::os::fd::{AsRawFd, FromRawFd};
use std::os::unix::fs::{MetadataExt, OpenOptionsExt};
use std::path::{Path, PathBuf};

const MAX_ROWS: usize = 50_000;
const MAX_NAMES: usize = 4 * 1024 * 1024;
const MAX_DEPTH: usize = 64;
const MAX_PACKET: usize = 16 * 1024 * 1024;
type Result<T> = io::Result<T>;
fn invalid() -> io::Error {
    io::ErrorKind::InvalidData.into()
}
fn require(ok: bool) -> Result<()> {
    if ok {
        Ok(())
    } else {
        Err(invalid())
    }
}
fn component(s: &str) -> bool {
    !s.is_empty() && s != "." && s != ".." && !s.contains(['/', '\0']) && s.len() <= 4096
}
fn relative(s: &str) -> bool {
    s.is_empty() || s.split('/').count() <= MAX_DEPTH && s.split('/').all(component)
}
fn dir(path: &Path) -> Result<File> {
    OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_DIRECTORY | libc::O_NOFOLLOW | libc::O_CLOEXEC)
        .open(path)
}
fn child(parent: &File, name: &str, directory: bool) -> Result<File> {
    require(component(name))?;
    let name = CString::new(name)?;
    // O_PATH permits metadata inspection without opening FIFOs/devices for IO.
    let flags = if directory {
        libc::O_RDONLY | libc::O_DIRECTORY
    } else {
        libc::O_PATH
    };
    let fd = unsafe {
        libc::openat(
            parent.as_raw_fd(),
            name.as_ptr(),
            flags | libc::O_NOFOLLOW | libc::O_CLOEXEC,
        )
    };
    if fd < 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(unsafe { File::from_raw_fd(fd) })
}
fn identity(m: &Metadata) -> (u64, u64) {
    (m.dev(), m.ino())
}
fn clean_root(path: &Path) -> Result<PathBuf> {
    let name = path
        .file_name()
        .and_then(|n| n.to_str())
        .ok_or_else(invalid)?;
    require(component(name))?;
    let parent = path.parent().ok_or_else(invalid)?.canonicalize()?;
    let result = parent.join(name);
    require(!fs::symlink_metadata(&result)?.file_type().is_symlink())?;
    Ok(result)
}
#[derive(Clone, Debug)]
struct Row {
    rel: String,
    directory: bool,
    stamp: Stamp,
}
impl Row {
    fn check(&self, m: &Metadata, cleaning: bool) -> Result<()> {
        require(if self.directory {
            m.is_dir()
        } else {
            m.is_file()
        })?;
        require(if self.directory && cleaning {
            identity(m) == (self.stamp.0, self.stamp.1)
        } else {
            stamp(m) == self.stamp
        })
    }
}
struct Inventory {
    root: PathBuf,
    parent: (u64, u64),
    rows: Vec<Row>,
}
impl Inventory {
    fn capture(path: &Path, active: &mut impl FnMut() -> Result<()>) -> Result<Self> {
        let root = clean_root(path)?;
        let parent = dir(root.parent().ok_or_else(invalid)?)?;
        let mut stack = vec![(String::new(), 0usize)];
        let mut rows = Vec::new();
        let mut names = 0usize;
        while let Some((rel, depth)) = stack.pop() {
            active()?;
            require(depth <= MAX_DEPTH && rows.len() < MAX_ROWS)?;
            let p = if rel.is_empty() {
                root.clone()
            } else {
                root.join(&rel)
            };
            require(p.canonicalize()? == p)?;
            let m = fs::symlink_metadata(&p)?;
            require(m.is_file() || m.is_dir())?;
            if m.is_dir() {
                let mut children = Vec::new();
                for entry in fs::read_dir(&p)? {
                    active()?;
                    let entry = entry?;
                    let name = entry.file_name().into_string().map_err(|_| invalid())?;
                    require(component(&name))?;
                    let rel = if rel.is_empty() {
                        name
                    } else {
                        format!("{rel}/{name}")
                    };
                    names = names.checked_add(rel.len()).ok_or_else(invalid)?;
                    require(
                        names <= MAX_NAMES
                            && rows.len() + stack.len() + children.len() + 1 < MAX_ROWS,
                    )?;
                    children.push((rel, depth + 1));
                }
                children.sort_unstable_by(|a, b| b.0.cmp(&a.0));
                stack.extend(children);
            }
            rows.push(Row {
                rel,
                directory: m.is_dir(),
                stamp: stamp(&m),
            });
        }
        let this = Self {
            root,
            parent: identity(&parent.metadata()?),
            rows,
        };
        this.preflight(&parent, &mut |_| active().map(|_| true))?;
        Ok(this)
    }
    fn parent(&self, path: &Path) -> Result<File> {
        require(clean_root(path)? == self.root)?;
        let f = dir(self.root.parent().ok_or_else(invalid)?)?;
        require(identity(&f.metadata()?) == self.parent)?;
        Ok(f)
    }
    fn map(&self) -> HashMap<&str, &Row> {
        self.rows.iter().map(|r| (r.rel.as_str(), r)).collect()
    }
    // Open each ancestor from the anchored FD. Verify each directory's
    // identity, including the root. No untrusted slash-containing child name.
    fn locate(
        &self,
        parent: &File,
        row: &Row,
        by_name: &HashMap<&str, &Row>,
        cleaning: bool,
    ) -> Result<(File, String)> {
        let root_name = self
            .root
            .file_name()
            .and_then(|x| x.to_str())
            .ok_or_else(invalid)?;
        if row.rel.is_empty() {
            return Ok((parent.try_clone()?, root_name.to_owned()));
        }
        let mut f = child(parent, root_name, true)?;
        by_name
            .get("")
            .ok_or_else(invalid)?
            .check(&f.metadata()?, cleaning)?;
        let mut prefix = String::new();
        let mut parts = row.rel.split('/').peekable();
        while let Some(name) = parts.next() {
            if parts.peek().is_none() {
                return Ok((f, name.to_owned()));
            }
            if !prefix.is_empty() {
                prefix.push('/');
            }
            prefix.push_str(name);
            f = child(&f, name, true)?;
            by_name
                .get(prefix.as_str())
                .ok_or_else(invalid)?
                .check(&f.metadata()?, cleaning)?;
        }
        Err(invalid())
    }
    fn preflight(
        &self,
        parent: &File,
        verify: &mut impl FnMut(&str) -> Result<bool>,
    ) -> Result<()> {
        let by_name = self.map();
        for row in &self.rows {
            require(verify(&row.rel)?)?;
            let (dir, name) = self.locate(parent, row, &by_name, false)?;
            row.check(&child(&dir, &name, false)?.metadata()?, false)?;
        }
        // A callback can have changed an earlier row. Recheck all metadata
        // without callbacks before the first unlink.
        for row in &self.rows {
            let (dir, name) = self.locate(parent, row, &by_name, false)?;
            row.check(&child(&dir, &name, false)?.metadata()?, false)?;
        }
        Ok(())
    }
    fn remove(&self, path: &Path, mut verify: impl FnMut(&str) -> Result<bool>) -> Result<()> {
        let parent = self.parent(path)?;
        self.preflight(&parent, &mut verify)?;
        let by_name = self.map();
        for row in self.rows.iter().rev() {
            require(verify(&row.rel)?)?;
            // Ensure the original external path still resolves to this parent.
            let now = dir(self.root.parent().ok_or_else(invalid)?)?;
            require(identity(&now.metadata()?) == self.parent)?;
            let (dir, name) = self.locate(&parent, row, &by_name, true)?;
            row.check(&child(&dir, &name, false)?.metadata()?, true)?;
            let c = CString::new(name)?;
            let flags = if row.directory { libc::AT_REMOVEDIR } else { 0 };
            // No recursive deletion, even if a new child appeared.
            if unsafe { libc::unlinkat(dir.as_raw_fd(), c.as_ptr(), flags) } != 0 {
                return Err(io::Error::last_os_error());
            }
        }
        Ok(())
    }
    fn packet(&self) -> Result<Vec<u8>> {
        let mut b = b"SMI1".to_vec();
        fn string(b: &mut Vec<u8>, s: &str) -> Result<()> {
            b.extend_from_slice(&u32::try_from(s.len()).map_err(|_| invalid())?.to_le_bytes());
            b.extend_from_slice(s.as_bytes());
            Ok(())
        }
        string(&mut b, self.root.to_str().ok_or_else(invalid)?)?;
        for v in [self.parent.0, self.parent.1] {
            b.extend_from_slice(&v.to_le_bytes());
        }
        b.extend_from_slice(&(self.rows.len() as u32).to_le_bytes());
        for r in &self.rows {
            string(&mut b, &r.rel)?;
            b.push(r.directory as u8);
            for v in [
                r.stamp.0,
                r.stamp.1,
                r.stamp.2,
                r.stamp.3 as u64,
                r.stamp.4 as u64,
                r.stamp.5 as u64,
                r.stamp.6 as u64,
            ] {
                b.extend_from_slice(&v.to_le_bytes());
            }
        }
        require(b.len() <= MAX_PACKET)?;
        Ok(b)
    }
    fn decode(b: &[u8]) -> Result<Self> {
        require(b.len() <= MAX_PACKET)?;
        let mut r = Reader(b);
        require(r.take(4)? == b"SMI1")?;
        let root = PathBuf::from(r.string()?);
        require(
            root.is_absolute()
                && root.file_name().is_some()
                && root.to_str().is_some_and(|s| s.len() <= 16 * 1024),
        )?;
        let parent = (r.u64()?, r.u64()?);
        let count = r.u32()? as usize;
        require((1..=MAX_ROWS).contains(&count))?;
        let mut rows = Vec::with_capacity(count);
        let mut seen = HashSet::new();
        let mut directories = HashSet::new();
        let mut names = 0usize;
        for i in 0..count {
            let rel = r.string()?.to_owned();
            names = names.checked_add(rel.len()).ok_or_else(invalid)?;
            require(names <= MAX_NAMES && relative(&rel) && (rel.is_empty() == (i == 0)))?;
            if i > 0 {
                let p = rel.rsplit_once('/').map_or("", |(p, _)| p);
                require(directories.contains(p))?;
            }
            require(seen.insert(rel.clone()))?;
            let directory = match r.take(1)?[0] {
                0 => false,
                1 => true,
                _ => return Err(invalid()),
            };
            if directory {
                directories.insert(rel.clone());
            }
            let stamp = (
                r.u64()?,
                r.u64()?,
                r.u64()?,
                r.u64()? as i64,
                r.u64()? as i64,
                r.u64()? as i64,
                r.u64()? as i64,
            );
            rows.push(Row {
                rel,
                directory,
                stamp,
            });
        }
        require(r.0.is_empty())?;
        Ok(Self { root, parent, rows })
    }
}
struct Reader<'a>(&'a [u8]);
impl<'a> Reader<'a> {
    fn take(&mut self, n: usize) -> Result<&'a [u8]> {
        let (a, b) = self.0.split_at_checked(n).ok_or_else(invalid)?;
        self.0 = b;
        Ok(a)
    }
    fn u32(&mut self) -> Result<u32> {
        Ok(u32::from_le_bytes(
            self.take(4)?.try_into().map_err(|_| invalid())?,
        ))
    }
    fn u64(&mut self) -> Result<u64> {
        Ok(u64::from_le_bytes(
            self.take(8)?.try_into().map_err(|_| invalid())?,
        ))
    }
    fn string(&mut self) -> Result<&'a str> {
        let size = self.u32()? as usize;
        std::str::from_utf8(self.take(size)?).map_err(|_| invalid())
    }
}
pub fn capture(path: &Path, mut active: impl FnMut() -> Result<()>) -> Result<Vec<u8>> {
    Inventory::capture(path, &mut active)?.packet()
}
pub fn remove(path: &Path, packet: &[u8], verify: impl FnMut(&str) -> Result<bool>) -> Result<()> {
    Inventory::decode(packet)?.remove(path, verify)
}

#[cfg(test)]
mod tests {
    use super::*;
    fn fixture(tag: &str) -> PathBuf {
        let p = std::env::temp_dir().join(format!(
            "solina-move-inventory-{}-{tag}",
            std::process::id()
        ));
        fs::create_dir(&p).unwrap();
        fs::create_dir(p.join("dir")).unwrap();
        fs::write(p.join("dir/سلام"), b"data").unwrap();
        p
    }
    #[test]
    fn roundtrip_and_verify_before_unlink() {
        let p = fixture("ok");
        let packet = capture(&p, || Ok(())).unwrap();
        assert!(remove(&p, &packet, |r| Ok(r != "dir/سلام")).is_err());
        assert!(p.join("dir/سلام").exists());
        assert!(remove(&p, &packet, |_| Ok(true)).is_ok());
        assert!(!p.exists());
    }
    #[test]
    fn replacements_and_late_files_survive() {
        let p = fixture("change");
        let packet = capture(&p, || Ok(())).unwrap();
        let f = p.join("dir/سلام");
        fs::remove_file(&f).unwrap();
        fs::write(&f, b"data").unwrap();
        assert!(remove(&p, &packet, |_| Ok(true)).is_err());
        assert!(f.exists());
        let packet = capture(&p, || Ok(())).unwrap();
        fs::write(p.join("new"), b"late").unwrap();
        assert!(remove(&p, &packet, |_| Ok(true)).is_err());
        assert!(p.join("new").exists());
        fs::remove_dir_all(p).unwrap();
    }
    #[test]
    fn callback_changes_and_invalid_packets() {
        let p = fixture("callback");
        let packet = capture(&p, || Ok(())).unwrap();
        let mut once = false;
        assert!(remove(&p, &packet, |r| {
            if !once && r == "dir/سلام" {
                once = true;
                fs::write(p.join("later"), b"x")?;
            }
            Ok(true)
        })
        .is_err());
        assert!(p.join("dir/سلام").exists());
        assert!(p.join("later").exists());
        for n in 0..packet.len() {
            assert!(Inventory::decode(&packet[..n]).is_err());
        }
        fs::remove_dir_all(p).unwrap();
    }
}
