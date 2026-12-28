//! Fast directory listing and folder statistics.
//!
//! `list_dir` reads one directory and packs every entry into a single
//! byte buffer so the JVM side needs one JNI call instead of several
//! `java.io.File` syscalls per child. `dir_stats` walks a tree without
//! following symlinks and can be cancelled from another thread.

use std::collections::HashMap;
use std::fs;
use std::io;
use std::path::Path;
use crate::cancellation::is_cancelled;

pub const FLAG_DIR: u8 = 1;
pub const FLAG_SYMLINK: u8 = 2;
pub const FLAG_HIDDEN: u8 = 4;
pub const FLAG_READABLE: u8 = 8;

pub(crate) fn mtime_millis(meta: &fs::Metadata) -> i64 {
    meta.modified()
        .ok()
        .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

/// Layout (little endian):
/// `u32 count`, then per entry
/// `u8 flags, i64 size, i64 mtime_ms, u16 name_len, name bytes (UTF-8)`.
/// A symlink reports the metadata of its target when that resolves (so a
/// link to a folder is a folder, like `java.io.File`), otherwise the link
/// itself. Entries whose name is longer than `u16::MAX` bytes are skipped.
pub fn list_dir(path: &str) -> io::Result<Vec<u8>> {
    list_entries(path, 0)
}

/// Analysis must distinguish an empty directory from a failed enumeration.
pub fn list_entries(path: &str, token: i64) -> io::Result<Vec<u8>> {
    collect_entries(path, token, None)
}

pub fn analysis_candidates(path: &str, token: i64, hidden: bool, query: &str) -> io::Result<Vec<u8>> {
    collect_entries(path, token, Some((hidden, query)))
}

// The Arabic blocks and join controls have no case mappings. Other
// non-ASCII characters must be compared by Android: e.g. dotless i can
// match ASCII I. A deferred candidate must never become a false negative.
fn supported(c: char) -> bool {
    c.is_ascii() || matches!(c as u32, 0x0600..=0x06ff | 0x0750..=0x077f |
        0x08a0..=0x08ff | 0x200c | 0x200d)
}

struct NameFilter {
    pattern: Vec<u8>,
    prefix: Vec<usize>,
}

impl NameFilter {
    // Precompute failure links once per directory. The byte search is
    // equivalent to literal matching for these complete UTF-8 strings.
    fn new(query: &str) -> Option<Self> {
        if query.is_empty() || query.len() > 1024 || !query.chars().all(supported) {
            return None;
        }
        let pattern = query.as_bytes().to_ascii_lowercase();
        let mut prefix = vec![0; pattern.len()];
        let mut matched = 0;
        for i in 1..pattern.len() {
            while matched > 0 && pattern[matched] != pattern[i] {
                matched = prefix[matched - 1];
            }
            if pattern[matched] == pattern[i] {
                matched += 1;
            }
            prefix[i] = matched;
        }
        Some(Self { pattern, prefix })
    }

    fn accepts(&self, name: &str) -> bool {
        if !name.is_ascii() && !name.chars().all(supported) {
            return true;
        }
        let mut matched = 0;
        for byte in name.bytes() {
            let folded = byte.to_ascii_lowercase();
            while matched > 0 && self.pattern[matched] != folded {
                matched = self.prefix[matched - 1];
            }
            if self.pattern[matched] == folded {
                matched += 1;
                if matched == self.pattern.len() {
                    return true;
                }
            }
        }
        false
    }
}

fn collect_entries(path: &str, token: i64, filter: Option<(bool, &str)>) -> io::Result<Vec<u8>> {
    let mut out: Vec<u8> = Vec::with_capacity(4096);
    out.extend_from_slice(&0u32.to_le_bytes());
    let mut count: u32 = 0;
    let matcher = filter.and_then(|(_, query)| NameFilter::new(query));
    let mut empty = true;
    for (visited, entry) in fs::read_dir(path)?.enumerate() {
        empty = false;
        if token != 0 && visited % 128 == 0 && is_cancelled(token) {
            return Err(io::ErrorKind::Interrupted.into());
        }
        let entry = match entry {
            Ok(e) => e,
            Err(e) if token != 0 => return Err(e),
            Err(_) => continue,
        };
        let name_os = entry.file_name();
        // Java's File.listFiles() also exposes undecodable Unix names through
        // replacement characters. Do not silently drop those directory rows.
        let name = name_os.to_string_lossy();
        if matches!(filter, Some((false, _))) && name.starts_with('.') {
            continue;
        }
        if name.len() > u16::MAX as usize {
            continue;
        }
        let link_meta = match entry.metadata() {
            Ok(m) => m,
            Err(e) if token != 0 => return Err(e),
            Err(_) => continue,
        };
        let is_symlink = link_meta.file_type().is_symlink();
        if filter.is_some() {
            // Skip symbolic links before following their targets for metadata.
            if is_symlink || (!link_meta.is_dir() && matcher.as_ref().is_some_and(|m| !m.accepts(&name))) {
                continue;
            }
        }
        let meta = if is_symlink {
            fs::metadata(entry.path()).unwrap_or_else(|_| link_meta.clone())
        } else {
            link_meta
        };
        let mut flags = 0u8;
        if meta.is_dir() {
            flags |= FLAG_DIR;
        }
        if is_symlink {
            flags |= FLAG_SYMLINK;
        }
        if name.starts_with('.') {
            flags |= FLAG_HIDDEN;
        }
        if readable(&meta) {
            flags |= FLAG_READABLE;
        }
        let size = if meta.is_dir() { 0 } else { meta.len() as i64 };
        out.push(flags);
        out.extend_from_slice(&size.to_le_bytes());
        out.extend_from_slice(&mtime_millis(&meta).to_le_bytes());
        out.extend_from_slice(&(name.len() as u16).to_le_bytes());
        out.extend_from_slice(name.as_bytes());
        count += 1;
    }
    out[0..4].copy_from_slice(&count.to_le_bytes());
    if filter.is_some() {
        if is_cancelled(token) { return Err(io::ErrorKind::Interrupted.into()); }
        out.push(empty as u8);
    }
    Ok(out)
}

#[cfg(unix)]
pub(crate) fn readable(meta: &fs::Metadata) -> bool {
    use std::os::unix::fs::MetadataExt;
    // Approximation from mode bits; the app only uses it to dim rows.
    meta.mode() & 0o444 != 0
}

#[cfg(not(unix))]
pub(crate) fn readable(_meta: &fs::Metadata) -> bool {
    true
}

#[derive(Debug, Default, PartialEq, Eq)]
pub struct Stats {
    pub bytes: i64,
    pub files: i64,
    pub dirs: i64,
}

/// Sum regular files below `root` without following symlinks.
/// Returns `Ok(None)` when cancelled.
pub fn dir_stats(root: &str, token: i64) -> io::Result<Option<Stats>> {
    let mut stats = Stats::default();
    // Bound queued path storage, independent of the width of the directory.
    const MAX_PENDING_BYTES: usize = 2 * 1024 * 1024;
    let mut stack = vec![Path::new(root).to_path_buf()];
    let cost = |path: &std::path::PathBuf| path.capacity() + std::mem::size_of::<std::path::PathBuf>();
    let mut pending = cost(&stack[0]);
    let mut seen: u64 = 0;
    let result = (|| {
        while let Some(dir) = stack.pop() {
            pending -= cost(&dir);
            if is_cancelled(token) {
                return Ok(None);
            }
            let rd = match fs::read_dir(&dir) {
                Ok(rd) => rd,
                Err(e) if dir.as_path() == Path::new(root) => return Err(e),
                Err(_) => continue,
            };
            for entry in rd {
                let entry = match entry {
                    Ok(e) => e,
                    Err(_) => continue,
                };
                seen += 1;
                if seen % 256 == 0 && is_cancelled(token) {
                    return Ok(None);
                }
                let ft = match entry.file_type() {
                    Ok(t) => t,
                    Err(_) => continue,
                };
                if ft.is_symlink() {
                    continue;
                }
                if ft.is_dir() {
                    stats.dirs += 1;
                    let child = entry.path();
                    pending += cost(&child);
                    if pending > MAX_PENDING_BYTES {
                        return Err(io::Error::other("scan path budget exceeded"));
                    }
                    stack.push(child);
                } else if ft.is_file() {
                    stats.files += 1;
                    if let Ok(m) = entry.metadata() {
                        stats.bytes += m.len() as i64;
                    }
                }
            }
        }
        Ok((!is_cancelled(token)).then_some(()))
    })();
    match result {
        Ok(Some(())) => Ok(Some(stats)),
        Ok(None) => Ok(None),
        Err(e) => Err(e),
    }
}


/// The explorer has already listed the parent. Open only the requested
/// children, so streaming N batches never enumerates the parent N times.
pub fn dir_stats_children(
    root: &str,
    child_names: &[String],
    token: i64,
) -> io::Result<Option<HashMap<String, Stats>>> {
    let mut stats = HashMap::new();
    for name in child_names {
        if is_cancelled(token) {
            return Ok(None);
        }
        if name.is_empty() || name == "." || name == ".." || name.contains('/') {
            return Err(io::Error::from(io::ErrorKind::InvalidInput));
        }
        let path = Path::new(root).join(name);
        match dir_stats(path.to_str().ok_or(io::ErrorKind::InvalidInput)?, token) {
            Ok(Some(value)) => { stats.insert(name.clone(), value); }
            Ok(None) => return Ok(None),
            Err(_) => continue, // Retry only this child on the JVM.
        }
    }
    Ok(Some(stats))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::cancellation::{begin, cancel, finish};
    use std::io::Write;

    fn tmp(name: &str) -> std::path::PathBuf {
        let p = std::env::temp_dir().join(format!("solina_fsscan_{}_{}", name, std::process::id()));
        let _ = fs::remove_dir_all(&p);
        fs::create_dir_all(&p).unwrap();
        p
    }

    fn decode(buf: &[u8]) -> Vec<(u8, i64, String)> {
        let n = u32::from_le_bytes(buf[0..4].try_into().unwrap()) as usize;
        let mut pos = 4;
        let mut v = Vec::new();
        for _ in 0..n {
            let flags = buf[pos];
            let size = i64::from_le_bytes(buf[pos + 1..pos + 9].try_into().unwrap());
            let len = u16::from_le_bytes(buf[pos + 17..pos + 19].try_into().unwrap()) as usize;
            let name = String::from_utf8(buf[pos + 19..pos + 19 + len].to_vec()).unwrap();
            pos += 19 + len;
            v.push((flags, size, name));
        }
        assert_eq!(pos, buf.len());
        v.sort_by(|a, b| a.2.cmp(&b.2));
        v
    }

    #[test]
    fn analysis_distinguishes_empty_hidden_and_cancelled() {
        let d = tmp("analysis");
        let p = d.to_str().unwrap();
        assert_eq!(list_entries(p, 13203).unwrap().len(), 4);
        fs::write(d.join(".hidden"), b"x").unwrap();
        assert!(list_entries(p, 13203).unwrap().len() > 4);
        assert!(begin(13203));
        cancel(13203);
        assert_eq!(list_entries(p, 13203).unwrap_err().kind(), io::ErrorKind::Interrupted);
        finish(13203);
        fs::remove_dir_all(&d).unwrap();
        assert!(list_entries(p, 13203).is_err());
    }

    #[test]
    fn lists_files_dirs_and_hidden() {
        let d = tmp("list");
        fs::create_dir(d.join("sub")).unwrap();
        fs::File::create(d.join("a.txt")).unwrap().write_all(b"hello").unwrap();
        fs::File::create(d.join(".hid")).unwrap();
        let got = decode(&list_dir(d.to_str().unwrap()).unwrap());
        assert_eq!(got.len(), 3);
        let hid = got.iter().find(|e| e.2 == ".hid").unwrap();
        assert_ne!(hid.0 & FLAG_HIDDEN, 0);
        let a = got.iter().find(|e| e.2 == "a.txt").unwrap();
        assert_eq!(a.1, 5);
        assert_eq!(a.0 & FLAG_DIR, 0);
        let s = got.iter().find(|e| e.2 == "sub").unwrap();
        assert_ne!(s.0 & FLAG_DIR, 0);
        let _ = fs::remove_dir_all(&d);
    }

    #[test]
    fn unicode_names_round_trip() {
        let d = tmp("uni");
        fs::File::create(d.join("فایل ۱.txt")).unwrap();
        let got = decode(&list_dir(d.to_str().unwrap()).unwrap());
        assert_eq!(got[0].2, "فایل ۱.txt");
        let _ = fs::remove_dir_all(&d);
    }

    #[cfg(unix)]
    #[test]
    fn invalid_utf8_names_are_not_silently_dropped() {
        use std::os::unix::ffi::OsStrExt;
        let d = tmp("invalid-utf8");
        let raw_name = std::ffi::OsStr::from_bytes(b"bad-\xff-name");
        fs::File::create(d.join(raw_name)).unwrap();
        let got = decode(&list_dir(d.to_str().unwrap()).unwrap());
        assert_eq!(got.len(), 1);
        assert!(got[0].2.contains('�'));
        let _ = fs::remove_dir_all(&d);
    }

    #[test]
    fn missing_dir_is_error() {
        assert!(list_dir("/definitely/not/here").is_err());
        assert!(dir_stats("/definitely/not/here", 0).is_err());
    }

    #[cfg(unix)]
    #[test]
    fn stats_skip_symlinks_and_count() {
        let d = tmp("stats");
        fs::create_dir_all(d.join("x/y")).unwrap();
        fs::File::create(d.join("x/y/f1")).unwrap().write_all(&[0u8; 10]).unwrap();
        fs::File::create(d.join("f2")).unwrap().write_all(&[0u8; 5]).unwrap();
        std::os::unix::fs::symlink(d.join("x"), d.join("loop")).unwrap();
        let s = dir_stats(d.to_str().unwrap(), 0).unwrap().unwrap();
        assert_eq!(s, Stats { bytes: 15, files: 2, dirs: 2 });
        let _ = fs::remove_dir_all(&d);
    }

    #[test]
    fn pre_cancelled_empty_and_small_walks_stop_and_release_tokens() {
        let d = tmp("small_cancel");
        let root = d.to_str().unwrap();
        assert!(begin(901));
        cancel(901);
        assert_eq!(dir_stats(root, 901).unwrap(), None);
        finish(901);
        fs::write(d.join("one"), b"a").unwrap();
        assert_eq!(dir_stats(root, 901).unwrap().unwrap().bytes, 1);
        assert!(begin(902));
        cancel(902);
        assert_eq!(dir_stats(root, 902).unwrap(), None);
        finish(902);
        fs::create_dir(d.join("child")).unwrap();
        let names = [String::from("child")];
        assert!(begin(903));
        cancel(903);
        assert_eq!(dir_stats_children(root, &names, 903).unwrap(), None);
        finish(903);
        assert!(dir_stats_children(root, &names, 903).unwrap().unwrap().contains_key("child"));
        fs::remove_dir_all(d).unwrap();
    }

    #[test]
    fn cancelled_walk_returns_none() {
        let d = tmp("cancel");
        for i in 0..600 {
            fs::File::create(d.join(format!("f{i}"))).unwrap();
        }
        assert!(begin(777));
        cancel(777);
        assert_eq!(dir_stats(d.to_str().unwrap(), 777).unwrap(), None);
        finish(777);
        // The token is cleared afterwards, so the same token works again.
        assert!(dir_stats(d.to_str().unwrap(), 777).unwrap().is_some());
        let _ = fs::remove_dir_all(&d);
    }

    #[test]
    fn batch_rejects_non_children_and_preserves_partial_results() {
        let d = tmp("partial");
        let root = d.to_str().unwrap();
        fs::create_dir(d.join("ok")).unwrap();
        for bad in ["", ".", "..", "/tmp", "a/b"] {
            assert!(dir_stats_children(root, &[bad.into()], 0).is_err());
        }
        let got = dir_stats_children(root, &["ok".into(), "gone".into()], 0).unwrap().unwrap();
        assert_eq!(got.len(), 1);
        assert_eq!(got["ok"].bytes, 0);
        fs::remove_dir_all(d).unwrap();
    }

    #[test]
    fn batch_stats_walks_children_once_and_keeps_them_separate() {
        let d = tmp("batch");
        fs::create_dir_all(d.join("a/nested")).unwrap();
        fs::create_dir_all(d.join("b")).unwrap();
        fs::File::create(d.join("a/one")).unwrap().write_all(&[0u8; 10]).unwrap();
        fs::File::create(d.join("a/nested/two")).unwrap().write_all(&[0u8; 5]).unwrap();
        fs::File::create(d.join("b/three")).unwrap().write_all(&[0u8; 7]).unwrap();

        let names = vec!["a".to_string(), "b".to_string()];
        let got = dir_stats_children(d.to_str().unwrap(), &names, 0).unwrap().unwrap();
        assert_eq!(got.get("a").unwrap().bytes, 15);
        assert_eq!(got.get("a").unwrap().files, 2);
        assert_eq!(got.get("a").unwrap().dirs, 1);
        assert_eq!(got.get("b").unwrap().bytes, 7);
        assert_eq!(got.get("b").unwrap().files, 1);
        assert_eq!(got.get("b").unwrap().dirs, 0);
        let _ = fs::remove_dir_all(&d);
    }

}

#[cfg(test)]
mod analysis_tests {
    use super::*;
    #[test]
    fn mixed_names_and_join_controls() {
        let filter = NameFilter::new("گزارش‌سال۱۴۰۵.PdF").unwrap();
        assert!(filter.accepts("پیوست-گزارش‌سال۱۴۰۵.pdf"));
        assert!(!filter.accepts("گزارشسال۱۴۰۵.pdf"));
        assert!(!filter.accepts("گزارش‌سال1405.pdf"));
        assert!(!NameFilter::new("ی").unwrap().accepts("ي"));
        assert!(!NameFilter::new("ک").unwrap().accepts("ك"));
        assert!(NameFilter::new("كتاب").unwrap().accepts("الكتاب"));
        assert!(!NameFilter::new("txt").unwrap().accepts("سلام"));
    }

    #[test]
    fn unknown_case_rules_are_deferred() {
        for query in ["", "ı", "Σ", "😀", "K"] {
            assert!(NameFilter::new(query).is_none());
        }
        let filter = NameFilter::new("I").unwrap();
        for name in ["ı", "İ", "😀", "é"] {
            assert!(filter.accepts(name));
        }
        assert!(NameFilter::new(&"a".repeat(1025)).is_none());
    }

    #[test]
    fn overlapping_prefixes_match_reference() {
        for query in ["aabaa", "سسل", "سAسaب", "۱۲", "ABC", "آ"] {
            let matcher = NameFilter::new(query).unwrap();
            for name in ["", "aaaabaa", "سسسسل", "سaسAسا", "سAسaسAسaب", "۱۲۳", "aBc", "آب"] {
                assert_eq!(matcher.accepts(name), name.to_ascii_lowercase().contains(&query.to_ascii_lowercase()));
            }
        }
    }

    #[test]
    fn filtered_rows_do_not_make_a_directory_empty() {
        let d = std::env::temp_dir().join(format!("solina-analysis-{}", std::process::id()));
        fs::create_dir(&d).unwrap();
        let path = d.to_str().unwrap();
        let scan = |hidden| analysis_candidates(path, 0, hidden, "txt").unwrap();
        assert_eq!(scan(false), [0,0,0,0,1]);
        fs::write(d.join(".secret.txt"), b"x").unwrap();
        fs::write(d.join("skip.jpg"), b"x").unwrap();
        std::os::unix::fs::symlink(d.join("missing"), d.join("link.txt")).unwrap();
        assert_eq!(scan(false), [0,0,0,0,0]);
        assert_eq!(scan(true)[..4], 1u32.to_le_bytes());
        fs::create_dir(d.join("unmatched")).unwrap();
        fs::write(d.join("file.TXT"), b"x").unwrap();
        assert_eq!(scan(false)[..4], 2u32.to_le_bytes());
        assert_eq!(list_entries(path,0).unwrap()[..4], 5u32.to_le_bytes());
        fs::remove_dir_all(d).unwrap();
    }
}
