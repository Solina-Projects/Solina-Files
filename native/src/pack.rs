//! Create local archives in a private sibling, publish only on successful
//! finalization, and reject concurrent changes to the enumerated inputs.
use crate::archive_codec::{Codec, Encoder};
use crate::copy::{publish_new, stamp};
use std::collections::HashSet;
use std::fs::{self, File, Metadata, OpenOptions};
use std::io::{self, Read, Write};
use std::os::unix::fs::{MetadataExt, OpenOptionsExt};
use std::path::{Path, PathBuf};

type Progress<'a> = dyn FnMut(usize) -> io::Result<()> + 'a;

fn invalid() -> io::Error {
    io::ErrorKind::InvalidData.into()
}
fn require(value: bool) -> io::Result<()> {
    if value {
        Ok(())
    } else {
        Err(invalid())
    }
}

struct Entry {
    source: PathBuf,
    name: String,
    meta: Metadata,
}

impl Entry {
    fn check(&self) -> io::Result<()> {
        let now = fs::symlink_metadata(&self.source)?;
        require(
            now.is_dir() == self.meta.is_dir()
                && now.is_file() == self.meta.is_file()
                && stamp(&now) == stamp(&self.meta),
        )
    }
    fn open(&self) -> io::Result<File> {
        self.check()?;
        let file = OpenOptions::new()
            .read(true)
            .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
            .open(&self.source)?;
        require(file.metadata()?.is_file() && stamp(&file.metadata()?) == stamp(&self.meta))?;
        Ok(file)
    }
}

struct CheckedInput<'a, 'p> {
    file: File,
    entry: &'a Entry,
    left: u64,
    index: usize,
    progress: &'a mut Progress<'p>,
}

impl Read for CheckedInput<'_, '_> {
    fn read(&mut self, data: &mut [u8]) -> io::Result<usize> {
        // Limit individual callbacks, even when a codec requests a huge read.
        (self.progress)(self.index).map_err(|_| invalid())?;
        let take = data.len().min(65536);
        let n = self.file.read(&mut data[..take])?;
        self.left = self.left.checked_sub(n as u64).ok_or_else(invalid)?;
        if n == 0 && take != 0 {
            require(self.left == 0 && stamp(&self.file.metadata()?) == stamp(&self.entry.meta))?;
            self.entry.check()?;
        }
        Ok(n)
    }
}

fn copy_entry(
    entry: &Entry,
    index: usize,
    output: &mut impl Write,
    progress: &mut Progress,
) -> io::Result<()> {
    let mut input = entry.open()?;
    let mut buf = [0; 65536];
    let mut left = entry.meta.len();
    loop {
        progress(index)?;
        let n = input.read(&mut buf)?;
        left = left.checked_sub(n as u64).ok_or_else(invalid)?;
        if n == 0 {
            break;
        }
        output.write_all(&buf[..n])?;
    }
    require(left == 0 && stamp(&input.metadata()?) == stamp(&entry.meta))?;
    entry.check()
}

pub(crate) fn zip_time(meta: &Metadata) -> zip::DateTime {
    let seconds = meta.mtime() as libc::time_t;
    if seconds as i64 != meta.mtime() {
        return zip::DateTime::default();
    }
    let mut out: libc::tm = unsafe { std::mem::zeroed() };
    // SAFETY: localtime_r reads one time_t and initializes the supplied tm.
    if unsafe { libc::localtime_r(&seconds, &mut out) }.is_null() {
        return zip::DateTime::default();
    }
    zip::DateTime::from_date_and_time(
        (out.tm_year + 1900) as u16,
        (out.tm_mon + 1) as u8,
        out.tm_mday as u8,
        out.tm_hour as u8,
        out.tm_min as u8,
        out.tm_sec as u8,
    )
    .unwrap_or_default()
}

fn zip(
    entries: &[Entry],
    file: &mut File,
    level: usize,
    progress: &mut Progress,
) -> io::Result<()> {
    let mut output = zip::ZipWriter::new(file);
    for (i, entry) in entries.iter().enumerate() {
        progress(i)?;
        entry.check()?;
        let options = zip::write::SimpleFileOptions::default()
            .compression_method(if level == 0 {
                zip::CompressionMethod::Stored
            } else {
                zip::CompressionMethod::Deflated
            })
            .compression_level(if level == 0 {
                None
            } else {
                Some([0, 1, 3, 6, 8, 9][level])
            })
            .last_modified_time(zip_time(&entry.meta))
            .large_file(entry.meta.len() >= u32::MAX as u64);
        if entry.meta.is_dir() {
            output.add_directory(&entry.name, options)?;
        } else {
            output.start_file(&entry.name, options)?;
            copy_entry(entry, i, &mut output, progress)?;
        }
    }
    output.finish()?;
    Ok(())
}

fn tar(entries: &[Entry], output: &mut impl Write, progress: &mut Progress) -> io::Result<()> {
    let mut tar = tar::Builder::new(output);
    for (i, entry) in entries.iter().enumerate() {
        progress(i)?;
        entry.check()?;
        let mut header = tar::Header::new_gnu();
        header.set_mode(if entry.meta.is_dir() { 0o755 } else { 0o644 });
        header.set_mtime(entry.meta.mtime().max(0) as u64);
        if entry.meta.is_dir() {
            header.set_entry_type(tar::EntryType::Directory);
            header.set_size(0);
            tar.append_data(&mut header, &entry.name, io::empty())?;
        } else {
            header.set_entry_type(tar::EntryType::Regular);
            header.set_size(entry.meta.len());
            // Check every read and compare the descriptor and path at EOF.
            let mut input = CheckedInput {
                file: entry.open()?,
                entry,
                left: entry.meta.len(),
                index: i,
                progress,
            };
            tar.append_data(&mut header, &entry.name, &mut input)?;
            require(input.left == 0)?;
            entry.check()?;
        }
    }
    tar.finish()
}

struct Partial(PathBuf);
impl Drop for Partial {
    fn drop(&mut self) {
        let _ = fs::remove_file(&self.0);
    }
}

/// Format IDs: ZIP=0, TAR=1, TAR.GZ=2, TAR.XZ=3, TAR.ZST=4,
/// standalone GZIP=5, XZ=6, Zstandard=7.
pub fn create(
    manifest: Vec<(String, String)>,
    target: &Path,
    temporary_name: &str,
    format: i32,
    level: usize,
    mut progress: impl FnMut(usize) -> io::Result<()>,
) -> io::Result<()> {
    require(
        level <= 5 && (0..=7).contains(&format) && !manifest.is_empty() && manifest.len() <= 50000,
    )?;
    require(Path::new(temporary_name).file_name() == Some(temporary_name.as_ref()))?;
    let parent = target.parent().ok_or_else(invalid)?.canonicalize()?;
    let target = parent.join(target.file_name().ok_or_else(invalid)?);
    let temporary = parent.join(temporary_name);
    require(
        target != temporary
            && fs::symlink_metadata(&target).is_err_and(|e| e.kind() == io::ErrorKind::NotFound),
    )?;
    let mut entries = Vec::with_capacity(manifest.len());
    let mut names = HashSet::new();
    let mut total = 0u64;
    let mut chars = 0usize;
    for (source, name) in manifest {
        progress(usize::MAX)?;
        let normalized = name.trim_end_matches('/');
        chars += name.len();
        require(
            !normalized.is_empty()
                && name.len() <= 4096
                && chars <= 4_000_000
                && !name.contains(['\\', '\0'])
                && name.as_bytes().get(1) != Some(&b':')
                && normalized.split('/').count() <= 65
                && normalized
                    .split('/')
                    .all(|part| !matches!(part, "" | "." | ".."))
                && names.insert(normalized.to_owned()),
        )?;
        let meta = fs::symlink_metadata(&source)?;
        let source = fs::canonicalize(source)?;
        require(
            (meta.is_file() || meta.is_dir())
                && meta.is_dir() == name.ends_with('/')
                && stamp(&fs::symlink_metadata(&source)?) == stamp(&meta),
        )?;
        require(
            source != target
                && source != temporary
                && (!meta.is_dir() || !target.starts_with(&source)),
        )?;
        if meta.is_file() {
            require(meta.len() <= 4 << 30 && meta.len() <= (8u64 << 30) - total)?;
            total += meta.len();
        }
        entries.push(Entry { source, name, meta });
    }
    require(format <= 4 || (entries.len() == 1 && entries[0].meta.is_file()))?;
    // Check file-versus-directory collisions in the archive namespace.
    let files: HashSet<_> = entries
        .iter()
        .filter(|e| e.meta.is_file())
        .map(|e| e.name.as_str())
        .collect();
    for entry in &entries {
        let mut name = entry.name.trim_end_matches('/');
        while let Some((parent, _)) = name.rsplit_once('/') {
            require(!files.contains(parent))?;
            name = parent;
        }
    }
    let mut file = OpenOptions::new()
        .read(true)
        .write(true)
        .create_new(true)
        .mode(0o600)
        .open(&temporary)?;
    let _guard = Partial(temporary.clone());
    if format == 0 {
        zip(&entries, &mut file, level, &mut progress)?;
    } else {
        let codec = match format {
            1 => Codec::Plain,
            2 | 5 => Codec::Gzip,
            3 | 6 => Codec::Xz,
            4 | 7 => Codec::Zstd,
            _ => return Err(invalid()),
        };
        let mut output = Encoder::new(codec, &mut file, level)?;
        if format <= 4 {
            tar(&entries, &mut output, &mut progress)?;
        } else {
            copy_entry(&entries[0], 0, &mut output, &mut progress)?;
        }
        output.finish()?.flush()?;
    }
    file.sync_all()?;
    let written = stamp(&file.metadata()?);
    for entry in &entries {
        progress(usize::MAX)?;
        entry.check()?;
    }
    progress(entries.len())?;
    require(stamp(&fs::symlink_metadata(&temporary)?) == written)?;
    publish_new(&temporary, &target)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::unpack::{self, Event};

    fn setup(label: &str) -> PathBuf {
        let path = std::env::temp_dir().join(format!("solina-pack-{label}-{}", std::process::id()));
        fs::create_dir(&path).unwrap();
        path
    }

    #[test]
    fn native_formats_round_trip_and_truncated_streams_fail() {
        let d = setup("roundtrip");
        let s = d.join("نام.txt");
        let data: Vec<u8> = (0..180001).map(|i| (i * 13 + i / 257) as u8).collect();
        fs::write(&s, &data).unwrap();
        for (format, suffix) in [
            "zip", "tar", "tar.gz", "tar.xz", "tar.zst", "gz", "xz", "zst",
        ]
        .iter()
        .enumerate()
        {
            let archive = d.join(format!("نام.txt.{suffix}"));
            create(
                vec![(s.to_str().unwrap().into(), "نام.txt".into())],
                &archive,
                ".partial",
                format as i32,
                3,
                |_| Ok(()),
            )
            .unwrap();
            let is_tar = (1..=4).contains(&format);
            let mut bytes = Vec::new();
            let mut ends = 0;
            unpack::walk(archive.to_str().unwrap(), is_tar, true, |event| {
                match event {
                    Event::Header(name, ..) => assert_eq!(name, "نام.txt"),
                    Event::Data(b) => bytes.extend_from_slice(b),
                    Event::End => ends += 1,
                    Event::Check => {}
                }
                Some(true)
            })
            .unwrap();
            assert_eq!(bytes, data);
            assert_eq!(ends, 1);
            let file = OpenOptions::new().write(true).open(&archive).unwrap();
            file.set_len(file.metadata().unwrap().len() - if format == 1 { 1024 } else { 6 })
                .unwrap();
            assert!(unpack::walk(archive.to_str().unwrap(), is_tar, true, |_| Some(true)).is_err());
        }
        fs::remove_dir_all(d).unwrap();
    }

    #[test]
    fn source_change_and_cancellation_never_publish() {
        let d = setup("changes");
        let s = d.join("source");
        let dest = d.join("output.tar.gz");
        let manifest = vec![(s.to_str().unwrap().into(), "source".into())];
        fs::write(&s, vec![7; 250000]).unwrap();
        let mut calls = 0;
        assert!(create(manifest.clone(), &dest, ".part", 2, 3, |i| {
            if i == 0 {
                calls += 1;
            }
            if calls == 3 {
                return Err(io::ErrorKind::Interrupted.into());
            }
            Ok(())
        })
        .is_err());
        assert!(!dest.exists() && !d.join(".part").exists());
        let mut reads = 0;
        assert!(create(manifest, &dest, ".part", 2, 3, |i| {
            if i == 0 {
                reads += 1;
            }
            if reads == 3 {
                fs::write(&s, b"changed")?;
            }
            Ok(())
        })
        .is_err());
        assert!(!dest.exists() && !d.join(".part").exists());
        fs::remove_dir_all(d).unwrap();
    }
}
