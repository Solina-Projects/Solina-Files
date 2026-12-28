//! Read-only duplicate detection. Fingerprints only narrow the candidates.
use crate::cancellation::is_cancelled;
use sha2::{Digest, Sha256};
use std::collections::{HashMap, HashSet};
use std::fs::{self, File, Metadata, OpenOptions};
use std::io::{self, Read, Seek, SeekFrom};
use std::os::unix::fs::{MetadataExt, OpenOptionsExt};

const SAMPLE: usize = 4096;
const BLOCK: usize = 64 * 1024;

#[derive(Clone, Copy, PartialEq, Eq, Hash)]
struct Stamp {
    dev: u64,
    ino: u64,
    links: u64,
    blocks: u64,
    len: u64,
    modified: (i64, i64),
    changed: (i64, i64),
}

impl Stamp {
    fn from(m: Metadata) -> Option<Self> {
        m.is_file().then(|| Self {
            dev: m.dev(),
            ino: m.ino(),
            links: m.nlink(),
            blocks: m.blocks(),
            len: m.len(),
            modified: (m.mtime(), m.mtime_nsec()),
            changed: (m.ctime(), m.ctime_nsec()),
        })
    }
}

struct Candidate<'a> {
    path: &'a str,
    index: usize,
    stamp: Stamp,
}

impl Candidate<'_> {
    fn unchanged(&self) -> bool {
        fs::symlink_metadata(self.path).ok().and_then(Stamp::from) == Some(self.stamp)
    }

    fn open(&self) -> io::Result<File> {
        let f = OpenOptions::new()
            .read(true)
            .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
            .open(self.path)?;
        if Stamp::from(f.metadata()?) != Some(self.stamp) {
            return Err(io::Error::other("file changed"));
        }
        Ok(f)
    }

    fn digest(&self, sample: bool, buf: &mut [u8], token: i64) -> io::Result<[u8; 32]> {
        let mut f = self.open()?;
        let mut hash = Sha256::new();
        let mut left = self.stamp.len;
        if sample {
            let last = left - SAMPLE as u64;
            for offset in [0, last / 2, last] {
                f.seek(SeekFrom::Start(offset))?;
                f.read_exact(&mut buf[..SAMPLE])?;
                hash.update(&buf[..SAMPLE]);
            }
        } else {
            while left != 0 {
                if is_cancelled(token) {
                    return Err(io::ErrorKind::Interrupted.into());
                }
                let n = left.min(buf.len() as u64) as usize;
                f.read_exact(&mut buf[..n])?;
                hash.update(&buf[..n]);
                left -= n as u64;
            }
        }
        Ok(hash.finalize().into())
    }
}

// Report which input failed so an unreadable representative does not hide good peers.
fn equal(
    a: &Candidate,
    b: &Candidate,
    x: &mut [u8],
    y: &mut [u8],
    token: i64,
) -> Result<bool, usize> {
    let mut first = a.open().map_err(|_| a.index)?;
    let mut second = b.open().map_err(|_| b.index)?;
    let mut left = a.stamp.len;
    while left > 0 {
        if is_cancelled(token) {
            return Err(a.index);
        }
        let n = left.min(x.len() as u64) as usize;
        first.read_exact(&mut x[..n]).map_err(|_| a.index)?;
        second.read_exact(&mut y[..n]).map_err(|_| b.index)?;
        if x[..n] != y[..n] {
            return Ok(false);
        }
        left -= n as u64;
    }
    Ok(true)
}

// Limit reuse to one hash pass over a single size bucket. Each alias must
// independently pass the same descriptor and path checks as a fresh read.
#[derive(Default)]
struct LinkDigests {
    values: HashMap<Stamp, [u8; 32]>,
}
impl LinkDigests {
    fn fingerprint(
        &mut self,
        candidate: &Candidate,
        sample: bool,
        buf: &mut [u8],
        token: i64,
    ) -> io::Result<[u8; 32]> {
        if candidate.stamp.links <= 1 {
            return candidate.digest(sample, buf, token);
        }
        if let Some(key) = self.values.get(&candidate.stamp) {
            candidate.open()?;
            return Ok(*key);
        }
        let key = candidate.digest(sample, buf, token)?;
        if candidate.unchanged() && self.values.len() < 16384 {
            self.values.insert(candidate.stamp, key);
        }
        Ok(key)
    }
}

// -1 = unreadable or changed, 0 = unique or repeated path, positive = equivalence class.
pub fn scan(paths: &[String], token: i64) -> Option<(Vec<i32>, i64)> {
    let mut result = vec![0; paths.len()];
    let mut sizes = HashMap::<u64, Vec<Candidate>>::new();
    let mut seen = HashSet::new();
    for (index, path) in paths.iter().enumerate() {
        if is_cancelled(token) {
            return None;
        }
        // Repeated paths are not extra directory entries. Leave their output
        // slots zero so they cannot inflate missing counts or freeable bytes.
        if !seen.insert(path.as_str()) {
            continue;
        }
        if let Some(stamp) = fs::symlink_metadata(path).ok().and_then(Stamp::from) {
            sizes
                .entry(stamp.len)
                .or_default()
                .push(Candidate { path, index, stamp });
        } else {
            result[index] = -1;
        }
    }
    drop(seen);
    let mut x = vec![0; BLOCK];
    let mut y = vec![0; BLOCK];
    let mut verify = Vec::new();
    for (size, entries) in sizes {
        if entries.len() == 1 {
            // Validate readability without scanning singleton contents.
            let c = &entries[0];
            if c.open().is_err() {
                result[c.index] = -1;
            }
            if is_cancelled(token) {
                return None;
            }
            continue;
        }
        let mut groups = vec![entries];
        for sample in [true, false] {
            if sample && size < BLOCK as u64 {
                continue;
            }
            let mut next = Vec::new();
            for group in groups {
                let mut buckets = HashMap::<[u8; 32], Vec<Candidate>>::new();
                let mut links = LinkDigests::default();
                for c in group {
                    if is_cancelled(token) {
                        return None;
                    }
                    match links.fingerprint(&c, sample, &mut x, token) {
                        Ok(key) if c.unchanged() => buckets.entry(key).or_default().push(c),
                        _ => result[c.index] = -1,
                    }
                }
                next.extend(buckets.into_values().filter(|v| v.len() > 1));
            }
            groups = next;
        }
        for group in groups {
            let mut representatives: Vec<&Candidate> = Vec::new();
            'candidate: for c in &group {
                if is_cancelled(token) {
                    return None;
                }
                for rep in &representatives {
                    if result[rep.index] < 0 {
                        continue;
                    }
                    match equal(rep, c, &mut x, &mut y, token) {
                        Ok(true) => {
                            result[c.index] = result[rep.index];
                            continue 'candidate;
                        }
                        Ok(false) => {}
                        Err(i) => {
                            result[i] = -1;
                            if i == c.index {
                                continue 'candidate;
                            }
                        }
                    }
                }
                result[c.index] = (c.index + 1) as i32;
                representatives.push(c);
            }
            verify.extend(group);
        }
    }
    // A group can change while unrelated, larger groups are being read.
    // Kotlin preserves input order and keeps the first surviving name in each group.
    // Count allocated blocks only if ALL hard links would be removed.
    let mut kept = HashSet::new();
    let mut removed = HashMap::new();
    for c in verify {
        if is_cancelled(token) {
            return None;
        }
        let id = result[c.index];
        if id <= 0 {
            continue;
        }
        if !c.unchanged() {
            result[c.index] = -1;
        } else if !kept.insert(id) {
            let stamp = c.stamp;
            let record = removed
                .entry((stamp.dev, stamp.ino))
                .or_insert((0u64, stamp));
            record.0 += 1;
        }
    }
    let mut bytes = 0u64;
    for (count, stamp) in removed.into_values() {
        if count == stamp.links {
            bytes = bytes.saturating_add(stamp.blocks.saturating_mul(512));
        }
    }
    if is_cancelled(token) {
        None
    } else {
        Some((result, bytes.min(i64::MAX as u64) as i64))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::os::unix::fs::symlink;

    #[test]
    fn repeated_paths_do_not_simulate_extra_links() {
        let d = std::env::temp_dir().join(format!("solina-repeat-{}", std::process::id()));
        fs::create_dir(&d).unwrap();
        let path = |n: &str| d.join(n).to_str().unwrap().to_owned();
        let first = path("first");
        let copy = path("copy");
        let missing = path("missing");
        fs::write(&first, b"same").unwrap();
        fs::write(&copy, b"same").unwrap();
        fs::hard_link(&copy, path("outside")).unwrap();
        let paths = [
            first.clone(),
            copy.clone(),
            copy,
            first,
            missing.clone(),
            missing,
        ];
        let (ids, bytes) = scan(&paths, 0).unwrap();
        assert_eq!(ids, [1, 1, 0, 0, -1, 0]);
        assert_eq!(bytes, 0);
        fs::remove_dir_all(d).unwrap();
    }
    #[test]
    fn cached_alias_still_requires_original_file() {
        let d = std::env::temp_dir().join(format!("solina-link-cache-{}", std::process::id()));
        fs::create_dir(&d).unwrap();
        let a = d.join("a");
        let b = d.join("b");
        fs::write(&a, vec![42; BLOCK * 2]).unwrap();
        fs::hard_link(&a, &b).unwrap();
        let stamp = Stamp::from(fs::metadata(&a).unwrap()).unwrap();
        let first = Candidate {
            path: a.to_str().unwrap(),
            index: 0,
            stamp,
        };
        let alias = Candidate {
            path: b.to_str().unwrap(),
            index: 1,
            stamp,
        };
        let mut buf = vec![0; BLOCK];
        let mut cache = LinkDigests::default();
        let key = cache.fingerprint(&first, false, &mut buf, 0).unwrap();
        buf.fill(0);
        assert_eq!(cache.fingerprint(&alias, false, &mut buf, 0).unwrap(), key);
        assert!(buf.iter().all(|&b| b == 0));
        fs::remove_file(&b).unwrap();
        fs::write(&b, vec![42; BLOCK * 2]).unwrap();
        assert!(cache.fingerprint(&alias, false, &mut buf, 0).is_err());
        fs::remove_dir_all(d).unwrap();
    }
    #[test]
    fn counts_blocks_once_only_after_last_link() {
        let d = std::env::temp_dir().join(format!("solina-links-{}", std::process::id()));
        fs::create_dir(&d).unwrap();
        let paths: Vec<_> = ["keep", "copy", "alias"]
            .iter()
            .map(|n| d.join(n).to_str().unwrap().to_owned())
            .collect();
        fs::write(&paths[0], b"same").unwrap();
        fs::write(&paths[1], b"same").unwrap();
        fs::hard_link(&paths[1], &paths[2]).unwrap();
        let allocated = fs::metadata(&paths[1]).unwrap().blocks() * 512;
        assert_eq!(scan(&paths[..2], 0).unwrap().1, 0);
        assert_eq!(scan(&paths[1..], 0).unwrap().1, 0);
        assert_eq!(scan(&paths, 0).unwrap().1, allocated as i64);
        fs::remove_dir_all(d).unwrap();
    }

    #[test]
    fn sample_matches_but_full_content_differs() {
        let d = std::env::temp_dir().join(format!("solina-dups-{}", std::process::id()));
        fs::create_dir(&d).unwrap();
        let paths: Vec<_> = [
            "الف", "copy", "changed", "link", "missing", "empty", "blank",
        ]
        .iter()
        .map(|n| d.join(n).to_str().unwrap().to_owned())
        .collect();
        let mut data = vec![3; BLOCK * 3];
        fs::write(&paths[0], &data).unwrap();
        fs::write(&paths[1], &data).unwrap();
        data[BLOCK + 8] = 2;
        fs::write(&paths[2], &data).unwrap();
        symlink(&paths[0], &paths[3]).unwrap();
        fs::write(&paths[5], b"").unwrap();
        fs::write(&paths[6], b"").unwrap();
        let (ids, _) = scan(&paths, 0).unwrap();
        assert_eq!(ids, vec![1, 1, 0, -1, -1, 6, 6]);
        let candidate = |i: usize| Candidate {
            index: i,
            path: &paths[i],
            stamp: Stamp::from(fs::metadata(&paths[i]).unwrap()).unwrap(),
        };
        let mut x = vec![0; BLOCK];
        let mut y = vec![0; BLOCK];
        assert!(!equal(&candidate(0), &candidate(2), &mut x, &mut y, 0).unwrap());
        let stale = candidate(1);
        fs::rename(&paths[2], &paths[1]).unwrap();
        assert!(!stale.unchanged());
        assert!(stale.open().is_err());
        fs::remove_dir_all(d).unwrap();
    }

    #[test]
    fn cancellation_discards_results() {
        let token = 111501;
        assert!(crate::cancellation::begin(token));
        crate::cancellation::cancel(token);
        assert!(scan(&["a".into(), "b".into()], token).is_none());
        crate::cancellation::finish(token);
    }
}
