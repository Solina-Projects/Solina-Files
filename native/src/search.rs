//! Pull-based local search. No JVM callbacks or open directory per descendant.
use crate::fsscan::*;
use std::collections::HashMap;
use std::fs::{self, ReadDir};
use std::io::ErrorKind;
use std::path::PathBuf;
use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::{LazyLock, Mutex};

// Keep breadth-first-within-a-directory ordering without letting a wide tree
// consume unbounded queued path storage. The cursor reports an error instead
// of truncating the result or replaying already delivered pages.
const MAX_PENDING_BYTES: usize = 16 * 1024 * 1024;

fn path_cost(path: &PathBuf) -> usize {
    path.capacity() + std::mem::size_of::<(PathBuf, i64)>()
}

pub struct Search {
    pub matcher: Option<crate::name_match::NameMatch>,
    pending: Vec<(PathBuf, i64)>,
    pending_bytes: usize,
    pending_budget: usize,
    current: Option<ReadDir>,
    depth: i64,
    exclude: Vec<PathBuf>,
    // depth, hidden, only files, only directories, min/max bytes, after/before ms
    options: [i64; 8],
    scanned: i32,
}

impl Search {
    pub fn new(root: String, exclude: Vec<PathBuf>, options: [i64; 8]) -> Self {
        let root = PathBuf::from(root);
        let pending_bytes = path_cost(&root);
        Self {
            pending: vec![(root, 0)],
            pending_bytes,
            pending_budget: MAX_PENDING_BYTES,
            current: None,
            depth: 0,
            exclude,
            options,
            scanned: 0,
            matcher: None,
        }
    }

    // None means failure; an empty buffer means EOF. Otherwise i32 scanned followed by rows of
    // i32 ordinal, u8 flags, i64 size, i64 mtime, u16 path length, UTF-8 path.
    pub fn page(&mut self) -> Option<Vec<u8>> {
        if self.current.is_none() && self.pending.is_empty() {
            return Some(Vec::new());
        }
        let [max_depth, hidden, files, dirs, min, max, after, before] = self.options;
        let mut out = vec![0; 4];
        for _ in 0..128 {
            let Some(rd) = &mut self.current else {
                let Some((path, depth)) = self.pending.pop() else {
                    if out.len() == 4 && self.scanned == 0 {
                        return Some(Vec::new());
                    }
                    break;
                };
                self.pending_bytes -= path_cost(&path);
                self.depth = depth;
                self.current = match fs::read_dir(path) {
                    Ok(rd) => Some(rd),
                    // A disappearing/inaccessible child is skipped as before,
                    // but failure to read the selected root cannot be “no matches”.
                    Err(e) if depth != 0 && matches!(e.kind(), ErrorKind::NotFound | ErrorKind::PermissionDenied) => None,
                    Err(_) => return None,
                };
                continue;
            };
            let entry = match rd.next() {
                Some(Ok(entry)) => entry,
                Some(Err(e)) if matches!(e.kind(), ErrorKind::NotFound | ErrorKind::PermissionDenied) => continue,
                Some(Err(_)) => return None,
                None => {
                    self.current = None;
                    continue;
                }
            };
            let dot = entry.file_name().as_encoded_bytes().starts_with(b".");
            if hidden == 0 && dot {
                continue;
            }
            let path = entry.path();
            if self.exclude.iter().any(|p| path.starts_with(p)) {
                continue;
            }
            let Ok(meta) = entry.metadata() else { continue };
            let link = meta.is_symlink();
            let meta = if link {
                fs::metadata(&path).unwrap_or(meta)
            } else {
                meta
            };
            let dir = meta.is_dir();
            if dir && !link && self.depth < max_depth {
                let queued = path.clone();
                let cost = path_cost(&queued);
                if self.pending_bytes.saturating_add(cost) > self.pending_budget {
                    return None;
                }
                self.pending_bytes += cost;
                self.pending.push((queued, self.depth + 1));
            }
            self.scanned = self.scanned.saturating_add(1);
            let size = if dir { 0 } else { meta.len() as i64 };
            let time = mtime_millis(&meta);
            if (dir && files != 0)
                || (!dir && (dirs != 0 || size < min || size > max))
                || time < after
                || time > before
            {
                continue;
            }
            // Filter after enqueuing directories: an unmatched parent can contain hits.
            let matched = self.matcher.as_ref().and_then(|matcher| {
                path.file_name()?
                    .to_str()
                    .and_then(|name| matcher.matches(name))
            });
            if matched == Some(false) {
                continue;
            }
            let text = path.to_string_lossy();
            let Ok(len) = u16::try_from(text.len()) else {
                continue;
            };
            // Bit 4 means the JVM can skip its name test for this row.
            let mut flags = if matched == Some(true) { 16 } else { 0 };
            if dir {
                flags |= FLAG_DIR;
            }
            if link {
                flags |= FLAG_SYMLINK;
            }
            if dot {
                flags |= FLAG_HIDDEN;
            }
            if readable(&meta) {
                flags |= FLAG_READABLE;
            }
            out.extend_from_slice(&self.scanned.to_le_bytes());
            out.push(flags);
            out.extend_from_slice(&size.to_le_bytes());
            out.extend_from_slice(&time.to_le_bytes());
            out.extend_from_slice(&len.to_le_bytes());
            out.extend_from_slice(text.as_bytes());
            if out.len() >= 65536 {
                break;
            }
        }
        out[..4].copy_from_slice(&self.scanned.to_le_bytes());
        Some(out)
    }
}

static NEXT: AtomicI64 = AtomicI64::new(1);
static SEARCHES: LazyLock<Mutex<HashMap<i64, Search>>> = LazyLock::new(Default::default);

pub fn open(search: Search) -> i64 {
    let id = NEXT.fetch_add(1, Ordering::Relaxed);
    SEARCHES
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .insert(id, search);
    id
}

// Kotlin owns the cursor sequentially. Never hold the registry lock during IO.
pub fn take(id: i64) -> Option<Search> {
    SEARCHES
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .remove(&id)
}

pub fn next(id: i64) -> Option<Vec<u8>> {
    let mut search = take(id)?;
    let page = search.page()?;
    if !page.is_empty() {
        SEARCHES
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .insert(id, search);
    }
    Some(page)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn cursor_is_bounded_and_can_be_closed_mid_search() {
        let path = std::env::temp_dir().join(format!("solina-pages-{}", std::process::id()));
        fs::create_dir(&path).unwrap();
        for n in 0..300 {
            fs::write(path.join(n.to_string()), b"x").unwrap();
        }
        let options = [5, 0, 0, 0, 0, 100, 0, i64::MAX];
        let id = open(Search::new(path.to_string_lossy().into(), vec![], options));
        let page = next(id).unwrap();
        let scanned = i32::from_le_bytes(page[..4].try_into().unwrap());
        assert!((1..=128).contains(&scanned));
        assert!(take(id).is_some());
        assert!(next(id).is_none());
        fs::remove_dir_all(path).unwrap();
    }

    #[test]
    fn unavailable_root_and_exhausted_path_budget_drop_cursor() {
        let path = std::env::temp_dir().join(format!("solina-search-fault-{}", std::process::id()));
        fs::create_dir(&path).unwrap();
        let options = [5, 1, 0, 0, 0, 100, 0, i64::MAX];
        let missing = open(Search::new(path.join("missing").to_string_lossy().into(), vec![], options));
        assert!(next(missing).is_none());
        assert!(take(missing).is_none());

        // Shrink the test-only budget instead of creating millions of folders.
        for n in 0..10 {
            fs::create_dir(path.join(format!("nested-directory-{n}"))).unwrap();
        }
        let mut constrained = Search::new(path.to_string_lossy().into(), vec![], options);
        constrained.pending_budget = 1;
        let id = open(constrained);
        assert!(next(id).is_none());
        assert!(take(id).is_none());
        fs::remove_dir_all(path).unwrap();
    }

    #[cfg(unix)]
    #[test]
    fn lists_symlink_without_revisiting_its_parent() {
        let path = std::env::temp_dir().join(format!("solina-cycle-{}", std::process::id()));
        fs::create_dir(&path).unwrap();
        std::os::unix::fs::symlink(&path, path.join("link")).unwrap();
        let options = [500, 0, 0, 0, 0, 100, 0, i64::MAX];
        let mut search = Search::new(path.to_string_lossy().into(), vec![], options);
        let page = search.page().unwrap();
        assert_eq!(search.scanned, 1);
        assert_ne!(page[8] & FLAG_SYMLINK, 0);
        assert!(search.page().unwrap().is_empty());
        fs::remove_dir_all(path).unwrap();
    }
}
