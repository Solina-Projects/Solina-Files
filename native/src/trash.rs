//! An empty expected stamp only inspects the item. Deletion requires a
//! matching snapshot, never a caller-provided arbitrary file path.
use std::fs;
use std::path::Path;

pub fn item(root: &Path, id: &str, expected: &str) -> Option<String> {
    let (time, suffix) = id.split_once('-')?;
    if time.is_empty()
        || !time.bytes().all(|c| c.is_ascii_digit())
        || suffix.len() != 8
        || !suffix.bytes().all(|c| c.is_ascii_hexdigit())
    {
        return None;
    }
    let dir = root.join("files");
    if !root.is_absolute() || dir.canonicalize().ok()? != dir {
        return None;
    }
    let path = dir.join(id);
    let meta = fs::symlink_metadata(&path).ok()?;
    if !meta.is_dir() && !meta.is_file() {
        return None;
    }
    let stamp = format!("rust:{:?}", crate::copy::stamp(&meta));
    if expected.is_empty() {
        return Some(stamp);
    }
    if expected != stamp {
        return None;
    }
    if meta.is_dir() {
        fs::remove_dir_all(path).ok()?;
    } else {
        fs::remove_file(path).ok()?;
    }
    Some(stamp)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::os::unix::fs::symlink;

    #[test]
    fn purge_checks_identity_and_never_follows_links() {
        let root = std::env::temp_dir()
            .canonicalize()
            .unwrap()
            .join(format!("solina-bin-{}", std::process::id()));
        fs::create_dir(&root).unwrap();
        let dir = root.join("files");
        fs::create_dir(&dir).unwrap();
        let id = "11-1234abcd";
        let target = dir.join(id);
        let outside = root.join("keep");
        fs::write(&outside, b"keep").unwrap();
        fs::write(&target, b"first").unwrap();
        let stamp = item(&root, id, "").unwrap();
        fs::rename(&target, root.join("old")).unwrap();
        fs::create_dir(&target).unwrap();
        symlink(&outside, target.join("link")).unwrap();
        assert!(item(&root, id, &stamp).is_none());
        assert!(item(&root, "../keep", &stamp).is_none());
        let current = item(&root, id, "").unwrap();
        assert!(item(&root, id, &current).is_some());
        assert!(!target.exists());
        assert_eq!(fs::read(&outside).unwrap(), b"keep");
        fs::remove_dir_all(root).unwrap();
    }
}
