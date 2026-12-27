//! Durable queue records in the application's private no-backup directory.
//! Only a complete, synced record may replace the previous checkpoint.
use std::fs::{self, File, OpenOptions};
use std::io::{self, Write};
use std::os::unix::fs::OpenOptionsExt;
use std::path::Path;

pub fn save(path: &Path, data: &[u8]) -> io::Result<()> {
    use std::sync::atomic::{AtomicU64, Ordering};
    static NEXT: AtomicU64 = AtomicU64::new(0);
    if data.is_empty() || data.len() > 32 * 1024 * 1024 {
        return Err(io::ErrorKind::InvalidInput.into());
    }
    let parent = path.parent().ok_or(io::ErrorKind::InvalidInput)?;
    let mut name = path.as_os_str().to_os_string();
    name.push(format!(
        ".{}-{}.tmp",
        std::process::id(),
        NEXT.fetch_add(1, Ordering::Relaxed)
    ));
    let temp = std::path::PathBuf::from(name);
    // Exclusive create: never truncate or unlink a stale/unowned temp.
    let mut f = OpenOptions::new()
        .create_new(true)
        .write(true)
        .mode(0o600)
        .custom_flags(libc::O_NOFOLLOW)
        .open(&temp)?;
    let result = (|| {
        f.write_all(data)?;
        f.sync_all()?;
        drop(f);
        fs::rename(&temp, path)?;
        File::open(parent)?.sync_all()
    })();
    if result.is_err() {
        let _ = fs::remove_file(temp);
    }
    result
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn updates_only_the_selected_checkpoint() {
        let dir = std::env::temp_dir().join(format!("solina-queue-{}", std::process::id()));
        fs::create_dir(&dir).unwrap();
        let path = dir.join("1.job");
        save(&path, b"first").unwrap();
        save(&dir.join("1.cursor"), b"1").unwrap();
        save(&dir.join("1.cursor"), b"2").unwrap();
        assert_eq!(fs::read(path).unwrap(), b"first");
        assert_eq!(fs::read(dir.join("1.cursor")).unwrap(), b"2");
        assert_eq!(fs::read_dir(&dir).unwrap().count(), 2);
        fs::remove_dir_all(dir).unwrap();
    }
}
