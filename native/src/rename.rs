//! One connected group. Each triple is [original, final, temporary].
//! Return the last known location of every item even if rollback was partial.
use std::fs;
use std::io;
use std::os::unix::fs::MetadataExt;
use std::path::{Path, PathBuf};

fn identity(path: &Path) -> Option<(u64, u64)> {
    fs::symlink_metadata(path).ok().map(|m| (m.dev(), m.ino()))
}

pub fn run(
    paths: &[PathBuf],
    direct: bool,
    mut move_new: impl FnMut(&Path, &Path) -> io::Result<()>,
) -> Vec<i32> {
    let n = paths.len() / 3;
    let mut state = vec![0; n];
    if n == 0
        || paths.len() % 3 != 0
        || paths
            .iter()
            .any(|p| p.parent() != paths[0].parent() || p.file_name().is_none())
    {
        return state;
    }
    let Some(ids) = paths
        .chunks_exact(3)
        .map(|p| identity(&p[0]))
        .collect::<Option<Vec<_>>>()
    else {
        return state;
    };
    if direct && n == 1 {
        if move_new(&paths[0], &paths[1]).is_ok() {
            state[0] = 1
        }
        return state;
    }
    let mut journal: Vec<(usize, usize, usize)> = Vec::with_capacity(n * 2);
    for (from, to) in [(0usize, 2usize), (2, 1)] {
        for i in 0..n {
            let triple = &paths[i * 3..i * 3 + 3];
            if identity(&triple[from]) != Some(ids[i])
                || move_new(&triple[from], &triple[to]).is_err()
            {
                // Undo published names first, then restore parked originals.
                for (j, a, b) in journal.into_iter().rev() {
                    let p = &paths[j * 3..j * 3 + 3];
                    if state[j] == b as i32
                        && identity(&p[b]) == Some(ids[j])
                        && move_new(&p[b], &p[a]).is_ok()
                    {
                        state[j] = a as i32;
                    }
                }
                return state;
            }
            state[i] = to as i32;
            journal.push((i, from, to));
        }
    }
    state
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn late_collision_rolls_back_without_overwriting() {
        let d = std::env::temp_dir().join(format!("solina-rename-{}", std::process::id()));
        fs::create_dir(&d).unwrap();
        let paths = ["a", "b", "tmp1", "b", "a", "tmp2"].map(|p| d.join(p));
        fs::write(&paths[0], b"A").unwrap();
        fs::write(&paths[3], b"B").unwrap();
        let mut step = 0;
        let states = run(&paths, false, |a, b| {
            step += 1;
            if step == 4 {
                fs::write(b, b"late")?;
            }
            crate::copy::publish_new(a, b)
        });
        assert_eq!(states, [2, 0]);
        assert_eq!(fs::read(&paths[0]).unwrap(), b"late");
        assert_eq!(fs::read(&paths[2]).unwrap(), b"A");
        assert_eq!(fs::read(&paths[3]).unwrap(), b"B");
        fs::remove_dir_all(d).unwrap()
    }
}
