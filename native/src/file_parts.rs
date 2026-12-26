//! Streaming split and merge of regular local files. Every output is fully
//! written and synced in a private sibling directory before any publication.
//! Publishing multiple names is not a filesystem transaction: on a late
//! conflict we leave already published, complete outputs alone.
use crate::copy::{publish_new, stamp};
use std::collections::HashSet;
use std::fs::{self, DirBuilder, File, Metadata, OpenOptions};
use std::io::{self, Read, Write};
use std::os::unix::fs::{DirBuilderExt, OpenOptionsExt};
use std::path::{Path, PathBuf};

const MAX_PARTS: usize = 10_000;
const BUFFER: usize = 128 * 1024;
type Result<T> = io::Result<T>;

fn check(ok: bool) -> Result<()> {
    if ok {
        Ok(())
    } else {
        Err(io::ErrorKind::InvalidData.into())
    }
}
fn absent(path: &Path) -> Result<()> {
    match fs::symlink_metadata(path) {
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(()),
        Ok(_) => Err(io::ErrorKind::AlreadyExists.into()),
        Err(e) => Err(e),
    }
}
fn regular(path: &Path) -> Result<Metadata> {
    let m = fs::symlink_metadata(path)?;
    check(m.is_file())?;
    Ok(m)
}

struct Source {
    path: PathBuf,
    before: Metadata,
}
impl Source {
    fn new(path: &Path) -> Result<Self> {
        let before = regular(path)?;
        let path = path.canonicalize()?;
        check(stamp(&regular(&path)?) == stamp(&before))?;
        Ok(Self { path, before })
    }
    fn open(&self) -> Result<File> {
        let f = OpenOptions::new()
            .read(true)
            .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
            .open(&self.path)?;
        check(stamp(&f.metadata()?) == stamp(&self.before))?;
        Ok(f)
    }
    fn verify(&self, file: &File) -> Result<()> {
        check(stamp(&file.metadata()?) == stamp(&self.before))?;
        self.verify_path()
    }
    fn verify_path(&self) -> Result<()> {
        check(stamp(&regular(&self.path)?) == stamp(&self.before))
    }
}

struct Stage {
    dir: PathBuf,
    entries: Vec<PathBuf>,
}
impl Stage {
    fn new(parent: &Path, name: &str) -> Result<Self> {
        check(
            name.starts_with(".solina-")
                && name.ends_with(".parts")
                && Path::new(name).file_name().is_some_and(|p| p == name),
        )?;
        let dir = parent.join(name);
        DirBuilder::new().mode(0o700).create(&dir)?;
        Ok(Self {
            dir,
            entries: Vec::new(),
        })
    }
    fn create(&mut self, index: usize) -> Result<File> {
        let name = self.dir.join(index.to_string());
        let f = OpenOptions::new()
            .write(true)
            .create_new(true)
            .mode(0o600)
            .open(&name)?;
        self.entries.push(name);
        Ok(f)
    }
}
impl Drop for Stage {
    fn drop(&mut self) {
        for p in &self.entries {
            let _ = fs::remove_file(p);
        }
        let _ = fs::remove_dir(&self.dir);
    }
}

fn total(lengths: &[u64]) -> Result<u64> {
    lengths.iter().try_fold(0u64, |sum, n| {
        sum.checked_add(*n)
            .filter(|v| *v <= i64::MAX as u64)
            .ok_or_else(|| io::ErrorKind::InvalidData.into())
    })
}

fn copy_exact(
    input: &mut File,
    output: &mut File,
    mut left: u64,
    buf: &mut [u8],
    done: &mut u64,
    progress: &mut impl FnMut(i64) -> Result<()>,
) -> Result<()> {
    while left != 0 {
        progress(*done as i64)?;
        let want = left.min(buf.len() as u64) as usize;
        let n = input.read(&mut buf[..want])?;
        if n == 0 {
            return Err(io::ErrorKind::UnexpectedEof.into());
        }
        output.write_all(&buf[..n])?;
        left -= n as u64;
        *done += n as u64;
    }
    progress(*done as i64)
}

fn eof(file: &mut File) -> Result<()> {
    check(file.read(&mut [0u8; 1])? == 0)
}

pub fn run(
    inputs: &[PathBuf],
    outputs: &[PathBuf],
    lengths: &[u64],
    split: bool,
    stage_name: &str,
    mut progress: impl FnMut(i64) -> Result<()>,
) -> Result<()> {
    check((2..=MAX_PARTS).contains(&lengths.len()))?;
    check(if split {
        inputs.len() == 1 && outputs.len() == lengths.len() && lengths.iter().all(|n| *n > 0)
    } else {
        outputs.len() == 1 && inputs.len() == lengths.len()
    })?;
    let size = total(lengths)?;
    let parent = outputs[0]
        .parent()
        .ok_or(io::ErrorKind::InvalidInput)?
        .canonicalize()?;
    let mut names = HashSet::new();
    let mut targets = Vec::with_capacity(outputs.len());
    for name in outputs {
        progress(0)?;
        check(
            name.parent()
                .ok_or(io::ErrorKind::InvalidInput)?
                .canonicalize()?
                == parent,
        )?;
        let target = parent.join(name.file_name().ok_or(io::ErrorKind::InvalidInput)?);
        check(names.insert(target.clone()))?;
        absent(&target)?;
        targets.push(target);
    }
    let mut sources = Vec::with_capacity(inputs.len());
    for (i, path) in inputs.iter().enumerate() {
        progress(0)?;
        let source = Source::new(path)?;
        check(source.before.len() == if split { size } else { lengths[i] })?;
        sources.push(source);
    }

    let mut stage = Stage::new(&parent, stage_name)?;
    let mut buf = vec![0; BUFFER];
    let mut done = 0u64;
    let mut staged = Vec::with_capacity(targets.len());
    if split {
        let mut input = sources[0].open()?;
        for (i, len) in lengths.iter().enumerate() {
            let mut output = stage.create(i)?;
            copy_exact(
                &mut input,
                &mut output,
                *len,
                &mut buf,
                &mut done,
                &mut progress,
            )?;
            output.sync_all()?;
            staged.push(stamp(&output.metadata()?));
        }
        eof(&mut input)?;
        sources[0].verify(&input)?;
    } else {
        let mut output = stage.create(0)?;
        for (source, len) in sources.iter().zip(lengths) {
            let mut input = source.open()?;
            copy_exact(
                &mut input,
                &mut output,
                *len,
                &mut buf,
                &mut done,
                &mut progress,
            )?;
            eof(&mut input)?;
            source.verify(&input)?;
        }
        output.sync_all()?;
        staged.push(stamp(&output.metadata()?));
    }
    check(done == size)?;
    // Cancellation and all conflicts known at this point are checked before
    // publishing the first output. Never remove originals or final names.
    for source in &sources {
        progress(done as i64)?;
        source.verify_path()?;
    }
    for ((tmp, dst), expected) in stage.entries.iter().zip(&targets).zip(&staged) {
        progress(done as i64)?;
        absent(dst)?;
        check(stamp(&regular(tmp)?) == *expected)?;
    }
    // No cancellable callbacks after the commit point. If an external process
    // creates a target now, RENAME_NOREPLACE refuses it; previous complete
    // outputs are not removed, as they may already be used by another process.
    for ((tmp, dst), expected) in stage.entries.iter().zip(&targets).zip(&staged) {
        check(stamp(&regular(tmp)?) == *expected)?;
        publish_new(tmp, dst)?;
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    fn dir(tag: &str) -> PathBuf {
        let d = std::env::temp_dir().join(format!("solina-parts-{}-{tag}", std::process::id()));
        fs::create_dir(&d).unwrap();
        d
    }
    #[test]
    fn exact_split_and_merge() {
        let d = dir("roundtrip");
        let p = d.join("source");
        let bytes: Vec<u8> = (0..400_123).map(|i| (i % 251) as u8).collect();
        fs::write(&p, &bytes).unwrap();
        let parts = [d.join("a"), d.join("b"), d.join("c")];
        let sizes = [200_000, 200_000, 123];
        let mut last = 0;
        run(&[p.clone()], &parts, &sizes, true, ".solina-a.parts", |n| {
            assert!(n >= last);
            last = n;
            Ok(())
        })
        .unwrap();
        assert_eq!(last, 400_123);
        assert_eq!(fs::read(&parts[2]).unwrap(), &bytes[400_000..]);
        let out = d.join("merged");
        run(
            &parts,
            &[out.clone()],
            &sizes,
            false,
            ".solina-b.parts",
            |_| Ok(()),
        )
        .unwrap();
        assert_eq!(fs::read(out).unwrap(), bytes);
        assert_eq!(fs::read(p).unwrap(), bytes);
        assert_eq!(fs::read_dir(&d).unwrap().count(), 5);
        fs::remove_dir_all(d).unwrap();
    }
    #[test]
    fn cancellation_source_change_and_conflict() {
        let d = dir("failure");
        let p = d.join("source");
        let parts = [d.join("a"), d.join("b")];
        for case in 0..3 {
            fs::write(&p, vec![8; 300_000]).unwrap();
            let mut fired = false;
            let result = run(
                &[p.clone()],
                &parts,
                &[200_000, 100_000],
                true,
                ".solina-f.parts",
                |n| {
                    if n >= 128 * 1024 && !fired {
                        fired = true;
                        match case {
                            0 => return Err(io::ErrorKind::Interrupted.into()),
                            1 => fs::write(&p, b"changed")?,
                            _ => fs::write(&parts[1], b"existing")?,
                        }
                    }
                    Ok(())
                },
            );
            assert!(result.is_err());
            assert!(!parts[0].exists());
            assert!(!d.join(".solina-f.parts").exists());
            if case == 2 {
                assert_eq!(fs::read(&parts[1]).unwrap(), b"existing");
                fs::remove_file(&parts[1]).unwrap();
            } else {
                assert!(!parts[1].exists());
            }
        }
        assert!(run(
            &[p],
            &[parts[0].clone(), parts[0].clone()],
            &[1, 1],
            true,
            ".solina-x.parts",
            |_| Ok(())
        )
        .is_err());
        fs::remove_dir_all(d).unwrap();
    }
    #[test]
    fn rejects_symlink_source_and_wrong_length() {
        let d = dir("invalid");
        let p = d.join("source");
        fs::write(&p, b"1234").unwrap();
        let link = d.join("link");
        std::os::unix::fs::symlink(&p, &link).unwrap();
        let out = [d.join("a"), d.join("b")];
        assert!(run(&[link], &out, &[2, 2], true, ".solina-s.parts", |_| Ok(())).is_err());
        assert!(run(&[p], &out, &[2, 3], true, ".solina-s.parts", |_| Ok(())).is_err());
        assert!(out.iter().all(|p| !p.exists()));
        fs::remove_dir_all(d).unwrap();
    }
}
