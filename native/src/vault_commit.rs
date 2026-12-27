//! Publish encrypted vault index/key records with an intact old primary until
//! the final atomic rename. Rotation copies the authenticated previous
//! ciphertext rather than temporarily removing the primary name.
use crate::copy::{stamp, Stamp};
use sha2::{Digest, Sha256};
use std::fs::{self, Metadata, OpenOptions};
use std::io::{self, Read, Write};
use std::os::unix::fs::{MetadataExt, OpenOptionsExt};
use std::path::{Path, PathBuf};

const INDEX_MAGIC: &[u8] = b"STRAVIDX\x01";
const INDEX_LIMIT: usize = crate::vault_index::MAX_BYTES + 64;
const KEY_LIMIT: usize = 64 * 1024;
type Result<T> = io::Result<T>;
fn invalid() -> io::Error {
    io::ErrorKind::InvalidData.into()
}
fn require(b: bool) -> Result<()> {
    if b {
        Ok(())
    } else {
        Err(invalid())
    }
}
fn existing(p: &Path) -> Result<Option<Metadata>> {
    match fs::symlink_metadata(p) {
        Ok(m) if m.is_file() => Ok(Some(m)),
        Ok(_) => Err(invalid()),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(None),
        Err(e) => Err(e),
    }
}
fn unchanged(p: &Path, want: Option<Stamp>) -> Result<()> {
    require(existing(p)?.as_ref().map(stamp) == want)
}
fn read_checked(path: &Path, before: &Metadata, limit: usize) -> Result<Vec<u8>> {
    require(before.len() <= limit as u64)?;
    let mut f = OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
        .open(path)?;
    require(stamp(&f.metadata()?) == stamp(before))?;
    let mut bytes = Vec::with_capacity(before.len() as usize);
    (&mut f).take(limit as u64 + 1).read_to_end(&mut bytes)?;
    require(bytes.len() as u64 == before.len() && stamp(&f.metadata()?) == stamp(before))?;
    unchanged(path, Some(stamp(before)))?;
    Ok(bytes)
}
fn valid_index(b: &[u8]) -> bool {
    b.starts_with(INDEX_MAGIC) && b.len() >= INDEX_MAGIC.len() + 24 + 16 && b.len() <= INDEX_LIMIT
}
struct Stage {
    path: PathBuf,
    id: (u64, u64),
}
impl Stage {
    fn new(path: PathBuf, data: &[u8]) -> Result<Self> {
        let mut f = OpenOptions::new()
            .read(true)
            .write(true)
            .create_new(true)
            .mode(0o600)
            .custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC)
            .open(&path)?;
        let m = f.metadata()?;
        let stage = Self {
            path,
            id: (m.dev(), m.ino()),
        };
        f.write_all(data)?;
        f.sync_all()?;
        let meta = f.metadata()?;
        // Reread the complete ciphertext and check it before publication.
        require(read_checked(&stage.path, &meta, data.len())? == data)?;
        Ok(stage)
    }
    fn check(&self) -> Result<Stamp> {
        let m = existing(&self.path)?.ok_or_else(invalid)?;
        require((m.dev(), m.ino()) == self.id)?;
        Ok(stamp(&m))
    }
}
impl Drop for Stage {
    fn drop(&mut self) {
        if fs::symlink_metadata(&self.path).is_ok_and(|m| (m.dev(), m.ino()) == self.id) {
            let _ = fs::remove_file(&self.path);
        }
    }
}
fn token_valid(s: &str) -> bool {
    s.len() == 36
        && s.bytes().enumerate().all(|(i, b)| {
            if [8, 13, 18, 23].contains(&i) {
                b == b'-'
            } else {
                b.is_ascii_digit() || (b'a'..=b'f').contains(&b)
            }
        })
}
pub enum Outcome {
    Durable,
    Published,
}
pub fn commit(
    directory: &Path,
    kind: i32,
    bytes: &[u8],
    expected_primary: &[u8],
    token: &str,
) -> Result<Outcome> {
    require(token_valid(token))?;
    require(matches!(kind, 0 | 1))?;
    if kind == 0 {
        require(valid_index(bytes) && matches!(expected_primary.len(), 0 | 32))?;
    } else {
        require(expected_primary.is_empty() && !bytes.is_empty() && bytes.len() <= KEY_LIMIT)?;
    }
    let raw = fs::symlink_metadata(directory)?;
    require(raw.is_dir())?;
    let directory = directory.canonicalize()?;
    let parent = OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_DIRECTORY | libc::O_NOFOLLOW)
        .open(&directory)?;
    let m = parent.metadata()?;
    let id = (m.dev(), m.ino());
    require(id == (raw.dev(), raw.ino()))?;
    let verify_parent = || -> Result<()> {
        let now = fs::symlink_metadata(&directory)?;
        require(now.is_dir() && (now.dev(), now.ino()) == id)
    };
    let primary = directory.join(if kind == 0 { "index.bin" } else { "vault.json" });
    let backup = directory.join("index.bin.bak");
    let old = existing(&primary)?;
    // Reject a symlink/non-regular backup, even when it would be retained.
    let old_backup = if kind == 0 { existing(&backup)? } else { None };
    let staged = Stage::new(directory.join(format!(".solina-vault-{token}.new")), bytes)?;
    let staged_stamp = staged.check()?;
    if !expected_primary.is_empty() {
        let meta = old.as_ref().ok_or_else(invalid)?;
        let previous = read_checked(&primary, meta, INDEX_LIMIT)?;
        require(
            valid_index(&previous) && Sha256::digest(&previous).as_slice() == expected_primary,
        )?;
        let saved = Stage::new(
            directory.join(format!(".solina-vault-{token}.backup")),
            &previous,
        )?;
        let saved_stamp = saved.check()?;
        verify_parent()?;
        unchanged(&primary, old.as_ref().map(stamp))?;
        unchanged(&backup, old_backup.as_ref().map(stamp))?;
        require(saved.check()? == saved_stamp)?;
        // This replaces the backup with the previous *authenticated* primary.
        // Failure here leaves the primary at the old name.
        fs::rename(&saved.path, &backup)?;
        parent.sync_all()?;
    }
    verify_parent()?;
    unchanged(&primary, old.as_ref().map(stamp))?;
    require(staged.check()? == staged_stamp)?;
    fs::rename(&staged.path, &primary)?;
    // No failure reported after the primary rename: the caller must never
    // roll back in-memory state and remove its new blob after publication.
    Ok(if parent.sync_all().is_ok() {
        Outcome::Durable
    } else {
        Outcome::Published
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    fn dir(tag: &str) -> PathBuf {
        let d =
            std::env::temp_dir().join(format!("solina-vault-commit-{}-{tag}", std::process::id()));
        fs::create_dir(&d).unwrap();
        d
    }
    fn record(b: u8) -> Vec<u8> {
        [INDEX_MAGIC, &[b; 50]].concat()
    }
    fn token(c: char) -> String {
        format!("{c}0000000-0000-0000-0000-000000000000")
    }
    #[test]
    fn rotation_preserves_primary_and_previous() {
        let d = dir("rotate");
        let a = record(1);
        let b = record(2);
        commit(&d, 0, &a, &[], &token('1')).unwrap();
        commit(&d, 0, &b, &Sha256::digest(&a), &token('2')).unwrap();
        assert_eq!(fs::read(d.join("index.bin")).unwrap(), b);
        assert_eq!(fs::read(d.join("index.bin.bak")).unwrap(), a);
        assert!(commit(&d, 0, &record(3), &[0; 32], &token('3')).is_err());
        assert_eq!(fs::read(d.join("index.bin")).unwrap(), b);
        assert_eq!(fs::read(d.join("index.bin.bak")).unwrap(), a);
        assert_eq!(fs::read_dir(&d).unwrap().count(), 2);
        fs::remove_dir_all(d).unwrap();
    }
    #[test]
    fn restored_backup_not_rotated_and_symlinks_refused() {
        let d = dir("recover");
        let old = record(1);
        let new = record(3);
        fs::write(d.join("index.bin.bak"), &old).unwrap();
        fs::write(d.join("index.bin"), b"broken").unwrap();
        commit(&d, 0, &new, &[], &token('4')).unwrap();
        assert_eq!(fs::read(d.join("index.bin.bak")).unwrap(), old);
        assert_eq!(fs::read(d.join("index.bin")).unwrap(), new);
        fs::remove_file(d.join("index.bin.bak")).unwrap();
        std::os::unix::fs::symlink(d.join("index.bin"), d.join("index.bin.bak")).unwrap();
        assert!(commit(&d, 0, &record(4), &[], &token('5')).is_err());
        assert_eq!(fs::read(d.join("index.bin")).unwrap(), new);
        fs::remove_dir_all(d).unwrap();
    }
    #[test]
    fn exclusive_stage_never_truncates_other_file() {
        let d = dir("collision");
        let t = token('6');
        let p = d.join(format!(".solina-vault-{t}.new"));
        fs::write(&p, b"other").unwrap();
        assert!(commit(&d, 1, b"key", &[], &t).is_err());
        assert_eq!(fs::read(&p).unwrap(), b"other");
        assert!(!d.join("vault.json").exists());
        fs::remove_dir_all(d).unwrap();
    }
}

/// Publish a synced encrypted blob without replacing a competing name.
/// Only a durable blob may be referenced by a new index.
pub fn publish_blob(directory: &Path, name: &str) -> Result<Outcome> {
    require(
        name.len() == 32
            && name
                .bytes()
                .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b)),
    )?;
    let raw = fs::symlink_metadata(directory)?;
    require(raw.is_dir())?;
    let directory = directory.canonicalize()?;
    let parent = OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_DIRECTORY | libc::O_NOFOLLOW)
        .open(&directory)?;
    let m = parent.metadata()?;
    require((m.dev(), m.ino()) == (raw.dev(), raw.ino()))?;
    let part = directory.join(format!("{name}.part"));
    let target = directory.join(name);
    let meta = existing(&part)?.ok_or_else(invalid)?;
    require(meta.len() >= 80 && existing(&target)?.is_none())?;
    let mut input = OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
        .open(&part)?;
    require(stamp(&input.metadata()?) == stamp(&meta))?;
    let mut h = [0; 64];
    input.read_exact(&mut h)?;
    require(&h[..8] == b"STRAVLT1" && h[8] == 1 && (12..=24).contains(&h[9]))?;
    let mut id = [0; 16];
    for (i, p) in name.as_bytes().chunks_exact(2).enumerate() {
        let nib = |b: u8| {
            if b.is_ascii_digit() {
                b - b'0'
            } else {
                b - b'a' + 10
            }
        };
        id[i] = (nib(p[0]) << 4) | nib(p[1]);
    }
    require(h[16..32] == id)?;
    input.sync_all()?;
    unchanged(&part, Some(stamp(&meta)))?;
    let now = fs::symlink_metadata(&directory)?;
    require(now.is_dir() && (now.dev(), now.ino()) == (m.dev(), m.ino()))?;
    crate::copy::publish_new(&part, &target)?;
    Ok(if parent.sync_all().is_ok() {
        Outcome::Durable
    } else {
        Outcome::Published
    })
}

#[cfg(test)]
mod blob_tests {
    use super::*;
    #[test]
    fn blob_no_replace_and_header_binding() {
        let d = std::env::temp_dir().join(format!("solina-vault-blob-{}", std::process::id()));
        fs::create_dir(&d).unwrap();
        let name = "00000000000000000000000000000000";
        let part = d.join(format!("{name}.part"));
        let target = d.join(name);
        let mut bytes = vec![0; 80];
        bytes[..8].copy_from_slice(b"STRAVLT1");
        bytes[8] = 1;
        bytes[9] = 16;
        bytes[16] = 1;
        fs::write(&part, &bytes).unwrap();
        assert!(publish_blob(&d, name).is_err());
        bytes[16] = 0;
        fs::write(&part, &bytes).unwrap();
        fs::write(&target, b"keep").unwrap();
        assert!(publish_blob(&d, name).is_err());
        assert_eq!(fs::read(&target).unwrap(), b"keep");
        fs::remove_file(&target).unwrap();
        assert!(matches!(publish_blob(&d, name), Ok(Outcome::Durable)));
        assert_eq!(fs::read(&target).unwrap(), bytes);
        assert!(!part.exists());
        fs::remove_dir_all(d).unwrap();
    }
}
