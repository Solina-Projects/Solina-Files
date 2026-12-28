//! Set operations on exact explorer paths. Paths remain slices of the JNI
//! packet. No interning, normalization or allocating one String per row.
//! This is UI membership, never a permission or filesystem identity check.
use std::collections::{HashMap, HashSet};

const MAX_ROWS: usize = 250_000;
const MAX_UNITS: usize = 8_000_000;
const MAX_NAME: usize = 65_535;

#[derive(Clone, Copy)]
enum Operation {
    Intersect,
    Subtract,
    Unique,
    Invert,
    Retain,
    Conflicts,
}
impl TryFrom<i32> for Operation {
    type Error = ();
    fn try_from(value: i32) -> Result<Self, ()> {
        Ok(match value {
            0 => Self::Intersect,
            1 => Self::Subtract,
            2 => Self::Unique,
            3 => Self::Invert,
            4 => Self::Retain,
            5 => Self::Conflicts,
            _ => return Err(()),
        })
    }
}

struct Paths<'a> {
    bytes: &'a [u8],
    remaining: usize,
}
impl<'a> Paths<'a> {
    fn new(data: &'a [u8]) -> Self {
        Self {
            bytes: data,
            remaining: MAX_UNITS,
        }
    }
    fn number(&mut self) -> Option<usize> {
        let (b, tail) = self.bytes.split_at_checked(4)?;
        self.bytes = tail;
        Some(u32::from_le_bytes(b.try_into().ok()?) as usize)
    }
    fn count(&mut self) -> Option<usize> {
        let n = self.number()?;
        (n <= MAX_ROWS && n <= self.bytes.len() / 4).then_some(n)
    }
    fn path(&mut self) -> Option<&'a [u8]> {
        let units = self.number()?;
        self.remaining = self.remaining.checked_sub(units)?;
        if units > MAX_NAME {
            return None;
        }
        let (path, tail) = self.bytes.split_at_checked(units * 2)?;
        self.bytes = tail;
        Some(path)
    }
}

fn index(out: &mut Vec<u8>, n: usize) {
    out.extend_from_slice(&(n as u32).to_le_bytes())
}

/// The lookup list precedes the ordered input list. The result always
/// refers to positions in the latter, so the caller reuses the actual
/// FileItem instance and all provider-specific metadata stays untouched.
pub fn select(data: &[u8], mode: i32) -> Option<Vec<u8>> {
    let op = Operation::try_from(mode).ok()?;
    let mut input = Paths::new(data);
    let known = input.count()?;
    let mut lookup = HashSet::with_capacity(known);
    for _ in 0..known {
        lookup.insert(input.path()?);
    }
    let n = input.count()?;
    let mut out = Vec::new();
    let mut seen = HashSet::new();
    for i in 0..n {
        let path = input.path()?;
        let keep = match op {
            Operation::Intersect => lookup.contains(path),
            Operation::Subtract => !lookup.contains(path),
            Operation::Unique => seen.insert(path),
            Operation::Invert => !lookup.contains(path) && seen.insert(path),
            Operation::Retain => lookup.contains(path) && seen.insert(path),
            // Include duplicates among incoming names as well as collisions
            // with the destination. Each name is reported at most once.
            Operation::Conflicts => !lookup.insert(path) && seen.insert(path),
        };
        if keep {
            index(&mut out, i);
        }
    }
    input.bytes.is_empty().then_some(out)
}

/// Resolve the order for selecting an inclusive interval after a resort.
/// The selection anchor is identified by its path, not its old row number.
pub fn locate(data: &[u8]) -> Option<Vec<u8>> {
    let mut input = Paths::new(data);
    let count = input.count()?;
    let mut requested = HashMap::with_capacity(count);
    let mut result = vec![u32::MAX; count];
    for i in 0..count {
        let path = input.path()?;
        requested.entry(path).or_insert_with(Vec::new).push(i);
    }
    let available = input.count()?;
    for i in 0..available {
        let path = input.path()?;
        if let Some(slots) = requested.remove(path) {
            for slot in slots {
                result[slot] = i as u32;
            }
        }
    }
    if !input.bytes.is_empty() {
        return None;
    }
    Some(result.into_iter().flat_map(u32::to_le_bytes).collect())
}

#[cfg(test)]
mod tests {
    use super::*;
    fn packet(known: &[&str], rows: &[&str]) -> Vec<u8> {
        let mut bytes = Vec::new();
        for list in [known, rows] {
            index(&mut bytes, list.len());
            for path in list {
                index(&mut bytes, path.encode_utf16().count());
                bytes.extend(path.encode_utf16().flat_map(u16::to_le_bytes));
            }
        }
        bytes
    }
    fn decode(b: Vec<u8>) -> Vec<i32> {
        b.chunks_exact(4)
            .map(|p| i32::from_le_bytes(p.try_into().unwrap()))
            .collect()
    }
    #[test]
    fn stable_results_preserve_exact_spelling() {
        let data = packet(
            &["/a", "/ی", "remote://home/😀"],
            &["/A", "/a", "/a", "/ي", "/ی", "remote://home/😀", "/A"],
        );
        for (mode, indices) in [
            (0, vec![1, 2, 4, 5]),
            (1, vec![0, 3, 6]),
            (2, vec![0, 1, 3, 4, 5]),
            (3, vec![0, 3]),
            (4, vec![1, 4, 5]),
            (5, vec![1, 4, 5, 6]),
        ] {
            assert_eq!(decode(select(&data, mode).unwrap()), indices)
        }
    }
    #[test]
    fn first_location_and_missing_rows() {
        let data = packet(&["b", "a", "b", "absent"], &["a", "b", "b"]);
        assert_eq!(decode(locate(&data).unwrap()), [1, 0, 1, -1]);
        assert!(locate(&packet(&[], &[])).unwrap().is_empty());
    }
    #[test]
    fn exact_utf16_even_for_unpaired_surrogates() {
        let mut bytes = packet(&["x"], &["y", "z"]);
        bytes[8..10].copy_from_slice(&0xd800u16.to_le_bytes());
        bytes[18..20].copy_from_slice(&0xd800u16.to_le_bytes());
        bytes[24..26].copy_from_slice(&0xd801u16.to_le_bytes());
        assert_eq!(decode(select(&bytes, 0).unwrap()), [0]);
    }
    #[test]
    fn bad_lengths_cannot_publish_partial_selection() {
        let mut data = packet(&["a", "b"], &["c", "a"]);
        for i in 0..data.len() {
            assert!(select(&data[..i], 0).is_none());
            assert!(locate(&data[..i]).is_none());
        }
        assert!(select(&data, 7).is_none());
        data[4..8].copy_from_slice(&u32::MAX.to_le_bytes());
        assert!(select(&data, 1).is_none());
        assert!(locate(&data).is_none());
    }
}
