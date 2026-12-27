//! One local file per call. Check the synced sibling before making it visible.
use sha2::{Digest, Sha256};
use std::ffi::CString;
use std::fs::{self, Metadata, OpenOptions};
use std::io::{self, Read, Seek, Write};
use std::os::unix::ffi::OsStrExt;
use std::os::unix::fs::{MetadataExt, OpenOptionsExt};
use std::path::Path;

struct Partial<'a>(&'a Path, (u64, u64));
impl Drop for Partial<'_> {
    fn drop(&mut self) {
        // Best effort: never intentionally unlink an unrelated replacement.
        if fs::symlink_metadata(self.0).is_ok_and(|m| (m.dev(), m.ino()) == self.1) {
            let _ = fs::remove_file(self.0);
        }
    }
}

pub(crate) type Stamp = (u64, u64, u64, i64, i64, i64, i64);

pub(crate) fn stamp(m: &Metadata) -> Stamp {
    (
        m.dev(),
        m.ino(),
        m.len(),
        m.mtime(),
        m.mtime_nsec(),
        m.ctime(),
        m.ctime_nsec(),
    )
}

fn existing(path: &Path) -> io::Result<Option<Metadata>> {
    match fs::symlink_metadata(path) {
        Ok(m) if m.is_file() => Ok(Some(m)),
        Ok(_) => Err(io::ErrorKind::InvalidInput.into()),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(None),
        Err(e) => Err(e),
    }
}

fn space(dir: &Path, needed: u64) -> io::Result<()> {
    let name = CString::new(dir.as_os_str().as_bytes())?;
    let mut stat = std::mem::MaybeUninit::<libc::statvfs>::uninit();
    // SAFETY: name is NUL terminated; statvfs initializes stat on success.
    if unsafe { libc::statvfs(name.as_ptr(), stat.as_mut_ptr()) } != 0 {
        return Err(io::Error::last_os_error());
    }
    let stat = unsafe { stat.assume_init() };
    let unit = if stat.f_frsize == 0 {
        stat.f_bsize
    } else {
        stat.f_frsize
    };
    if (stat.f_bavail as u64).saturating_mul(unit as u64) < needed {
        return Err(io::Error::from_raw_os_error(libc::ENOSPC));
    }
    Ok(())
}

pub fn run(
    src: &Path,
    dst: &Path,
    tmp: &Path,
    replace: bool,
    progress: impl FnMut(i64) -> io::Result<()>,
) -> io::Result<()> {
    run_checked(src, dst, tmp, replace, None, false, progress)
}

/// Tree copy supplies the captured source and target identity. Preserve time
/// on the temporary file, not by opening the published name after commit.
pub(crate) fn run_checked(
    src: &Path,
    dst: &Path,
    tmp: &Path,
    replace: bool,
    expected: Option<(Stamp, Option<Stamp>, (u64, u64))>,
    keep_time: bool,
    mut progress: impl FnMut(i64) -> io::Result<()>,
) -> io::Result<()> {
    let parent = dst.parent().ok_or(io::ErrorKind::InvalidInput)?;
    if tmp.parent() != Some(parent) || tmp == dst {
        return Err(io::ErrorKind::InvalidInput.into());
    }
    let parent_meta = fs::metadata(parent)?;
    let parent_id = (parent_meta.dev(), parent_meta.ino());
    if !parent_meta.is_dir() {
        return Err(io::ErrorKind::InvalidInput.into());
    }
    let mut input = OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
        .open(src)?;
    let before = input.metadata()?;
    if !before.is_file() {
        return Err(io::ErrorKind::InvalidInput.into());
    }
    let old = existing(dst)?;
    if expected.is_some_and(|(source, target, directory)| {
        source != stamp(&before) || target != old.as_ref().map(stamp) || directory != parent_id
    }) {
        return Err(io::ErrorKind::InvalidData.into());
    }
    if old
        .as_ref()
        .is_some_and(|m| !replace || (m.dev(), m.ino()) == (before.dev(), before.ino()))
    {
        return Err(io::ErrorKind::AlreadyExists.into());
    }
    space(parent, before.len())?;
    let mut output = OpenOptions::new()
        .read(true)
        .write(true)
        .create_new(true)
        .mode(0o600)
        .open(tmp)?;
    let meta = output.metadata()?;
    let guard = Partial(tmp, (meta.dev(), meta.ino()));
    let mut buf = vec![0; 128 * 1024];
    let mut hash = Sha256::new();
    let mut count = 0u64;
    loop {
        let n = input.read(&mut buf)?;
        if n == 0 {
            break;
        }
        count += n as u64;
        if count > before.len() {
            return Err(io::ErrorKind::InvalidData.into());
        }
        output.write_all(&buf[..n])?;
        hash.update(&buf[..n]);
        progress(n as i64)?;
    }
    if keep_time {
        if let Ok(t) = before.modified() {
            let _ = output.set_times(std::fs::FileTimes::new().set_modified(t));
        }
    }
    output.sync_all()?;
    output.rewind()?;
    let staged = stamp(&output.metadata()?);
    let mut verify = Sha256::new();
    loop {
        progress(0)?;
        let n = output.read(&mut buf)?;
        if n == 0 {
            break;
        }
        verify.update(&buf[..n]);
    }
    let parent_now = fs::metadata(parent)?;
    if (parent_now.dev(), parent_now.ino()) != parent_id
        || count != before.len()
        || hash.finalize() != verify.finalize()
        || stamp(&fs::symlink_metadata(src)?) != stamp(&before)
        || stamp(&fs::symlink_metadata(tmp)?) != staged
        || existing(dst)?.as_ref().map(stamp) != old.as_ref().map(stamp)
    {
        return Err(io::ErrorKind::InvalidData.into());
    }
    drop(output);
    if old.is_some() {
        fs::rename(tmp, dst)?;
    } else {
        publish_new(tmp, dst)?;
    }
    std::mem::forget(guard);
    Ok(())
}

/// Publish a Kotlin-created sibling only if the destination does not exist.
/// The staged file is never removed here on failure; its owner cleans it up.
pub(crate) fn publish_sibling(tmp: &Path, dst: &Path) -> io::Result<()> {
    let a = tmp
        .parent()
        .ok_or(io::ErrorKind::InvalidInput)?
        .canonicalize()?;
    let b = dst
        .parent()
        .ok_or(io::ErrorKind::InvalidInput)?
        .canonicalize()?;
    let name = tmp
        .file_name()
        .and_then(|n| n.to_str())
        .ok_or(io::ErrorKind::InvalidInput)?;
    if a != b || !name.starts_with(".solina-") || !name.ends_with(".part") {
        return Err(io::ErrorKind::InvalidInput.into());
    }
    let from = a.join(name);
    let to = b.join(dst.file_name().ok_or(io::ErrorKind::InvalidInput)?);
    if from == to || !fs::symlink_metadata(&from)?.is_file() {
        return Err(io::ErrorKind::InvalidInput.into());
    }
    publish_new(&from, &to)
}

#[cfg(any(target_os = "linux", target_os = "android"))]
pub(crate) fn publish_new(tmp: &Path, dst: &Path) -> io::Result<()> {
    let a = CString::new(tmp.as_os_str().as_bytes())?;
    let b = CString::new(dst.as_os_str().as_bytes())?;
    // SAFETY: both path buffers live until the syscall returns. RENAME_NOREPLACE
    // refuses a competing name even if it appeared after verification.
    if unsafe {
        libc::syscall(
            libc::SYS_renameat2,
            libc::AT_FDCWD,
            a.as_ptr(),
            libc::AT_FDCWD,
            b.as_ptr(),
            1u32,
        )
    } != 0
    {
        return Err(io::Error::last_os_error());
    }
    Ok(())
}
#[cfg(not(any(target_os = "linux", target_os = "android")))]
pub(crate) fn publish_new(tmp: &Path, dst: &Path) -> io::Result<()> {
    fs::hard_link(tmp, dst)?;
    fs::remove_file(tmp)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn verify_before_publication() {
        let d = std::env::temp_dir().join(format!("solina-copy-{}", std::process::id()));
        fs::create_dir(&d).unwrap();
        let (s, t, p) = (d.join("src"), d.join("dst"), d.join("part"));
        fs::write(&s, vec![4; 300000]).unwrap();
        fs::write(&t, b"old").unwrap();
        assert_eq!(
            space(&d, u64::MAX).unwrap_err().raw_os_error(),
            Some(libc::ENOSPC)
        );
        assert!(run(&s, &t, &p, true, |n| {
            if n == 0 {
                fs::write(&p, b"bad")?;
            }
            Ok(())
        })
        .is_err());
        assert_eq!(fs::read(&t).unwrap(), b"old");
        assert!(!p.exists());
        assert!(run(&s, &t, &p, true, |_| Err(io::ErrorKind::Interrupted.into())).is_err());
        assert!(!p.exists());
        assert_eq!(fs::read(&t).unwrap(), b"old");
        run(&s, &t, &p, true, |_| Ok(())).unwrap();
        assert_eq!(fs::read(&t).unwrap(), fs::read(&s).unwrap());
        fs::remove_file(&t).unwrap();
        assert!(run(&s, &t, &p, false, |_| fs::write(&t, b"late")).is_err());
        assert_eq!(fs::read(&t).unwrap(), b"late");
        fs::remove_dir_all(d).unwrap();
    }
}
