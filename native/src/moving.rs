//! Local moves: atomic rename or verified copies followed by bounded cleanup.
//! Never discover new source entries during deletion.
use crate::copy::{self, stamp};
use std::fs::{self, File, FileTimes, Metadata};
use std::io;
use std::os::unix::fs::MetadataExt;
use std::path::{Path, PathBuf};

fn require(ok: bool) -> io::Result<()> {
    if ok {
        Ok(())
    } else {
        Err(io::ErrorKind::InvalidData.into())
    }
}
fn meta(path: &Path) -> io::Result<Metadata> {
    let m = fs::symlink_metadata(path)?;
    require(m.is_file() || m.is_dir())?;
    Ok(m)
}
fn existing(path: &Path) -> io::Result<Option<Metadata>> {
    match meta(path) {
        Ok(m) => Ok(Some(m)),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(None),
        Err(e) => Err(e),
    }
}
fn same(a: &Metadata, b: &Metadata) -> bool {
    a.dev() == b.dev() && a.ino() == b.ino()
}

struct Entry {
    src: PathBuf,
    dst: PathBuf,
    before: Metadata,
    after: Option<Metadata>,
}
impl Entry {
    fn check(&self, cleaning: bool) -> io::Result<()> {
        require(self.src.canonicalize()? == self.src && self.dst.canonicalize()? == self.dst)?;
        let a = meta(&self.src)?;
        let b = meta(&self.dst)?;
        let expected = self.after.as_ref().ok_or(io::ErrorKind::InvalidData)?;
        // Removing the children changes the source directory timestamps.
        if cleaning && self.before.is_dir() {
            require(a.is_dir() && same(&a, &self.before))?;
        } else {
            require(stamp(&a) == stamp(&self.before))?;
        }
        require(stamp(&b) == stamp(expected))
    }
}

pub fn run(
    src: &Path,
    dst: &Path,
    temp: &str,
    replace: bool,
    mut progress: impl FnMut(i64) -> io::Result<()>,
) -> io::Result<i32> {
    require(Path::new(temp).file_name() == Some(temp.as_ref()) && !temp.is_empty())?;
    let source = meta(src)?;
    let old = existing(dst)?;
    let src = src.canonicalize()?;
    let dst = dst
        .parent()
        .ok_or(io::ErrorKind::InvalidInput)?
        .canonicalize()?
        .join(dst.file_name().ok_or(io::ErrorKind::InvalidInput)?);
    require(!dst.starts_with(&src) && !src.starts_with(&dst))?;
    if let Some(m) = &old {
        require(replace && !same(m, &source) && m.is_dir() == source.is_dir())?;
    }
    progress(0)?;
    require(
        stamp(&meta(&src)?) == stamp(&source)
            && existing(&dst)?.as_ref().map(stamp) == old.as_ref().map(stamp),
    )?;
    if !(source.is_dir() && old.is_some()) {
        let result = if old.is_some() {
            fs::rename(&src, &dst)
        } else {
            copy::publish_new(&src, &dst)
        };
        match result {
            Ok(()) => return Ok(1),
            Err(e) if e.raw_os_error() == Some(libc::EXDEV) => {}
            Err(e) => return Err(e),
        }
    }

    let mut stack = vec![(src.clone(), dst.clone())];
    let mut entries = Vec::new();
    while let Some((a, b)) = stack.pop() {
        progress(0)?;
        let before = meta(&a)?;
        if before.is_dir() {
            for child in fs::read_dir(&a)? {
                let child = child?;
                stack.push((child.path(), b.join(child.file_name())));
            }
        }
        entries.push(Entry {
            src: a,
            dst: b,
            before,
            after: None,
        });
    }
    require(stamp(&meta(&src)?) == stamp(&source))?;
    for entry in &mut entries {
        progress(0)?;
        require(stamp(&meta(&entry.src)?) == stamp(&entry.before))?;
        if entry.before.is_dir() {
            match existing(&entry.dst)? {
                Some(m) => require(replace && m.is_dir())?,
                None => fs::create_dir(&entry.dst)?,
            }
            entry.after = Some(meta(&entry.dst)?);
        } else {
            copy::run(
                &entry.src,
                &entry.dst,
                &entry.dst.with_file_name(temp),
                replace,
                &mut progress,
            )?;
            let file = File::open(&entry.dst)?;
            if let Ok(t) = entry.before.modified() {
                let _ = file.set_times(FileTimes::new().set_modified(t));
            }
            let m = file.metadata()?;
            require(m.len() == entry.before.len())?;
            entry.after = Some(m);
        }
    }
    for entry in entries.iter_mut().rev().filter(|e| e.before.is_dir()) {
        let dir = File::open(&entry.dst)?;
        require(same(
            &dir.metadata()?,
            entry.after.as_ref().ok_or(io::ErrorKind::InvalidData)?,
        ))?;
        if let Ok(t) = entry.before.modified() {
            let _ = dir.set_times(FileTimes::new().set_modified(t));
        }
        entry.after = Some(dir.metadata()?);
    }
    // Reopen the published names, not the staging handles. Compare all
    // contents before cleanup, then recheck identity at each removal.
    let mut x = vec![0; 128 * 1024];
    let mut y = vec![0; 128 * 1024];
    for entry in entries.iter().filter(|e| e.before.is_file()) {
        let mut a = crate::compare::open(&entry.src)?;
        let mut b = crate::compare::open(&entry.dst)?;
        loop {
            progress(0)?;
            let n = crate::compare::block(&mut a, &mut x)?;
            let m = crate::compare::block(&mut b, &mut y)?;
            require(x[..n] == y[..m])?;
            if n == 0 {
                break;
            }
        }
    }
    // Complete a full preflight before removing even the first original.
    for entry in &entries {
        progress(0)?;
        entry.check(false)?;
    }
    for entry in entries.iter().rev() {
        progress(0)?;
        entry.check(true)?;
        if entry.before.is_dir() {
            fs::remove_dir(&entry.src)?;
        } else {
            fs::remove_file(&entry.src)?;
        }
    }
    Ok(2)
}

#[cfg(test)]
mod tests {
    use super::*;
    fn folder(base: &Path, tag: &str) -> PathBuf {
        let p = base.join(format!("solina-move-{}-{tag}", std::process::id()));
        fs::create_dir(&p).unwrap();
        p
    }
    #[test]
    fn rename_and_conflict() {
        let d = folder(&std::env::temp_dir(), "rename");
        let (a, b) = (d.join("a"), d.join("b"));
        fs::write(&a, b"source").unwrap();
        fs::write(&b, b"target").unwrap();
        assert!(run(&a, &b, "part", false, |_| Ok(())).is_err());
        assert_eq!(fs::read(&b).unwrap(), b"target");
        let original = meta(&a).unwrap();
        assert_eq!(run(&a, &b, "part", true, |_| Ok(())).unwrap(), 1);
        assert!(same(&original, &meta(&b).unwrap()));
        assert!(!a.exists());
        fs::remove_dir_all(d).unwrap();
    }
    #[test]
    fn interrupted_merge_keeps_originals() {
        for case in 0..4 {
            let d = folder(&std::env::temp_dir(), &format!("race{case}"));
            let a = folder(&d, "a");
            let b = folder(&d, "b");
            let src = a.join("file");
            let dst = b.join("file");
            fs::write(&src, b"data").unwrap();
            let mut fired = false;
            let result = run(&a, &b, "part", true, |n| {
                if !fired && dst.exists() && n == 0 {
                    fired = true;
                    match case {
                        0 => fs::write(&dst, b"lost")?,
                        1 => fs::write(&src, b"edit")?,
                        2 => fs::write(a.join("new"), b"late")?,
                        _ => return Err(io::ErrorKind::Interrupted.into()),
                    }
                }
                Ok(())
            });
            assert!(fired && result.is_err() && src.exists());
            if case == 2 {
                assert!(a.join("new").exists());
            }
            fs::remove_dir_all(d).unwrap();
        }
    }
    #[test]
    #[cfg(target_os = "linux")]
    fn cross_device_tree() {
        let base = std::env::temp_dir();
        let other = Path::new("/dev/shm");
        if !other.is_dir() || meta(&base).unwrap().dev() == meta(other).unwrap().dev() {
            return;
        }
        let a = folder(&base, "cross");
        let d = folder(other, "dest");
        let b = d.join("tree");
        fs::create_dir(a.join("empty")).unwrap();
        fs::write(a.join("مبدأ"), vec![5; 310000]).unwrap();
        let mut bytes = 0;
        assert_eq!(
            run(&a, &b, "part", false, |n| {
                bytes += n;
                Ok(())
            })
            .unwrap(),
            2
        );
        assert_eq!(bytes, 310000);
        assert!(!a.exists() && b.join("empty").is_dir());
        assert_eq!(fs::read(b.join("مبدأ")).unwrap(), vec![5; 310000]);
        fs::remove_dir_all(d).unwrap();
    }
}
