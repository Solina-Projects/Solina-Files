//! Bounded 7z metadata and streaming decoding. The JNI sink owns the output
//! policy. Before extraction, verify every decoded block (including solid
//! streams and their checksums) without writing anything.
use crate::copy::stamp;
use crate::unpack::Event;
use sevenz_rust2::{ArchiveReader, Error, Password};
use std::fs::File;
use std::io::{self, Read, Seek};

const MAX_ENTRIES: usize = 50_000;
const MAX_FILE: u64 = 4 << 30;
const MAX_TOTAL: u64 = 8 << 30;
const MEMORY_KIB: usize = 64 * 1024;

fn invalid() -> Error {
    io::Error::from(io::ErrorKind::InvalidData).into()
}

fn permitted(entry: &sevenz_rust2::ArchiveEntry) -> bool {
    let attributes = entry.windows_attributes;
    let mode = (attributes >> 16) & 0o170000;
    !entry.is_anti_item
        && (!entry.has_windows_attributes
            || (attributes & 0x400 == 0 && matches!(mode, 0 | 0o100000 | 0o040000)))
}

fn validate(reader: &ArchiveReader<&mut File>, decode: bool) -> Result<(), Error> {
    let archive = reader.archive();
    if archive.files.len() > MAX_ENTRIES {
        return Err(invalid());
    }
    let mut total = 0u64;
    let mut names = 0usize;
    let mut seen = std::collections::HashSet::new();
    for entry in &archive.files {
        names = names.saturating_add(entry.name.len());
        let path = entry.name.replace('\\', "/");
        let clean = path
            .split('/')
            .filter(|s| !s.is_empty() && *s != ".")
            .collect::<Vec<_>>()
            .join("/");
        if path.starts_with('/')
            || path.as_bytes().get(1) == Some(&b':')
            || path.contains('\0')
            || path.split('/').any(|s| s == "..")
            || path.matches('/').count() > 64
            || (clean.is_empty() && !entry.is_directory)
            || (!clean.is_empty() && !seen.insert(clean))
        {
            return Err(invalid());
        }
        if !permitted(entry)
            || names > 4_000_000
            || entry.name.len() > 4096
            || (entry.is_directory && entry.size != 0)
        {
            return Err(invalid());
        }
        if decode {
            total = total.checked_add(entry.size).ok_or_else(invalid)?;
            if entry.size > MAX_FILE || total > MAX_TOTAL {
                return Err(Error::TotalSizeLimitExceeded {
                    max: MAX_TOTAL,
                    actual: total,
                });
            }
        }
    }
    Ok(())
}

fn stream(
    input: &mut dyn Read,
    size: u64,
    buf: &mut [u8],
    mut consume: impl FnMut(&[u8]) -> Option<bool>,
) -> Result<(), Error> {
    let mut left = size;
    loop {
        let n = input.read(buf)?;
        if n == 0 {
            break;
        }
        left = left.checked_sub(n as u64).ok_or_else(invalid)?;
        consume(&buf[..n]).ok_or_else(invalid)?;
    }
    if left != 0 {
        return Err(invalid());
    }
    Ok(())
}

fn millis(entry: &sevenz_rust2::ArchiveEntry) -> i64 {
    if !entry.has_last_modified_date {
        0
    } else {
        ((u64::from(entry.last_modified_date) / 10_000) as i64 - 11_644_473_600_000).max(0)
    }
}

/// 1 success; 0 unsupported codec before any output; -1 invalid; -2 password
/// needed; -3 password or encrypted-data corruption; -4 configured limit.
pub fn walk(
    path: &str,
    password: Option<&str>,
    mode: i32,
    mut sink: impl FnMut(Event<'_>) -> Option<bool>,
) -> i32 {
    if !(0..=2).contains(&mode) {
        return -1;
    }
    let mut delivered = false;
    let mut encrypted = false;
    let result = (|| -> Result<(), Error> {
        let mut file = File::open(path)?;
        let before = stamp(&file.metadata()?);
        let pw = || Password::new(password.unwrap_or_default());
        let mut reader = ArchiveReader::new_with_memory_limit(&mut file, pw(), MEMORY_KIB)?;
        reader.set_thread_count(1);
        validate(&reader, mode != 0)?;
        encrypted =
            (0..reader.archive().files.len()).any(|i| reader.archive().is_file_encrypted(i));
        if mode == 0 {
            for (i, entry) in reader.archive().files.iter().enumerate() {
                delivered = true;
                let flags = i32::from(entry.is_directory)
                    | (i32::from(reader.archive().is_file_encrypted(i)) << 1);
                sink(Event::Header(
                    &entry.name,
                    i64::try_from(entry.size).map_err(|_| invalid())?,
                    -1,
                    millis(entry),
                    flags,
                ))
                .ok_or_else(invalid)?;
            }
        } else {
            if encrypted && password.is_none_or(str::is_empty) {
                return Err(Error::PasswordRequired);
            }
            let mut buffer = vec![0; 65536];
            if mode == 1 {
                reader.for_each_entries(|entry, input| {
                    sink(Event::Check).ok_or_else(invalid)?;
                    stream(input, entry.size, &mut buffer, |_| sink(Event::Check))?;
                    Ok(true)
                })?;
                drop(reader);
                if stamp(&file.metadata()?) != before {
                    return Err(invalid());
                }
                file.rewind()?;
                reader = ArchiveReader::new_with_memory_limit(&mut file, pw(), MEMORY_KIB)?;
                reader.set_thread_count(1);
                validate(&reader, true)?;
            }
            // The archive is iterated in block order. The sink chooses which
            // members to write; skipped solid members are drained with checks.
            reader.for_each_entries(|entry, input| {
                delivered = true;
                let flags = i32::from(entry.is_directory);
                let take = sink(Event::Header(
                    &entry.name,
                    i64::try_from(entry.size).map_err(|_| invalid())?,
                    -1,
                    millis(entry),
                    flags,
                ))
                .ok_or_else(invalid)?;
                stream(input, entry.size, &mut buffer, |data| {
                    if take && !entry.is_directory {
                        sink(Event::Data(data))
                    } else {
                        sink(Event::Check)
                    }
                })?;
                if take && !entry.is_directory {
                    sink(Event::End).ok_or_else(invalid)?;
                }
                Ok(true)
            })?;
        }
        drop(reader);
        if stamp(&file.metadata()?) != before {
            return Err(invalid());
        }
        Ok(())
    })();
    match result {
        Ok(()) => 1,
        Err(Error::PasswordRequired) => -2,
        Err(Error::MaybeBadPassword(_)) if encrypted || !delivered => -3,
        Err(
            Error::MaxMemLimited { .. }
            | Error::EntryLimitExceeded { .. }
            | Error::TotalSizeLimitExceeded { .. },
        ) => -4,
        Err(Error::UnsupportedCompressionMethod(_) | Error::ExternalUnsupported) if !delivered => 0,
        _ => -1,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::BTreeMap;

    #[test]
    fn external_lzma2_and_solid_zstd() {
        for (name, hex) in [
            (
                "lzma2",
                include_str!("../tests/fixtures/seven/test_read_format_7zip_lzma2.7z.hex"),
            ),
            (
                "solid-zstd",
                include_str!("../tests/fixtures/seven/test_read_format_7zip_solid_zstd.7z.hex"),
            ),
        ] {
            let text: String = hex.chars().filter(|c| !c.is_whitespace()).collect();
            let bytes: Vec<u8> = (0..text.len())
                .step_by(2)
                .map(|i| u8::from_str_radix(&text[i..i + 2], 16).unwrap())
                .collect();
            let path =
                std::env::temp_dir().join(format!("solina-7z-{}-{name}.7z", std::process::id()));
            std::fs::write(&path, bytes).unwrap();
            let mut headers = BTreeMap::new();
            assert_eq!(
                walk(&path.to_string_lossy(), None, 0, |event| {
                    if let Event::Header(name, size, _, _, flags) = event {
                        if flags & 1 == 0 {
                            headers.insert(name.to_owned(), size as usize);
                        }
                    }
                    Some(false)
                }),
                1
            );
            assert!(!headers.is_empty());
            let chosen = headers.keys().next_back().unwrap().clone();
            let mut extracted = 0;
            let mut published = 0;
            assert_eq!(
                walk(&path.to_string_lossy(), None, 1, |event| {
                    match event {
                        Event::Header(name, ..) => return Some(name == chosen),
                        Event::Data(bytes) => extracted += bytes.len(),
                        Event::End => published += 1,
                        Event::Check => {}
                    }
                    Some(true)
                }),
                1,
                "{name}"
            );
            assert_eq!(published, 1);
            assert_eq!(extracted, headers[&chosen]);
            std::fs::remove_file(path).unwrap();
        }
    }
}
