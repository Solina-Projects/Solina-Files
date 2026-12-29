//! Bounded list engine for `core/bookmarks/Bookmarks.kt` (toolBytes op 96).
//!
//! Kotlin keeps JSON encode/decode and every `String.trim()` (Unicode
//! whitespace semantics stay exact on the Kotlin side); it supplies
//! pre-trimmed strings where the original code trims. Everything else —
//! normalize's slash handling, dedup, ordering quirks, group operations —
//! is reproduced here on raw UTF-16 unit slices, so lone surrogates and
//! exact unit equality behave as in Kotlin. Results are permutations of
//! the input rows plus inline created/modified strings; no row is ever
//! re-materialised in Rust beyond slices of the packet.
//!
//! Packet (all integers little-endian u32, strings = u32 unit count +
//! that many UTF-16LE units):
//!   input  = [rows] op-extras, where rows = u32 count, then per row
//!            name, path, group strings. Sub-op in `a`:
//!     1 contains    : extras = path(pre-trimmed)
//!     2 add         : extras = u32 pathCount, paths(pre-trimmed), group(pre-trimmed)
//!     3 update      : extras = path, editedName, editedPath, editedGroup (all pre-trimmed)
//!     4 remove      : extras = u32 pathCount, paths(pre-trimmed)
//!     5 move        : extras = path(pre-trimmed); `b` = offset
//!     6 groups      : no extras
//!     7 inGroup     : extras = group (NOT trimmed, as in Kotlin)
//!     8 deleteGroup : extras = group (NOT trimmed)
//!     9 renameGroup : extras = from (NOT trimmed), to (pre-trimmed)
//!   output = u32 error, u32 aux, u32 payloadCount, payload.
//!     error: 0 ok, 1 update target missing, 2 update name empty,
//!            3 update path already exists (Kotlin check order preserved).
//!     aux: contains flag (op 1), added count (op 2), else 0.
//!     payload for list ops: payloadCount rows, each u32 kind:
//!            0 = copy input row (u32 index),
//!            1 = copy input row with new group (u32 index, group string),
//!            2 = new row (name, path, group strings).
//!     payload for ops 0/6/10: payloadCount strings.
//!   Malformed, trailing, or over-bound input returns None (Kotlin falls
//!   back to the original implementation).
use std::collections::HashSet;

const MAX_ROWS: usize = 250_000;
const MAX_UNITS: usize = 8_000_000;
const MAX_STR: usize = 65_535;
const MAX_OUT: usize = 64 * 1024 * 1024;
const SLASH: &[u8] = &[0x2f, 0x00];
const EMPTY: &[u8] = &[];

struct Reader<'a> {
    data: &'a [u8],
    pos: usize,
    budget: usize,
}
impl<'a> Reader<'a> {
    fn new(data: &'a [u8]) -> Self {
        Self {
            data,
            pos: 0,
            budget: MAX_UNITS,
        }
    }
    fn u32(&mut self) -> Option<u32> {
        let b = self.data.get(self.pos..self.pos.checked_add(4)?)?;
        self.pos += 4;
        Some(u32::from_le_bytes(b.try_into().ok()?))
    }
    fn count(&mut self, max: usize) -> Option<usize> {
        let n = self.u32()? as usize;
        (n <= max).then_some(n)
    }
    fn string(&mut self) -> Option<&'a [u8]> {
        let units = self.u32()? as usize;
        if units > MAX_STR {
            return None;
        }
        self.budget = self.budget.checked_sub(units)?;
        let end = self.pos.checked_add(units * 2)?;
        let s = self.data.get(self.pos..end)?;
        self.pos = end;
        Some(s)
    }
    fn done(&self) -> bool {
        self.pos == self.data.len()
    }
}

#[derive(Clone, Copy)]
struct Row<'a> {
    // Name is parsed for packet validation but never inspected: rows are
    // copied by index, so the caller's Bookmark instance is reused.
    path: &'a [u8],
    group: &'a [u8],
}

fn units(s: &[u8]) -> usize {
    s.len() / 2
}
fn unit(s: &[u8], i: usize) -> u16 {
    u16::from_le_bytes([s[i * 2], s[i * 2 + 1]])
}

/// Kotlin `normalize` minus the trim (Kotlin pre-trims):
/// empty -> "/", otherwise strip trailing '/' unless that empties it.
/// (Kotlin's `length > 1` guard is equivalent: a lone "/" stays "/".)
fn normalize(p: &[u8]) -> &[u8] {
    if p.is_empty() {
        return SLASH;
    }
    let mut end = units(p);
    while end > 0 && unit(p, end - 1) == 0x2f {
        end -= 1;
    }
    if end == 0 {
        SLASH
    } else {
        &p[..end * 2]
    }
}

/// `File(normalized).name.ifEmpty { "/" }`. A normalized path never ends
/// in '/' except the root itself, so File.getName is exactly the slice
/// after the last '/', empty only for "/".
fn default_name(normalized: &[u8]) -> &[u8] {
    let n = units(normalized);
    let mut i = n;
    while i > 0 {
        if unit(normalized, i - 1) == 0x2f {
            let name = &normalized[i * 2..];
            return if name.is_empty() { SLASH } else { name };
        }
        i -= 1;
    }
    if normalized.is_empty() { SLASH } else { normalized }
}
fn push_u32(out: &mut Vec<u8>, n: u32) {
    out.extend_from_slice(&n.to_le_bytes());
}
fn push_str(out: &mut Vec<u8>, s: &[u8]) {
    push_u32(out, units(s) as u32);
    out.extend_from_slice(s);
}
fn header(out: &mut Vec<u8>, error: u32, aux: u32, payload: usize) {
    push_u32(out, error);
    push_u32(out, aux);
    push_u32(out, payload as u32);
}
fn row_copy(out: &mut Vec<u8>, src: usize) {
    push_u32(out, 0);
    push_u32(out, src as u32);
}
fn row_group(out: &mut Vec<u8>, src: usize, group: &[u8]) {
    push_u32(out, 1);
    push_u32(out, src as u32);
    push_str(out, group);
}
fn row_new(out: &mut Vec<u8>, name: &[u8], path: &[u8], group: &[u8]) {
    push_u32(out, 2);
    push_str(out, name);
    push_str(out, path);
    push_str(out, group);
}
fn identity(out: &mut Vec<u8>, rows: &[Row]) {
    header(out, 0, 0, rows.len());
    for i in 0..rows.len() {
        row_copy(out, i);
    }
}

pub fn process(data: &[u8], a: i32, b: i32) -> Option<Vec<u8>> {
    let mut r = Reader::new(data);
    let mut out: Vec<u8> = Vec::new();
    match a {
        1..=9 => {
            let n = r.count(MAX_ROWS)?;
            let mut rows: Vec<Row> = Vec::with_capacity(n);
            for _ in 0..n {
                let _name = r.string()?;
                rows.push(Row {
                    path: r.string()?,
                    group: r.string()?,
                });
            }
            match a {
                1 => {
                    let path = r.string()?;
                    if !r.done() {
                        return None;
                    }
                    let p = normalize(path);
                    let found = rows.iter().any(|row| row.path == p);
                    header(&mut out, 0, found as u32, 0);
                }
                2 => {
                    let m = r.count(MAX_ROWS)?;
                    let mut paths: Vec<&[u8]> = Vec::with_capacity(m);
                    for _ in 0..m {
                        paths.push(r.string()?);
                    }
                    let group = r.string()?;
                    if !r.done() {
                        return None;
                    }
                    // known = raw stored paths (not normalized), exactly as
                    // Kotlin: a stored "/a/" does not block adding "/a".
                    let mut known: HashSet<&[u8]> = rows.iter().map(|row| row.path).collect();
                    let mut created: Vec<(&[u8], &[u8])> = Vec::new();
                    for p in paths {
                        let np = normalize(p);
                        if known.insert(np) {
                            created.push((default_name(np), np));
                        }
                    }
                    header(
                        &mut out,
                        0,
                        created.len() as u32,
                        rows.len() + created.len(),
                    );
                    for i in 0..rows.len() {
                        row_copy(&mut out, i);
                    }
                    for (name, path) in created {
                        row_new(&mut out, name, path, group);
                    }
                }
                3 => {
                    let path = r.string()?;
                    let name = r.string()?;
                    let edited_path = r.string()?;
                    let group = r.string()?;
                    if !r.done() {
                        return None;
                    }
                    let old = normalize(path);
                    let index = rows.iter().position(|row| row.path == old);
                    let Some(index) = index else {
                        header(&mut out, 1, 0, 0);
                        return finish(out);
                    };
                    if name.is_empty() {
                        header(&mut out, 2, 0, 0);
                        return finish(out);
                    }
                    let new_path = normalize(edited_path);
                    if new_path != old && rows.iter().any(|row| row.path == new_path) {
                        header(&mut out, 3, 0, 0);
                        return finish(out);
                    }
                    header(&mut out, 0, 0, rows.len());
                    if rows[index].group == group {
                        // Same group: replace in place.
                        for i in 0..rows.len() {
                            if i == index {
                                row_new(&mut out, name, new_path, group);
                            } else {
                                row_copy(&mut out, i);
                            }
                        }
                    } else {
                        // Group change: drop from old slot, append at end.
                        for i in 0..rows.len() {
                            if i != index {
                                row_copy(&mut out, i);
                            }
                        }
                        row_new(&mut out, name, new_path, group);
                    }
                }
                4 => {
                    let m = r.count(MAX_ROWS)?;
                    let mut gone: HashSet<&[u8]> = HashSet::with_capacity(m);
                    for _ in 0..m {
                        gone.insert(normalize(r.string()?));
                    }
                    if !r.done() {
                        return None;
                    }
                    let kept: Vec<usize> = (0..rows.len())
                        .filter(|&i| !gone.contains(rows[i].path))
                        .collect();
                    header(&mut out, 0, 0, kept.len());
                    for i in kept {
                        row_copy(&mut out, i);
                    }
                }
                5 => {
                    let path = r.string()?;
                    if !r.done() {
                        return None;
                    }
                    let p = normalize(path);
                    let index = rows.iter().position(|row| row.path == p);
                    let Some(index) = index.filter(|_| b != 0) else {
                        identity(&mut out, &rows);
                        return finish(out);
                    };
                    let group = rows[index].group;
                    let same: Vec<usize> = (0..rows.len())
                        .filter(|&i| rows[i].group == group)
                        .collect();
                    let pos = same.iter().position(|&i| i == index)?;
                    // Kotlin Int addition wraps before coerceIn.
                    let target =
                        (pos as i32).wrapping_add(b).clamp(0, same.len() as i32 - 1) as usize;
                    if target == pos {
                        identity(&mut out, &rows);
                        return finish(out);
                    }
                    let mut members = same.clone();
                    let member = members.remove(pos);
                    members.insert(target, member);
                    let mut slots: Vec<usize> = (0..rows.len()).collect();
                    for (k, &slot) in same.iter().enumerate() {
                        slots[slot] = members[k];
                    }
                    header(&mut out, 0, 0, rows.len());
                    for src in slots {
                        row_copy(&mut out, src);
                    }
                }
                6 => {
                    if !r.done() {
                        return None;
                    }
                    // (listOf("") + groups).distinct(): "" always first.
                    let mut seen: HashSet<&[u8]> = HashSet::new();
                    let mut groups: Vec<&[u8]> = Vec::new();
                    seen.insert(EMPTY);
                    groups.push(EMPTY);
                    for row in &rows {
                        if seen.insert(row.group) {
                            groups.push(row.group);
                        }
                    }
                    header(&mut out, 0, 0, groups.len());
                    for g in groups {
                        push_str(&mut out, g);
                    }
                }
                7 => {
                    let group = r.string()?;
                    if !r.done() {
                        return None;
                    }
                    let kept: Vec<usize> = (0..rows.len())
                        .filter(|&i| rows[i].group == group)
                        .collect();
                    header(&mut out, 0, 0, kept.len());
                    for i in kept {
                        row_copy(&mut out, i);
                    }
                }
                8 => {
                    let group = r.string()?;
                    if !r.done() {
                        return None;
                    }
                    if group.is_empty() {
                        identity(&mut out, &rows);
                        return finish(out);
                    }
                    // kept (original order) then moved-to-default (original order).
                    header(&mut out, 0, 0, rows.len());
                    for (i, row) in rows.iter().enumerate() {
                        if row.group != group {
                            row_copy(&mut out, i);
                        }
                    }
                    for (i, row) in rows.iter().enumerate() {
                        if row.group == group {
                            row_group(&mut out, i, EMPTY);
                        }
                    }
                }
                9 => {
                    let from = r.string()?;
                    let to = r.string()?;
                    if !r.done() {
                        return None;
                    }
                    if from.is_empty() || to == from {
                        identity(&mut out, &rows);
                        return finish(out);
                    }
                    header(&mut out, 0, 0, rows.len());
                    for (i, row) in rows.iter().enumerate() {
                        if row.group == from {
                            row_group(&mut out, i, to);
                        } else {
                            row_copy(&mut out, i);
                        }
                    }
                }
                _ => return None,
            }
        }
        _ => return None,
    }
    finish(out)
}

fn finish(out: Vec<u8>) -> Option<Vec<u8>> {
    (out.len() <= MAX_OUT).then_some(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn u(s: &str) -> Vec<u16> {
        s.encode_utf16().collect()
    }
    fn put_str(out: &mut Vec<u8>, s: &[u16]) {
        out.extend_from_slice(&(s.len() as u32).to_le_bytes());
        for c in s {
            out.extend_from_slice(&c.to_le_bytes());
        }
    }
    fn packet(rows: &[(&str, &str, &str)], extras: &[&str]) -> Vec<u8> {
        let mut p = Vec::new();
        p.extend_from_slice(&(rows.len() as u32).to_le_bytes());
        for (n, path, g) in rows {
            put_str(&mut p, &u(n));
            put_str(&mut p, &u(path));
            put_str(&mut p, &u(g));
        }
        for e in extras {
            put_str(&mut p, &u(e));
        }
        p
    }
    fn paths_packet(rows: &[(&str, &str, &str)], paths: &[&str], tail: Option<&str>) -> Vec<u8> {
        let mut p = Vec::new();
        p.extend_from_slice(&(rows.len() as u32).to_le_bytes());
        for (n, path, g) in rows {
            put_str(&mut p, &u(n));
            put_str(&mut p, &u(path));
            put_str(&mut p, &u(g));
        }
        p.extend_from_slice(&(paths.len() as u32).to_le_bytes());
        for path in paths {
            put_str(&mut p, &u(path));
        }
        if let Some(t) = tail {
            put_str(&mut p, &u(t));
        }
        p
    }

    struct Decoded {
        error: u32,
        aux: u32,
        rows: Vec<(u32, Option<u32>, Vec<Vec<u16>>)>,
        strings: Vec<Vec<u16>>,
    }
    fn decode(bytes: &[u8], string_payload: bool) -> Decoded {
        let mut pos = 0usize;
        let rd = |pos: &mut usize| -> u32 {
            let v = u32::from_le_bytes(bytes[*pos..*pos + 4].try_into().unwrap());
            *pos += 4;
            v
        };
        let error = rd(&mut pos);
        let aux = rd(&mut pos);
        let count = rd(&mut pos) as usize;
        let mut rows = Vec::new();
        let mut strings = Vec::new();
        let read_str = |bytes: &[u8], pos: &mut usize| -> Vec<u16> {
            let n = u32::from_le_bytes(bytes[*pos..*pos + 4].try_into().unwrap()) as usize;
            *pos += 4;
            let mut s = Vec::new();
            for i in 0..n {
                s.push(u16::from_le_bytes([
                    bytes[*pos + i * 2],
                    bytes[*pos + i * 2 + 1],
                ]));
            }
            *pos += n * 2;
            s
        };
        for _ in 0..count {
            if string_payload {
                strings.push(read_str(bytes, &mut pos));
            } else {
                let kind = rd(&mut pos);
                match kind {
                    0 => rows.push((0, Some(rd(&mut pos)), vec![])),
                    1 => {
                        let src = rd(&mut pos);
                        let g = read_str(bytes, &mut pos);
                        rows.push((1, Some(src), vec![g]));
                    }
                    2 => {
                        let a = read_str(bytes, &mut pos);
                        let b = read_str(bytes, &mut pos);
                        let c = read_str(bytes, &mut pos);
                        rows.push((2, None, vec![a, b, c]));
                    }
                    _ => panic!("kind {kind}"),
                }
            }
        }
        assert_eq!(pos, bytes.len(), "trailing output bytes");
        Decoded {
            error,
            aux,
            rows,
            strings,
        }
    }
    fn srcs(d: &Decoded) -> Vec<u32> {
        d.rows.iter().map(|r| r.1.unwrap_or(u32::MAX)).collect()
    }
    #[test]
    fn contains_normalizes_query_not_rows() {
        let rows = [("A", "/a", ""), ("B", "/b/", "")];
        let d = decode(&process(&packet(&rows, &["/a/"]), 1, 0).unwrap(), false);
        assert_eq!(d.aux, 1);
        // Stored "/b/" is not normalized, so query "/b" misses it.
        let d = decode(&process(&packet(&rows, &["/b"]), 1, 0).unwrap(), false);
        assert_eq!(d.aux, 0);
        let d = decode(&process(&packet(&rows, &[""]), 1, 0).unwrap(), false);
        assert_eq!(d.aux, 0);
    }

    #[test]
    fn add_dedups_against_rows_and_within_paths() {
        let rows = [("A", "/a", "g"), ("B", "/b/", "")];
        // "/a/" -> "/a" known; "/c" new; "/c/" dup; "/b" new because the
        // stored row is the un-normalized "/b/"; "" -> "/" new, name "/".
        let p = paths_packet(
            &rows,
            &["/a/", "/c", "/c/", "/b", ""],
            Some("گروه\u{200c}یک"),
        );
        let d = decode(&process(&p, 2, 0).unwrap(), false);
        assert_eq!(d.aux, 3);
        assert_eq!(srcs(&d)[..2], [0, 1]);
        assert_eq!(d.rows[2].2, vec![u("c"), u("/c"), u("گروه\u{200c}یک")]);
        assert_eq!(d.rows[3].2, vec![u("b"), u("/b"), u("گروه\u{200c}یک")]);
        assert_eq!(d.rows[4].2, vec![u("/"), u("/"), u("گروه\u{200c}یک")]);
    }

    #[test]
    fn add_persian_default_name() {
        let p = paths_packet(&[], &["/storage/emulated/0/دانلودها/"], Some(""));
        let d = decode(&process(&p, 2, 0).unwrap(), false);
        assert_eq!(
            d.rows[0].2,
            vec![u("دانلودها"), u("/storage/emulated/0/دانلودها"), u("")]
        );
    }

    #[test]
    fn update_same_group_replaces_in_place() {
        let rows = [("A", "/a", "g"), ("B", "/b", "g"), ("C", "/c", "")];
        let d = decode(
            &process(&packet(&rows, &["/b/", "بی", "/b2/", "g"]), 3, 0).unwrap(),
            false,
        );
        assert_eq!(d.error, 0);
        assert_eq!(d.rows[0], (0, Some(0), vec![]));
        assert_eq!(d.rows[1].2, vec![u("بی"), u("/b2"), u("g")]);
        assert_eq!(d.rows[2], (0, Some(2), vec![]));
    }

    #[test]
    fn update_group_change_moves_to_end() {
        let rows = [("A", "/a", "g"), ("B", "/b", "g"), ("C", "/c", "")];
        let d = decode(
            &process(&packet(&rows, &["/a", "A", "/a", "h"]), 3, 0).unwrap(),
            false,
        );
        assert_eq!(srcs(&d)[..2], [1, 2]);
        assert_eq!(d.rows[2].2, vec![u("A"), u("/a"), u("h")]);
    }

    #[test]
    fn update_error_precedence() {
        let rows = [("A", "/a", ""), ("B", "/b", "")];
        // Missing beats empty name.
        let d = decode(
            &process(&packet(&rows, &["/x", "", "/b", ""]), 3, 0).unwrap(),
            false,
        );
        assert_eq!(d.error, 1);
        // Empty name beats existing path.
        let d = decode(
            &process(&packet(&rows, &["/a", "", "/b", ""]), 3, 0).unwrap(),
            false,
        );
        assert_eq!(d.error, 2);
        // Existing other path.
        let d = decode(
            &process(&packet(&rows, &["/a", "A", "/b/", ""]), 3, 0).unwrap(),
            false,
        );
        assert_eq!(d.error, 3);
        // Same path (after normalize) is fine.
        let d = decode(
            &process(&packet(&rows, &["/a", "A", "/a/", ""]), 3, 0).unwrap(),
            false,
        );
        assert_eq!(d.error, 0);
    }

    #[test]
    fn update_duplicate_paths_only_first_and_exists_sees_second() {
        let rows = [("A", "/a", ""), ("A2", "/a", "")];
        // Renaming path to itself: newPath == old, no exists error even
        // though a duplicate row holds it; only the first row is replaced.
        let d = decode(
            &process(&packet(&rows, &["/a", "X", "/a", ""]), 3, 0).unwrap(),
            false,
        );
        assert_eq!(d.error, 0);
        assert_eq!(d.rows[0].2[0], u("X"));
        assert_eq!(d.rows[1], (0, Some(1), vec![]));
    }

    #[test]
    fn remove_normalizes_and_drops_all_duplicates() {
        let rows = [
            ("A", "/a", ""),
            ("A2", "/a", ""),
            ("B", "/b/", ""),
            ("C", "/c", ""),
        ];
        // "/a/" -> "/a" removes both duplicates; "/b" does not match stored "/b/".
        let p = paths_packet(&rows, &["/a/", "/b", "/missing"], None);
        let d = decode(&process(&p, 4, 0).unwrap(), false);
        assert_eq!(srcs(&d), vec![2, 3]);
    }

    #[test]
    fn move_within_group_slots_only() {
        // Groups interleaved: g rows at slots 0,2,4.
        let rows = [
            ("A", "/a", "g"),
            ("X", "/x", ""),
            ("B", "/b", "g"),
            ("Y", "/y", ""),
            ("C", "/c", "g"),
        ];
        let d = decode(&process(&packet(&rows, &["/a"]), 5, 2).unwrap(), false);
        assert_eq!(srcs(&d), vec![2, 1, 4, 3, 0]);
        let d = decode(&process(&packet(&rows, &["/c"]), 5, -1).unwrap(), false);
        assert_eq!(srcs(&d), vec![0, 1, 4, 3, 2]);
    }

    #[test]
    fn move_clamps_and_noops() {
        let rows = [("A", "/a", ""), ("B", "/b", ""), ("C", "/c", "")];
        let d = decode(&process(&packet(&rows, &["/a"]), 5, 99).unwrap(), false);
        assert_eq!(srcs(&d), vec![1, 2, 0]);
        let d = decode(&process(&packet(&rows, &["/a"]), 5, 0).unwrap(), false);
        assert_eq!(srcs(&d), vec![0, 1, 2]);
        let d = decode(
            &process(&packet(&rows, &["/missing"]), 5, 1).unwrap(),
            false,
        );
        assert_eq!(srcs(&d), vec![0, 1, 2]);
        let d = decode(&process(&packet(&rows, &["/a"]), 5, -5).unwrap(), false);
        assert_eq!(srcs(&d), vec![0, 1, 2]);
    }

    #[test]
    fn move_offset_wraps_like_kotlin_int() {
        let rows = [("A", "/a", ""), ("B", "/b", ""), ("C", "/c", "")];
        // pos 2 + Int.MAX_VALUE wraps negative in Kotlin -> coerce to 0.
        let d = decode(
            &process(&packet(&rows, &["/c"]), 5, i32::MAX).unwrap(),
            false,
        );
        assert_eq!(srcs(&d), vec![2, 0, 1]);
        // pos 0 + Int.MIN_VALUE stays very negative -> 0, no-op.
        let d = decode(
            &process(&packet(&rows, &["/a"]), 5, i32::MIN).unwrap(),
            false,
        );
        assert_eq!(srcs(&d), vec![0, 1, 2]);
    }

    #[test]
    fn move_first_duplicate_only() {
        let rows = [("A", "/a", ""), ("A2", "/a", ""), ("B", "/b", "")];
        let d = decode(&process(&packet(&rows, &["/a"]), 5, 1).unwrap(), false);
        assert_eq!(srcs(&d), vec![1, 0, 2]);
    }

    #[test]
    fn groups_empty_first_distinct_order() {
        let rows = [
            ("A", "/a", "یک"),
            ("B", "/b", "دو"),
            ("C", "/c", "یک"),
            ("D", "/d", ""),
        ];
        let d = decode(&process(&packet(&rows, &[]), 6, 0).unwrap(), true);
        assert_eq!(d.strings, vec![u(""), u("یک"), u("دو")]);
        let d = decode(&process(&packet(&[], &[]), 6, 0).unwrap(), true);
        assert_eq!(d.strings, vec![u("")]);
    }

    #[test]
    fn in_group_exact_match() {
        let rows = [("A", "/a", "g"), ("B", "/b", ""), ("C", "/c", "g")];
        let d = decode(&process(&packet(&rows, &["g"]), 7, 0).unwrap(), false);
        assert_eq!(srcs(&d), vec![0, 2]);
        // Group argument is not trimmed in Kotlin.
        let d = decode(&process(&packet(&rows, &[" g"]), 7, 0).unwrap(), false);
        assert!(d.rows.is_empty());
    }

    #[test]
    fn delete_group_kept_then_moved() {
        let rows = [
            ("A", "/a", "g"),
            ("B", "/b", ""),
            ("C", "/c", "g"),
            ("D", "/d", "h"),
            ("E", "/e", "g"),
        ];
        let d = decode(&process(&packet(&rows, &["g"]), 8, 0).unwrap(), false);
        assert_eq!(srcs(&d), vec![1, 3, 0, 2, 4]);
        assert_eq!(d.rows[2].0, 1);
        assert_eq!(d.rows[2].2, vec![u("")]);
        // Deleting the default group is a no-op.
        let d = decode(&process(&packet(&rows, &[""]), 8, 0).unwrap(), false);
        assert_eq!(srcs(&d), vec![0, 1, 2, 3, 4]);
        assert!(d.rows.iter().all(|r| r.0 == 0));
        // Missing group: kept = all, moved = none, order unchanged.
        let d = decode(&process(&packet(&rows, &["zzz"]), 8, 0).unwrap(), false);
        assert_eq!(srcs(&d), vec![0, 1, 2, 3, 4]);
    }

    #[test]
    fn rename_group_cases() {
        let rows = [("A", "/a", "g"), ("B", "/b", ""), ("C", "/c", "h")];
        let d = decode(&process(&packet(&rows, &["g", "h"]), 9, 0).unwrap(), false);
        assert_eq!(d.rows[0], (1, Some(0), vec![u("h")]));
        assert_eq!(d.rows[1].0, 0);
        // Rename to empty merges into the default group (allowed).
        let d = decode(&process(&packet(&rows, &["g", ""]), 9, 0).unwrap(), false);
        assert_eq!(d.rows[0], (1, Some(0), vec![u("")]));
        // From default / same name: no-op identity.
        for (from, to) in [("", "x"), ("g", "g")] {
            let d = decode(&process(&packet(&rows, &[from, to]), 9, 0).unwrap(), false);
            assert!(d.rows.iter().all(|r| r.0 == 0));
        }
        // `from` is not trimmed in Kotlin.
        let d = decode(&process(&packet(&rows, &[" g", "x"]), 9, 0).unwrap(), false);
        assert!(d.rows.iter().all(|r| r.0 == 0));
    }

    #[test]
    fn surrogate_and_zwnj_groups_distinct() {
        let rows = [
            ("A", "/a", "می\u{200c}خواهم"),
            ("B", "/b", "می خواهم"),
            ("C", "/c", "\u{1f600}"),
        ];
        let d = decode(&process(&packet(&rows, &[]), 6, 0).unwrap(), true);
        assert_eq!(d.strings.len(), 4);
        let d = decode(
            &process(&packet(&rows, &["\u{1f600}"]), 7, 0).unwrap(),
            false,
        );
        assert_eq!(srcs(&d), vec![2]);
    }

    #[test]
    fn malformed_inputs_return_none() {
        assert!(process(&[], 6, 0).is_none());
        assert!(process(&[0, 0, 0], 6, 0).is_none());
        assert!(process(&packet(&[], &[]), 99, 0).is_none());
        assert!(process(&packet(&[], &[]), -1, 0).is_none());
        // Trailing byte.
        let mut p = packet(&[], &[]);
        p.push(0);
        assert!(process(&p, 6, 0).is_none());
        // Row count over bound.
        let mut p = Vec::new();
        p.extend_from_slice(&((MAX_ROWS as u32 + 1).to_le_bytes()));
        assert!(process(&p, 6, 0).is_none());
        // String over bound.
        let mut p = Vec::new();
        p.extend_from_slice(&((MAX_STR as u32 + 1).to_le_bytes()));
        assert!(process(&p, 0, 0).is_none());
        // Truncated string body.
        let mut p = Vec::new();
        p.extend_from_slice(&10u32.to_le_bytes());
        p.extend_from_slice(&[0x61, 0x00]);
        assert!(process(&p, 0, 0).is_none());
        // Missing extras.
        assert!(process(&packet(&[("A", "/a", "")], &[]), 1, 0).is_none());
    }

    #[test]
    fn empty_list_ops() {
        let d = decode(&process(&packet(&[], &["/a"]), 1, 0).unwrap(), false);
        assert_eq!(d.aux, 0);
        let d = decode(
            &process(&packet(&[], &["/a", "A", "/a", ""]), 3, 0).unwrap(),
            false,
        );
        assert_eq!(d.error, 1);
        let d = decode(&process(&packet(&[], &["g"]), 8, 0).unwrap(), false);
        assert!(d.rows.is_empty());
    }
}
