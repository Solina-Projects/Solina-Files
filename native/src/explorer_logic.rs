//! Explorer decision engine (tooling op 102): the pure, batch-sized
//! decisions ExplorerViewModel makes over item/selection/history lists.
//! Sorting/filtering of the visible list and the basic selection sets
//! already have native engines (ExplorerOrder, ExplorerSets ops 84/85);
//! this module covers the remaining decisions that were still computed
//! in Kotlin on every transfer, comparison, rename, stats scan and
//! navigation: selection minus/toggle, folder-stats eligibility,
//! panel-comparison row validation, the batch-rename parent guard,
//! conflict-name de-duplication, and the navigation/history transition.
//!
//! `process(data, a, b)`: `a` selects the mode, `b` is mode-specific
//! (panel move code; zero elsewhere). `None` always means "use the
//! existing Kotlin logic" — malformed, truncated, over-cap or
//! trailing-byte packets are rejected, never partially applied.
//!
//! Packet format (all little-endian): a string is `u32 unit_len`
//! followed by that many UTF-16 code units, so Persian text, ZWNJ and
//! even lone surrogates round-trip exactly. A list is `u32 count`
//! followed by that many strings. Modes:
//!   1 MINUS    list selected, list completed
//!              -> u32 count, count*u32 indices into selected
//!                 (first occurrence only, completed removed)
//!   2 STATS    u32 n, n flag bytes (bit0 dir, bit1 canRead),
//!              u32 m, m path strings for the dir&&canRead rows
//!              -> u32 count, count*u32 original indices whose path
//!                 contains no "://"
//!   3 PANEL    u32 n, n flag bytes (bit0 hasSource, bit1 selectable,
//!              bit2 transferable); b: 0 move=null, 1 copy, 2 move
//!              -> u32 valid, u32 count, count*u32 hasSource indices
//!   4 RENAME   string targetDir, u32 n, n item path strings
//!              -> u32 mismatchCount, i32 firstMismatch (-1 = none);
//!                 mismatch = java.io.File(path).parent != targetDir
//!   5 DEDUPE   list names -> u32 count, count*u32 first-occurrence
//!                 indices
//!   6 TOGGLE   list selected, string path
//!              -> u32 found, u32 count, count*u32 indices of selected
//!                 without path (first occurrences, order preserved)
//!   7 NAV      string from, string to, u8 historyOp (0 visit, 1 back,
//!              2 forward, 3 none), u8 flags (bit0 initial, bit1
//!              refresh), list back, list forward
//!              -> u8 direction (NavDirection ordinal), i32 cameFrom
//!                 unit_len (-1 = null) + units, list back, list forward
//!   8 OUTSIDE  string home, list back
//!              -> u32 count, count*u32 indices; index == back.len()
//!                 means home. Result is Kotlin's
//!                 (back.filter{!remote}.asReversed() + home).distinct()
//!
//! Strings are never copied out of the packet while deciding: a
//! `StrRef` is a byte range of UTF-16 units inside `data`, compared
//! and hashed in place. Only the NAV output copies string bytes, and
//! those are verbatim slices of the input (plus the constructed
//! cameFrom). One pass per mode, bounded by the caps below.

const MAX_INPUT: usize = 32 * 1024 * 1024;
const MAX_OUTPUT: usize = 16 * 1024 * 1024;
const MAX_ROWS: usize = 250_000;
const MAX_UNITS: usize = 8_000_000;
const MAX_STRING: usize = 65_535;
const MAX_HISTORY: usize = 128;
const HISTORY_CAP: usize = 64; // NavHistory.MAX in ExplorerState.kt
const SLASH: u16 = '/' as u16;
const REMOTE_PREFIX: &[u16] = &[
    'r' as u16, 'e' as u16, 'm' as u16, 'o' as u16, 't' as u16, 'e' as u16, ':' as u16,
    '/' as u16, '/' as u16,
];

/// Byte offset of the first UTF-16 unit + length in units.
type StrRef = (usize, usize);

fn unit(data: &[u8], s: StrRef, i: usize) -> u16 {
    let at = s.0 + i * 2;
    u16::from_le_bytes([data[at], data[at + 1]])
}

fn units_eq(data: &[u8], a: StrRef, b: StrRef) -> bool {
    a.1 == b.1 && data[a.0..a.0 + a.1 * 2] == data[b.0..b.0 + b.1 * 2]
}

fn starts_with(data: &[u8], s: StrRef, prefix: &[u16]) -> bool {
    s.1 >= prefix.len() && prefix.iter().enumerate().all(|(i, &c)| unit(data, s, i) == c)
}

/// Kotlin `path.contains("://")` over UTF-16 units.
fn contains_scheme_sep(data: &[u8], s: StrRef) -> bool {
    if s.1 < 3 {
        return false;
    }
    (0..s.1 - 2).any(|i| {
        unit(data, s, i) == ':' as u16
            && unit(data, s, i + 1) == SLASH
            && unit(data, s, i + 2) == SLASH
    })
}

/// Length after Kotlin `trimEnd('/')` (all trailing slashes removed).
fn trim_end_slash_len(data: &[u8], s: StrRef) -> usize {
    let mut n = s.1;
    while n > 0 && unit(data, s, n - 1) == SLASH {
        n -= 1;
    }
    n
}

/// Kotlin `s.startsWith(base.trimEnd('/') + "/")` without building it.
fn starts_with_trimmed_slash(data: &[u8], s: StrRef, base: StrRef) -> bool {
    let trimmed = trim_end_slash_len(data, base);
    s.1 > trimmed
        && data[s.0..s.0 + trimmed * 2] == data[base.0..base.0 + trimmed * 2]
        && unit(data, s, trimmed) == SLASH
}

struct Reader<'a> {
    data: &'a [u8],
    pos: usize,
    units: usize,
}

impl<'a> Reader<'a> {
    fn new(data: &'a [u8]) -> Self {
        Reader { data, pos: 0, units: 0 }
    }

    fn u8(&mut self) -> Option<u8> {
        let v = *self.data.get(self.pos)?;
        self.pos += 1;
        Some(v)
    }

    fn u32(&mut self) -> Option<u32> {
        let bytes = self.data.get(self.pos..self.pos + 4)?;
        self.pos += 4;
        Some(u32::from_le_bytes([bytes[0], bytes[1], bytes[2], bytes[3]]))
    }

    fn count(&mut self, cap: usize) -> Option<usize> {
        let n = self.u32()? as usize;
        if n > cap {
            return None;
        }
        Some(n)
    }

    fn string(&mut self) -> Option<StrRef> {
        let len = self.u32()? as usize;
        if len > MAX_STRING {
            return None;
        }
        self.units = self.units.checked_add(len)?;
        if self.units > MAX_UNITS {
            return None;
        }
        let start = self.pos;
        let end = start.checked_add(len * 2)?;
        if end > self.data.len() {
            return None;
        }
        self.pos = end;
        Some((start, len))
    }

    fn list(&mut self, cap: usize) -> Option<Vec<StrRef>> {
        let n = self.count(cap)?;
        let mut out = Vec::with_capacity(n);
        for _ in 0..n {
            out.push(self.string()?);
        }
        Some(out)
    }

    fn flags(&mut self, n: usize, allowed_bits: u8) -> Option<&'a [u8]> {
        let bytes = self.data.get(self.pos..self.pos + n)?;
        if bytes.iter().any(|f| f & !allowed_bits != 0) {
            return None;
        }
        self.pos += n;
        Some(bytes)
    }

    fn finish(&self) -> Option<()> {
        if self.pos == self.data.len() {
            Some(())
        } else {
            None
        }
    }
}

fn push_u32(out: &mut Vec<u8>, n: u32) {
    out.extend_from_slice(&n.to_le_bytes());
}

fn push_indices(out: &mut Vec<u8>, indices: &[u32]) {
    push_u32(out, indices.len() as u32);
    for &i in indices {
        push_u32(out, i);
    }
}

fn push_string(out: &mut Vec<u8>, data: &[u8], s: StrRef) {
    push_u32(out, s.1 as u32);
    out.extend_from_slice(&data[s.0..s.0 + s.1 * 2]);
}

/// Open-addressing set of packet strings, hashed in place. Deterministic
/// (no random state), load factor at most 1/2, linear probing.
struct StrSet<'a> {
    data: &'a [u8],
    table: Vec<u32>, // index into refs + 1; 0 = empty
    refs: Vec<StrRef>,
}

impl<'a> StrSet<'a> {
    fn new(data: &'a [u8], expected: usize) -> Self {
        let mut capacity = 16usize;
        while capacity < expected.saturating_mul(2) {
            capacity *= 2;
        }
        StrSet { data, table: vec![0; capacity], refs: Vec::with_capacity(expected) }
    }

    fn hash(&self, s: StrRef) -> usize {
        // FxHash-style multiply-xor over units, length mixed in first so
        // prefix-sharing paths (".../a", ".../ab") spread apart.
        let mut h: u64 = 0x51_7c_c1_b7_27_22_0a_95 ^ (s.1 as u64).wrapping_mul(0x9e37_79b9_7f4a_7c15);
        for i in 0..s.1 {
            h = (h.rotate_left(5) ^ unit(self.data, s, i) as u64)
                .wrapping_mul(0x51_7c_c1_b7_27_22_0a_95);
        }
        (h >> 32) as usize & (self.table.len() - 1)
    }

    fn slot(&self, s: StrRef) -> usize {
        let mask = self.table.len() - 1;
        let mut at = self.hash(s);
        loop {
            let entry = self.table[at];
            if entry == 0 || units_eq(self.data, self.refs[(entry - 1) as usize], s) {
                return at;
            }
            at = (at + 1) & mask;
        }
    }

    /// True when `s` was not present before.
    fn insert(&mut self, s: StrRef) -> bool {
        let at = self.slot(s);
        if self.table[at] != 0 {
            return false;
        }
        self.refs.push(s);
        self.table[at] = self.refs.len() as u32;
        true
    }

    fn contains(&self, s: StrRef) -> bool {
        self.table[self.slot(s)] != 0
    }
}

pub fn process(data: &[u8], a: i32, b: i32) -> Option<Vec<u8>> {
    if data.len() > MAX_INPUT {
        return None;
    }
    let out = match a {
        1 if b == 0 => minus(data),
        2 if b == 0 => stats_eligible(data),
        3 => panel_validate(data, b),
        4 if b == 0 => rename_guard(data),
        5 if b == 0 => dedupe(data),
        6 if b == 0 => toggle(data),
        7 if b == 0 => nav_transition(data),
        8 if b == 0 => outside_storages(data),
        _ => None,
    }?;
    if out.len() > MAX_OUTPUT {
        return None;
    }
    Some(out)
}

/// Mode 1: finishTransfer's `selected - completedSources`, order of the
/// selection preserved, duplicates in either list collapsed (both are
/// Kotlin sets at the call site).
fn minus(data: &[u8]) -> Option<Vec<u8>> {
    let mut r = Reader::new(data);
    let selected = r.list(MAX_ROWS)?;
    let completed = r.list(MAX_ROWS)?;
    r.finish()?;
    let mut done = StrSet::new(data, completed.len());
    for &s in &completed {
        done.insert(s);
    }
    let mut seen = StrSet::new(data, selected.len());
    let mut indices = Vec::with_capacity(selected.len());
    for (i, &s) in selected.iter().enumerate() {
        if seen.insert(s) && !done.contains(s) {
            indices.push(i as u32);
        }
    }
    let mut out = Vec::with_capacity(4 + indices.len() * 4);
    push_indices(&mut out, &indices);
    Some(out)
}

/// Mode 2: startFolderStats' `isDirectory && canRead && "://" !in path`.
/// Kotlin packs flags for every row but path strings only for the
/// dir&&canRead candidates, so files cost one byte each.
fn stats_eligible(data: &[u8]) -> Option<Vec<u8>> {
    let mut r = Reader::new(data);
    let n = r.count(MAX_ROWS)?;
    let flags = r.flags(n, 0b11)?;
    let m = r.count(MAX_ROWS)?;
    let candidates: Vec<usize> =
        (0..n).filter(|&i| flags[i] & 0b11 == 0b11).collect();
    if candidates.len() != m {
        return None;
    }
    let mut indices = Vec::with_capacity(m);
    for &row in &candidates {
        let path = r.string()?;
        if !contains_scheme_sep(data, path) {
            indices.push(row as u32);
        }
    }
    r.finish()?;
    let mut out = Vec::with_capacity(4 + indices.len() * 4);
    push_indices(&mut out, &indices);
    Some(out)
}

/// Mode 3: applyPanelComparison's row decision —
/// `paths = rows.mapNotNull { it.source?.path }`, invalid when paths is
/// empty, any row is not selectable, or (for a transfer) any row is not
/// transferable. Only indices cross back; Kotlin reads the paths.
fn panel_validate(data: &[u8], move_code: i32) -> Option<Vec<u8>> {
    if !(0..=2).contains(&move_code) {
        return None;
    }
    let mut r = Reader::new(data);
    let n = r.count(MAX_ROWS)?;
    let flags = r.flags(n, 0b111)?;
    r.finish()?;
    let mut indices = Vec::with_capacity(n);
    let mut valid = true;
    for (i, &f) in flags.iter().enumerate() {
        if f & 0b001 != 0 {
            indices.push(i as u32);
        }
        if f & 0b010 == 0 || (move_code != 0 && f & 0b100 == 0) {
            valid = false;
        }
    }
    if indices.is_empty() {
        valid = false;
    }
    let mut out = Vec::with_capacity(8 + indices.len() * 4);
    push_u32(&mut out, u32::from(valid));
    push_indices(&mut out, &indices);
    Some(out)
}

/// java.io.File(path).parent on Unix, compared against `target` without
/// allocating a File per row: normalize (collapse duplicate slashes,
/// drop a trailing slash unless the path is the root), then the parent
/// is everything before the last slash, "/" for a direct child of the
/// root, and null for a bare name, "" and "/".
fn parent_equals(data: &[u8], path: StrRef, target: StrRef, scratch: &mut Vec<u16>) -> bool {
    scratch.clear();
    let mut prev_slash = false;
    for i in 0..path.1 {
        let c = unit(data, path, i);
        if c == SLASH {
            if prev_slash {
                continue;
            }
            prev_slash = true;
        } else {
            prev_slash = false;
        }
        scratch.push(c);
    }
    if scratch.len() > 1 && scratch[scratch.len() - 1] == SLASH {
        scratch.pop();
    }
    let prefix = usize::from(scratch.first() == Some(&SLASH));
    if scratch.len() <= prefix {
        return false; // parent is null, never equal to a String target
    }
    let parent: &[u16] = match scratch.iter().rposition(|&c| c == SLASH) {
        Some(at) if at >= prefix => &scratch[..at],
        Some(_) if prefix > 0 => &scratch[..prefix],
        _ => return false,
    };
    parent.len() == target.1
        && parent.iter().enumerate().all(|(i, &c)| c == unit(data, target, i))
}

/// Mode 4: applyRename's guard `changes.any { it.item.parentPath !=
/// pane.path }`, reporting the full mismatch count and first index.
fn rename_guard(data: &[u8]) -> Option<Vec<u8>> {
    let mut r = Reader::new(data);
    let target = r.string()?;
    let paths = r.list(MAX_ROWS)?;
    r.finish()?;
    let mut scratch: Vec<u16> = Vec::new();
    let mut mismatches: u32 = 0;
    let mut first: i32 = -1;
    for (i, &path) in paths.iter().enumerate() {
        if !parent_equals(data, path, target, &mut scratch) {
            mismatches += 1;
            if first < 0 {
                first = i as i32;
            }
        }
    }
    let mut out = Vec::with_capacity(8);
    push_u32(&mut out, mismatches);
    out.extend_from_slice(&first.to_le_bytes());
    Some(out)
}

/// Mode 5: first-occurrence indices, so conflictsAt can stat each
/// distinct destination name once and still report conflicts in the
/// original order, duplicates included.
fn dedupe(data: &[u8]) -> Option<Vec<u8>> {
    let mut r = Reader::new(data);
    let names = r.list(MAX_ROWS)?;
    r.finish()?;
    let mut seen = StrSet::new(data, names.len());
    let mut indices = Vec::with_capacity(names.len());
    for (i, &name) in names.iter().enumerate() {
        if seen.insert(name) {
            indices.push(i as u32);
        }
    }
    let mut out = Vec::with_capacity(4 + indices.len() * 4);
    push_indices(&mut out, &indices);
    Some(out)
}

/// Mode 6: toggleSelect's set transition. `found` tells Kotlin whether
/// the path was removed (1) or must be appended (0); indices are the
/// surviving selection in its existing order.
fn toggle(data: &[u8]) -> Option<Vec<u8>> {
    let mut r = Reader::new(data);
    let selected = r.list(MAX_ROWS)?;
    let path = r.string()?;
    r.finish()?;
    let mut seen = StrSet::new(data, selected.len());
    let mut indices = Vec::with_capacity(selected.len());
    let mut found = false;
    for (i, &s) in selected.iter().enumerate() {
        if units_eq(data, s, path) {
            found = true;
        } else if seen.insert(s) {
            indices.push(i as u32);
        }
    }
    let mut out = Vec::with_capacity(8 + indices.len() * 4);
    push_u32(&mut out, u32::from(found));
    push_indices(&mut out, &indices);
    Some(out)
}

/// ExplorerState.directionOf: 0 NONE, 1 FORWARD, 2 BACK, 3 JUMP
/// (NavDirection ordinals).
fn direction_of(data: &[u8], from: StrRef, to: StrRef) -> u8 {
    if units_eq(data, from, to) {
        0
    } else if starts_with_trimmed_slash(data, to, from) {
        1
    } else if starts_with_trimmed_slash(data, from, to) || (to.1 == 1 && unit(data, to, 0) == SLASH)
    {
        2
    } else {
        3
    }
}

/// ExplorerState.childTowards(ancestor, descendant): the direct child
/// of `ancestor` on the way to `descendant`, or None. Appends the
/// constructed units to `out` and returns their count.
fn child_towards(data: &[u8], ancestor: StrRef, descendant: StrRef, out: &mut Vec<u8>) -> Option<usize> {
    let base = trim_end_slash_len(data, ancestor);
    // descendant must start with base + '/' and have something after it.
    if descendant.1 <= base + 1
        || data[descendant.0..descendant.0 + base * 2] != data[ancestor.0..ancestor.0 + base * 2]
        || unit(data, descendant, base) != SLASH
    {
        return None;
    }
    let rest_start = base + 1;
    let mut segment_end = rest_start;
    while segment_end < descendant.1 && unit(data, descendant, segment_end) != SLASH {
        segment_end += 1;
    }
    out.extend_from_slice(&data[ancestor.0..ancestor.0 + base * 2]);
    out.extend_from_slice(&SLASH.to_le_bytes());
    out.extend_from_slice(
        &data[descendant.0 + rest_start * 2..descendant.0 + segment_end * 2],
    );
    Some(base + 1 + (segment_end - rest_start))
}

fn take_last(list: &mut Vec<StrRef>) {
    if list.len() > HISTORY_CAP {
        let excess = list.len() - HISTORY_CAP;
        list.drain(..excess);
    }
}

/// Mode 7: navigate()'s pure transition — direction field, cameFrom
/// and the new NavHistory — exactly as ExplorerState defines them:
/// same path keeps history and reports NONE; initial/refresh report
/// NONE but still move history; visit pushes `from` and clears
/// forward; back/forward shuttle `from` between the stacks; every
/// stack is capped at the last 64 entries.
fn nav_transition(data: &[u8]) -> Option<Vec<u8>> {
    let mut r = Reader::new(data);
    let from = r.string()?;
    let to = r.string()?;
    let op = r.u8()?;
    let flags = r.u8()?;
    if op > 3 || flags & !0b11 != 0 {
        return None;
    }
    let back = r.list(MAX_HISTORY)?;
    let forward = r.list(MAX_HISTORY)?;
    r.finish()?;

    let same_path = units_eq(data, from, to);
    let dir = direction_of(data, from, to);
    let direction_field = if flags != 0 || same_path { 0 } else { dir };

    let mut new_back = back;
    let mut new_forward = forward;
    if !same_path {
        match op {
            0 => {
                // NavHistory.visit (from != to here by same_path check)
                new_back.push(from);
                take_last(&mut new_back);
                new_forward.clear();
            }
            1 => {
                new_back.pop();
                new_forward.push(from);
                take_last(&mut new_forward);
            }
            2 => {
                new_back.push(from);
                take_last(&mut new_back);
                new_forward.pop();
            }
            _ => {}
        }
    }

    let mut out = Vec::new();
    out.push(direction_field);
    // cameFrom is only set when navigating back to an ancestor.
    let mut came_from: Vec<u8> = Vec::new();
    let came_len = if !same_path && dir == 2 {
        child_towards(data, to, from, &mut came_from)
    } else {
        None
    };
    match came_len {
        Some(len) => {
            out.extend_from_slice(&(len as i32).to_le_bytes());
            out.extend_from_slice(&came_from);
        }
        None => out.extend_from_slice(&(-1i32).to_le_bytes()),
    }
    push_u32(&mut out, new_back.len() as u32);
    for &s in &new_back {
        push_string(&mut out, data, s);
    }
    push_u32(&mut out, new_forward.len() as u32);
    for &s in &new_forward {
        push_string(&mut out, data, s);
    }
    Some(out)
}

/// Mode 8: NavHistory.outsideStorages(home) for navigateUp from a
/// remote pane: local history entries newest-first, then home,
/// de-duplicated keeping first occurrences. Home is reported as the
/// sentinel index back.len().
fn outside_storages(data: &[u8]) -> Option<Vec<u8>> {
    let mut r = Reader::new(data);
    let home = r.string()?;
    let back = r.list(MAX_HISTORY)?;
    r.finish()?;
    let mut seen = StrSet::new(data, back.len() + 1);
    let mut indices = Vec::with_capacity(back.len() + 1);
    for (i, &entry) in back.iter().enumerate().rev() {
        if !starts_with(data, entry, REMOTE_PREFIX) && seen.insert(entry) {
            indices.push(i as u32);
        }
    }
    if seen.insert(home) {
        indices.push(back.len() as u32);
    }
    let mut out = Vec::with_capacity(4 + indices.len() * 4);
    push_indices(&mut out, &indices);
    Some(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn u32b(out: &mut Vec<u8>, n: u32) {
        out.extend_from_slice(&n.to_le_bytes());
    }
    fn s(out: &mut Vec<u8>, value: &str) {
        let units: Vec<u16> = value.encode_utf16().collect();
        u32b(out, units.len() as u32);
        for u in units {
            out.extend_from_slice(&u.to_le_bytes());
        }
    }
    fn su(out: &mut Vec<u8>, units: &[u16]) {
        u32b(out, units.len() as u32);
        for u in units {
            out.extend_from_slice(&u.to_le_bytes());
        }
    }
    fn list(out: &mut Vec<u8>, values: &[&str]) {
        u32b(out, values.len() as u32);
        for v in values {
            s(out, v);
        }
    }
    fn run(mode: i32, b: i32, packet: &[u8]) -> Vec<u8> {
        process(packet, mode, b).expect("packet should be accepted")
    }
    fn indices(bytes: &[u8]) -> Vec<u32> {
        assert_eq!(bytes.len() % 4, 0);
        let words: Vec<u32> = bytes
            .chunks_exact(4)
            .map(|c| u32::from_le_bytes([c[0], c[1], c[2], c[3]]))
            .collect();
        assert_eq!(words[0] as usize, words.len() - 1, "count must match payload");
        words[1..].to_vec()
    }
    fn words(bytes: &[u8]) -> Vec<u32> {
        assert_eq!(bytes.len() % 4, 0);
        bytes
            .chunks_exact(4)
            .map(|c| u32::from_le_bytes([c[0], c[1], c[2], c[3]]))
            .collect()
    }

    struct Lcg(u64);
    impl Lcg {
        fn next(&mut self) -> u64 {
            self.0 = self
                .0
                .wrapping_mul(6364136223846793005)
                .wrapping_add(1442695040888963407);
            self.0 >> 33
        }
        fn pick<'x, T>(&mut self, items: &'x [T]) -> &'x T {
            &items[(self.next() as usize) % items.len()]
        }
        fn below(&mut self, n: usize) -> usize {
            (self.next() as usize) % n
        }
    }

    const PIECES: &[&str] = &[
        "a", "b", "/a", "/a/b", "/storage/emulated/0/DCIM", "remote://srv/photos",
        "فایل", "می\u{200c}خواهم.txt", "", "/", "x://y", "a/", "عکس ۱۲۳.jpg",
        ".hidden", "remote://", "remote:/x",
    ];

    fn random_list(rng: &mut Lcg, max: usize) -> Vec<&'static str> {
        let n = rng.below(max + 1);
        (0..n).map(|_| *rng.pick(PIECES)).collect()
    }

    #[test]
    fn minus_basic_order_and_duplicates() {
        let mut p = Vec::new();
        list(&mut p, &["/a", "/b", "/c", "/b", "/d"]);
        list(&mut p, &["/b", "/x", "/b"]);
        assert_eq!(indices(&run(1, 0, &p)), vec![0, 2, 4]);
    }

    #[test]
    fn minus_empty_and_all_removed() {
        let mut p = Vec::new();
        list(&mut p, &[]);
        list(&mut p, &["/a"]);
        assert_eq!(indices(&run(1, 0, &p)), Vec::<u32>::new());
        let mut p = Vec::new();
        list(&mut p, &["/a", "/a"]);
        list(&mut p, &["/a"]);
        assert_eq!(indices(&run(1, 0, &p)), Vec::<u32>::new());
    }

    #[test]
    fn minus_persian_zwnj_and_lone_surrogates() {
        let lone: &[u16] = &[0xD800, 'x' as u16];
        let lone2: &[u16] = &[0xDC00, 'x' as u16];
        let mut p = Vec::new();
        u32b(&mut p, 4);
        s(&mut p, "می\u{200c}خواهم");
        su(&mut p, lone);
        su(&mut p, lone2);
        s(&mut p, "می\u{200c}خواهم");
        u32b(&mut p, 1);
        su(&mut p, lone);
        // ZWNJ name kept once, lone high surrogate removed, lone low kept:
        // surrogates are compared as units, never decoded.
        assert_eq!(indices(&run(1, 0, &p)), vec![0, 2]);
    }

    #[test]
    fn minus_matches_reference_on_random_lists() {
        let mut rng = Lcg(0x5eed_0001);
        for _ in 0..300 {
            let selected = random_list(&mut rng, 24);
            let completed = random_list(&mut rng, 24);
            let mut p = Vec::new();
            list(&mut p, &selected);
            list(&mut p, &completed);
            let mut expected = Vec::new();
            for (i, v) in selected.iter().enumerate() {
                if selected[..i].contains(v) || completed.contains(v) {
                    continue;
                }
                expected.push(i as u32);
            }
            assert_eq!(indices(&run(1, 0, &p)), expected, "{selected:?} - {completed:?}");
        }
    }

    #[test]
    fn minus_large_similar_prefixes() {
        let selected: Vec<String> = (0..5000).map(|i| format!("/storage/emulated/0/f{i}")).collect();
        let completed: Vec<String> = (0..5000).step_by(2).map(|i| format!("/storage/emulated/0/f{i}")).collect();
        let mut p = Vec::new();
        u32b(&mut p, selected.len() as u32);
        for v in &selected {
            s(&mut p, v);
        }
        u32b(&mut p, completed.len() as u32);
        for v in &completed {
            s(&mut p, v);
        }
        let got = indices(&run(1, 0, &p));
        assert_eq!(got.len(), 2500);
        assert!(got.iter().all(|i| i % 2 == 1));
        assert_eq!(got[0], 1);
        assert_eq!(got[2499], 4999);
    }

    #[test]
    fn stats_eligible_flags_and_scheme() {
        // rows: dir+read local, file, dir unreadable, dir+read remote,
        // dir+read with :// later in path, dir only, read only, neither
        let flags: [u8; 8] = [0b11, 0b10, 0b01, 0b11, 0b11, 0b01, 0b10, 0b00];
        let mut p = Vec::new();
        u32b(&mut p, 8);
        p.extend_from_slice(&flags);
        u32b(&mut p, 3);
        s(&mut p, "/storage/emulated/0/DCIM");
        s(&mut p, "remote://srv/photos");
        s(&mut p, "/a/b://c");
        assert_eq!(indices(&run(2, 0, &p)), vec![0]);
    }

    #[test]
    fn stats_eligible_empty_and_colon_edge_cases() {
        let mut p = Vec::new();
        u32b(&mut p, 0);
        u32b(&mut p, 0);
        assert_eq!(indices(&run(2, 0, &p)), Vec::<u32>::new());
        // ":/" and "://" alone: only the full three units exclude.
        let mut p = Vec::new();
        u32b(&mut p, 3);
        p.extend_from_slice(&[0b11, 0b11, 0b11]);
        u32b(&mut p, 3);
        s(&mut p, "/a:/b");
        s(&mut p, "://");
        s(&mut p, "/پوشه/زیر");
        assert_eq!(indices(&run(2, 0, &p)), vec![0, 2]);
    }

    #[test]
    fn stats_rejects_candidate_count_mismatch_and_bad_flags() {
        let mut p = Vec::new();
        u32b(&mut p, 2);
        p.extend_from_slice(&[0b11, 0b11]);
        u32b(&mut p, 1); // claims one candidate, flags say two
        s(&mut p, "/a");
        assert!(process(&p, 2, 0).is_none());
        let mut p = Vec::new();
        u32b(&mut p, 1);
        p.push(0b100); // unknown bit
        u32b(&mut p, 0);
        assert!(process(&p, 2, 0).is_none());
    }

    #[test]
    fn stats_matches_reference_on_random_rows() {
        let mut rng = Lcg(0x5eed_0002);
        for _ in 0..200 {
            let n = rng.below(30);
            let flags: Vec<u8> = (0..n).map(|_| rng.below(4) as u8).collect();
            let paths: Vec<&str> = (0..n).map(|_| *rng.pick(PIECES)).collect();
            let mut p = Vec::new();
            u32b(&mut p, n as u32);
            p.extend_from_slice(&flags);
            let candidates: Vec<usize> = (0..n).filter(|&i| flags[i] == 0b11).collect();
            u32b(&mut p, candidates.len() as u32);
            for &i in &candidates {
                s(&mut p, paths[i]);
            }
            let expected: Vec<u32> = candidates
                .iter()
                .filter(|&&i| !paths[i].contains("://"))
                .map(|&i| i as u32)
                .collect();
            assert_eq!(indices(&run(2, 0, &p)), expected);
        }
    }

    #[test]
    fn panel_validate_move_copy_and_select_only() {
        // rows: ok, target-only (no source, unselectable), same
        // (selectable, not transferable), pending (unselectable)
        let flags: [u8; 4] = [0b111, 0b000, 0b011, 0b001];
        let mut p = Vec::new();
        u32b(&mut p, 4);
        p.extend_from_slice(&flags);
        // move: unselectable rows invalidate; indices still reported
        assert_eq!(words(&run(3, 2, &p)), vec![0, 3, 0, 2, 3]);
        assert_eq!(words(&run(3, 1, &p)), vec![0, 3, 0, 2, 3]);
        assert_eq!(words(&run(3, 0, &p)), vec![0, 3, 0, 2, 3]);
        // all selectable but one SAME: valid for select-only, not transfer
        let mut p = Vec::new();
        u32b(&mut p, 2);
        p.extend_from_slice(&[0b111, 0b011]);
        assert_eq!(words(&run(3, 0, &p)), vec![1, 2, 0, 1]);
        assert_eq!(words(&run(3, 1, &p)), vec![0, 2, 0, 1]);
        assert_eq!(words(&run(3, 2, &p)), vec![0, 2, 0, 1]);
        // empty rows: paths empty -> invalid
        let mut p = Vec::new();
        u32b(&mut p, 0);
        assert_eq!(words(&run(3, 0, &p)), vec![0, 0]);
        // bad move code / bad flag bit
        assert!(process(&p, 3, 3).is_none());
        assert!(process(&p, 3, -1).is_none());
        let mut p = Vec::new();
        u32b(&mut p, 1);
        p.push(0b1000);
        assert!(process(&p, 3, 0).is_none());
    }

    #[test]
    fn panel_matches_reference_on_random_rows() {
        let mut rng = Lcg(0x5eed_0003);
        for _ in 0..300 {
            let n = rng.below(30);
            let flags: Vec<u8> = (0..n).map(|_| rng.below(8) as u8).collect();
            let move_code = rng.below(3) as i32;
            let mut p = Vec::new();
            u32b(&mut p, n as u32);
            p.extend_from_slice(&flags);
            let paths: Vec<u32> =
                (0..n).filter(|&i| flags[i] & 1 != 0).map(|i| i as u32).collect();
            let valid = !paths.is_empty()
                && flags.iter().all(|f| f & 0b010 != 0 && (move_code == 0 || f & 0b100 != 0));
            let mut expected = vec![u32::from(valid), paths.len() as u32];
            expected.extend_from_slice(&paths);
            assert_eq!(words(&run(3, move_code, &p)), expected);
        }
    }

    fn rename_packet(target: &str, paths: &[&str]) -> Vec<u8> {
        let mut p = Vec::new();
        s(&mut p, target);
        list(&mut p, paths);
        p
    }

    #[test]
    fn rename_guard_java_parent_table() {
        // (path, targetDir, parent == target) per java.io.File.parent
        let cases: &[(&str, &str, bool)] = &[
            ("/a/b/c.txt", "/a/b", true),
            ("/a/b/c.txt", "/a", false),
            ("/a", "/", true),
            ("/", "/", false),       // parent of root is null
            ("a/b", "a", true),
            ("a", "", false),        // parent of bare name is null
            ("", "", false),
            ("/a/b/", "/a", true),   // trailing slash normalized away
            ("/a//b//c", "/a/b", true), // duplicate slashes collapsed
            ("//a//b", "/a", true),
            ("///", "/", false),     // normalizes to root, parent null
            ("a//", "", false),      // normalizes to "a", parent null
            ("/a/b/..", "/a/b", true), // lexical only, no dot resolution
            ("remote://id/x", "remote:/id", true), // File mangles URIs too
            ("/پوشه/فایل.txt", "/پوشه", true),
            ("/a/b", "/a/", false),  // target compared verbatim
            ("/a/b", "/a/b", false),
        ];
        for (path, target, ok) in cases {
            let out = run(4, 0, &rename_packet(target, &[path]));
            let expected: Vec<u32> = if *ok { vec![0, u32::MAX] } else { vec![1, 0] };
            assert_eq!(words(&out), expected, "path={path:?} target={target:?}");
        }
    }

    #[test]
    fn rename_guard_counts_and_first() {
        let p = rename_packet("/a", &["/a/x", "/b/y", "/a/z", "bare", "/a/w"]);
        assert_eq!(words(&run(4, 0, &p)), vec![2, 1]);
        let p = rename_packet("/a", &[]);
        assert_eq!(words(&run(4, 0, &p)), vec![0, u32::MAX]);
    }

    #[test]
    fn dedupe_first_occurrences() {
        let mut p = Vec::new();
        list(&mut p, &["x.jpg", "y.jpg", "x.jpg", "عکس.jpg", "y.jpg", "عکس.jpg"]);
        assert_eq!(indices(&run(5, 0, &p)), vec![0, 1, 3]);
        let mut p = Vec::new();
        list(&mut p, &[]);
        assert_eq!(indices(&run(5, 0, &p)), Vec::<u32>::new());
    }

    #[test]
    fn dedupe_matches_reference_on_random_names() {
        let mut rng = Lcg(0x5eed_0004);
        for _ in 0..300 {
            let names = random_list(&mut rng, 24);
            let mut p = Vec::new();
            list(&mut p, &names);
            let expected: Vec<u32> = (0..names.len())
                .filter(|&i| !names[..i].contains(&names[i]))
                .map(|i| i as u32)
                .collect();
            assert_eq!(indices(&run(5, 0, &p)), expected);
        }
    }

    #[test]
    fn toggle_remove_append_and_duplicates() {
        let mut p = Vec::new();
        list(&mut p, &["/a", "/b", "/c"]);
        s(&mut p, "/b");
        assert_eq!(words(&run(6, 0, &p)), vec![1, 2, 0, 2]);
        let mut p = Vec::new();
        list(&mut p, &["/a", "/b"]);
        s(&mut p, "/z");
        assert_eq!(words(&run(6, 0, &p)), vec![0, 2, 0, 1]);
        let mut p = Vec::new();
        list(&mut p, &[]);
        s(&mut p, "/a");
        assert_eq!(words(&run(6, 0, &p)), vec![0, 0]);
        // duplicate entries collapse like the Kotlin set copy does
        let mut p = Vec::new();
        list(&mut p, &["/a", "/a", "/b", "/b"]);
        s(&mut p, "/b");
        assert_eq!(words(&run(6, 0, &p)), vec![1, 1, 0]);
    }

    #[test]
    fn toggle_matches_reference_on_random_selections() {
        let mut rng = Lcg(0x5eed_0005);
        for _ in 0..300 {
            let selected = random_list(&mut rng, 24);
            let path = *rng.pick(PIECES);
            let mut p = Vec::new();
            list(&mut p, &selected);
            s(&mut p, path);
            let mut expected = vec![u32::from(selected.contains(&path))];
            let kept: Vec<u32> = (0..selected.len())
                .filter(|&i| selected[i] != path && !selected[..i].contains(&selected[i]))
                .map(|i| i as u32)
                .collect();
            expected.push(kept.len() as u32);
            expected.extend_from_slice(&kept);
            assert_eq!(words(&run(6, 0, &p)), expected);
        }
    }

    struct NavOut {
        direction: u8,
        came_from: Option<String>,
        back: Vec<String>,
        forward: Vec<String>,
    }

    fn parse_nav(bytes: &[u8]) -> NavOut {
        let mut pos = 0usize;
        let direction = bytes[pos];
        pos += 1;
        let read_i32 = |pos: &mut usize| -> i32 {
            let v = i32::from_le_bytes(bytes[*pos..*pos + 4].try_into().unwrap());
            *pos += 4;
            v
        };
        let read_string = |pos: &mut usize| -> String {
            let len = read_i32(pos) as usize;
            let units: Vec<u16> = (0..len)
                .map(|i| u16::from_le_bytes(bytes[*pos + i * 2..*pos + i * 2 + 2].try_into().unwrap()))
                .collect();
            *pos += len * 2;
            String::from_utf16(&units).unwrap()
        };
        let came_len = read_i32(&mut pos);
        let came_from = if came_len < 0 {
            None
        } else {
            let units: Vec<u16> = (0..came_len as usize)
                .map(|i| u16::from_le_bytes(bytes[pos + i * 2..pos + i * 2 + 2].try_into().unwrap()))
                .collect();
            pos += came_len as usize * 2;
            Some(String::from_utf16(&units).unwrap())
        };
        let read_list = |pos: &mut usize| -> Vec<String> {
            let n = read_i32(pos) as usize;
            (0..n).map(|_| read_string(pos)).collect()
        };
        let back = read_list(&mut pos);
        let forward = read_list(&mut pos);
        assert_eq!(pos, bytes.len(), "nav output must be consumed exactly");
        NavOut { direction, came_from, back, forward }
    }

    fn nav_packet(
        from: &str,
        to: &str,
        op: u8,
        flags: u8,
        back: &[&str],
        forward: &[&str],
    ) -> Vec<u8> {
        let mut p = Vec::new();
        s(&mut p, from);
        s(&mut p, to);
        p.push(op);
        p.push(flags);
        list(&mut p, back);
        list(&mut p, forward);
        p
    }

    #[test]
    fn nav_visit_forward_direction_and_history() {
        let out = parse_nav(&run(7, 0, &nav_packet("/a", "/a/b", 0, 0, &["/"], &["/x"])));
        assert_eq!(out.direction, 1); // FORWARD
        assert_eq!(out.came_from, None);
        assert_eq!(out.back, vec!["/", "/a"]);
        assert_eq!(out.forward, Vec::<String>::new()); // visit clears forward
    }

    #[test]
    fn nav_back_direction_came_from_and_stacks() {
        let out = parse_nav(&run(
            7,
            0,
            &nav_packet("/a/b/c", "/a", 1, 0, &["/", "/a"], &[]),
        ));
        assert_eq!(out.direction, 2); // BACK
        assert_eq!(out.came_from.as_deref(), Some("/a/b"));
        assert_eq!(out.back, vec!["/"]);
        assert_eq!(out.forward, vec!["/a/b/c"]);
    }

    #[test]
    fn nav_forward_op_and_jump_and_root() {
        let out = parse_nav(&run(7, 0, &nav_packet("/a", "/a/b", 2, 0, &["/"], &["/a/b"])));
        assert_eq!(out.direction, 1);
        assert_eq!(out.back, vec!["/", "/a"]);
        assert_eq!(out.forward, Vec::<String>::new());
        // unrelated folders jump; history still records the visit
        let out = parse_nav(&run(7, 0, &nav_packet("/a/b", "/x/y", 0, 0, &[], &[])));
        assert_eq!(out.direction, 3); // JUMP
        assert_eq!(out.came_from, None);
        assert_eq!(out.back, vec!["/a/b"]);
        // going to "/" is BACK even from a remote-looking path
        let out = parse_nav(&run(7, 0, &nav_packet("remote://id/a", "/", 0, 0, &[], &[])));
        assert_eq!(out.direction, 2);
        assert_eq!(out.came_from, None); // childTowards("/", remote) is null
        // from "/" everything absolute is FORWARD (trimEnd gives "")
        let out = parse_nav(&run(7, 0, &nav_packet("/", "/a", 0, 0, &[], &[])));
        assert_eq!(out.direction, 1);
        // sibling with shared prefix is not a child: "/ab" vs "/a"
        let out = parse_nav(&run(7, 0, &nav_packet("/a", "/ab", 0, 0, &[], &[])));
        assert_eq!(out.direction, 3);
        // trailing slash on destination still counts as forward
        let out = parse_nav(&run(7, 0, &nav_packet("/a", "/a/", 0, 0, &[], &[])));
        assert_eq!(out.direction, 1);
    }

    #[test]
    fn nav_same_path_initial_refresh_and_none_op() {
        // same path: NONE, history untouched whatever the op
        let out = parse_nav(&run(7, 0, &nav_packet("/a", "/a", 1, 0, &["/"], &["/a/b"])));
        assert_eq!(out.direction, 0);
        assert_eq!(out.back, vec!["/"]);
        assert_eq!(out.forward, vec!["/a/b"]);
        // initial / refresh: direction NONE but history still moves
        for flags in [1u8, 2, 3] {
            let out = parse_nav(&run(7, 0, &nav_packet("/a/b", "/a", 0, flags, &[], &["/z"])));
            assert_eq!(out.direction, 0, "flags={flags}");
            assert_eq!(out.back, vec!["/a/b"]);
            assert_eq!(out.forward, Vec::<String>::new());
            // cameFrom follows the raw direction, not the field
            assert_eq!(out.came_from.as_deref(), Some("/a/b"));
        }
        // HistoryOp.NONE: stacks unchanged, direction still computed
        let out = parse_nav(&run(7, 0, &nav_packet("/a", "/a/b", 3, 0, &["/"], &["/x"])));
        assert_eq!(out.direction, 1);
        assert_eq!(out.back, vec!["/"]);
        assert_eq!(out.forward, vec!["/x"]);
    }

    #[test]
    fn nav_history_capped_at_last_64() {
        let back: Vec<String> = (0..70).map(|i| format!("/d{i}")).collect();
        let back_refs: Vec<&str> = back.iter().map(|v| v.as_str()).collect();
        let out = parse_nav(&run(7, 0, &nav_packet("/cur", "/next", 0, 0, &back_refs, &[])));
        assert_eq!(out.back.len(), 64);
        assert_eq!(out.back[0], "/d7");
        assert_eq!(out.back[63], "/cur");
        // afterBack caps the forward stack the same way
        let forward: Vec<String> = (0..70).map(|i| format!("/f{i}")).collect();
        let fwd_refs: Vec<&str> = forward.iter().map(|v| v.as_str()).collect();
        let out = parse_nav(&run(7, 0, &nav_packet("/cur", "/prev", 1, 0, &["/prev"], &fwd_refs)));
        assert_eq!(out.forward.len(), 64);
        assert_eq!(out.forward[63], "/cur");
        assert_eq!(out.back, Vec::<String>::new());
    }

    #[test]
    fn nav_persian_paths_round_trip() {
        let out = parse_nav(&run(
            7,
            0,
            &nav_packet("/حافظه/عکس\u{200c}ها/۱۴۰۳", "/حافظه", 1, 0, &["/حافظه"], &[]),
        ));
        assert_eq!(out.direction, 2);
        assert_eq!(out.came_from.as_deref(), Some("/حافظه/عکس\u{200c}ها"));
        assert_eq!(out.forward, vec!["/حافظه/عکس\u{200c}ها/۱۴۰۳"]);
    }

    // Reference transcription of ExplorerState.kt for parity fuzzing.
    fn ref_direction(from: &str, to: &str) -> u8 {
        if from == to {
            0
        } else if to.starts_with(&format!("{}/", from.trim_end_matches('/'))) {
            1
        } else if from.starts_with(&format!("{}/", to.trim_end_matches('/'))) || to == "/" {
            2
        } else {
            3
        }
    }
    fn ref_child_towards(ancestor: &str, descendant: &str) -> Option<String> {
        let base = ancestor.trim_end_matches('/');
        let rest = descendant.strip_prefix(&format!("{base}/"))?;
        if rest.is_empty() {
            return None;
        }
        Some(format!("{base}/{}", rest.split('/').next().unwrap()))
    }
    fn ref_take_last(mut list: Vec<String>) -> Vec<String> {
        if list.len() > 64 {
            list.drain(..list.len() - 64);
        }
        list
    }

    #[test]
    fn nav_matches_reference_on_random_transitions() {
        const PATHS: &[&str] = &[
            "/", "/a", "/a/b", "/a/b/c", "/ab", "/x", "/x/y", "", "/a/", "//a",
            "remote://id/a", "remote://id", "/پوشه", "/پوشه/زیر", "relative", "relative/sub",
        ];
        let mut rng = Lcg(0x5eed_0006);
        for _ in 0..600 {
            let from = *rng.pick(PATHS);
            let to = *rng.pick(PATHS);
            let op = rng.below(4) as u8;
            let flags = rng.below(4) as u8;
            let back: Vec<&str> = (0..rng.below(70)).map(|_| *rng.pick(PATHS)).collect();
            let forward: Vec<&str> = (0..rng.below(70)).map(|_| *rng.pick(PATHS)).collect();
            let out = parse_nav(&run(7, 0, &nav_packet(from, to, op, flags, &back, &forward)));

            let same = from == to;
            let dir = ref_direction(from, to);
            assert_eq!(out.direction, if flags != 0 || same { 0 } else { dir },
                "from={from:?} to={to:?} op={op} flags={flags}");
            let expected_came = if !same && dir == 2 {
                ref_child_towards(to, from)
            } else {
                None
            };
            assert_eq!(out.came_from, expected_came, "from={from:?} to={to:?}");
            let (mut eback, mut eforward): (Vec<String>, Vec<String>) = (
                back.iter().map(|v| v.to_string()).collect(),
                forward.iter().map(|v| v.to_string()).collect(),
            );
            if !same {
                match op {
                    0 => {
                        eback.push(from.to_string());
                        eback = ref_take_last(eback);
                        eforward.clear();
                    }
                    1 => {
                        eback.pop();
                        eforward.push(from.to_string());
                        eforward = ref_take_last(eforward);
                    }
                    2 => {
                        eback.push(from.to_string());
                        eback = ref_take_last(eback);
                        eforward.pop();
                    }
                    _ => {}
                }
            }
            assert_eq!(out.back, eback, "from={from:?} to={to:?} op={op}");
            assert_eq!(out.forward, eforward, "from={from:?} to={to:?} op={op}");
        }
    }

    #[test]
    fn nav_rejects_bad_op_flags_and_oversized_history() {
        assert!(process(&nav_packet("/a", "/b", 4, 0, &[], &[]), 7, 0).is_none());
        assert!(process(&nav_packet("/a", "/b", 0, 0b100, &[], &[]), 7, 0).is_none());
        let many: Vec<&str> = vec!["/a"; 129];
        assert!(process(&nav_packet("/a", "/b", 0, 0, &many, &[]), 7, 0).is_none());
        let max_ok: Vec<&str> = vec!["/a"; 128];
        assert!(process(&nav_packet("/a", "/b", 0, 0, &max_ok, &[]), 7, 0).is_some());
    }

    #[test]
    fn outside_storages_order_remote_filter_and_home() {
        let mut p = Vec::new();
        s(&mut p, "/storage/emulated/0");
        list(&mut p, &["/a", "remote://id/x", "/b", "/a", "remote://id/y"]);
        // newest local first, duplicates dropped, home last (index 5)
        assert_eq!(indices(&run(8, 0, &p)), vec![3, 2, 5]);
        // home already in history: not repeated
        let mut p = Vec::new();
        s(&mut p, "/a");
        list(&mut p, &["/b", "/a"]);
        assert_eq!(indices(&run(8, 0, &p)), vec![1, 0]);
        // empty history: just home
        let mut p = Vec::new();
        s(&mut p, "/home");
        list(&mut p, &[]);
        assert_eq!(indices(&run(8, 0, &p)), vec![0]);
        // "remote:/x" is not remote (single slash), "remote://" is
        let mut p = Vec::new();
        s(&mut p, "/home");
        list(&mut p, &["remote:/x", "remote://"]);
        assert_eq!(indices(&run(8, 0, &p)), vec![0, 2]);
    }

    #[test]
    fn outside_matches_reference_on_random_history() {
        let mut rng = Lcg(0x5eed_0007);
        for _ in 0..300 {
            let home = *rng.pick(PIECES);
            let back = random_list(&mut rng, 20);
            let mut p = Vec::new();
            s(&mut p, home);
            list(&mut p, &back);
            let mut expected: Vec<u32> = Vec::new();
            let mut seen: Vec<&str> = Vec::new();
            for (i, v) in back.iter().enumerate().rev() {
                if !v.starts_with("remote://") && !seen.contains(v) {
                    seen.push(v);
                    expected.push(i as u32);
                }
            }
            if !seen.contains(&home) {
                expected.push(back.len() as u32);
            }
            assert_eq!(indices(&run(8, 0, &p)), expected, "home={home:?} back={back:?}");
        }
    }

    #[test]
    fn malformed_packets_fall_back() {
        // unknown mode / nonzero b where b must be zero
        let mut p = Vec::new();
        list(&mut p, &["/a"]);
        list(&mut p, &[]);
        assert!(process(&p, 0, 0).is_none());
        assert!(process(&p, 9, 0).is_none());
        assert!(process(&p, 1, 1).is_none());
        assert!(process(&p, -1, 0).is_none());
        // trailing byte
        let mut trailing = p.clone();
        trailing.push(0);
        assert!(process(&trailing, 1, 0).is_none());
        // truncated mid-string
        assert!(process(&p[..p.len() - 1], 1, 0).is_none());
        // empty packet for every mode
        for mode in 1..=8 {
            assert!(process(&[], mode, 0).is_none(), "mode {mode}");
        }
        // count above cap, even with no payload behind it
        let mut p = Vec::new();
        u32b(&mut p, (MAX_ROWS + 1) as u32);
        assert!(process(&p, 5, 0).is_none());
        // string length above cap
        let mut p = Vec::new();
        u32b(&mut p, 1);
        u32b(&mut p, (MAX_STRING + 1) as u32);
        assert!(process(&p, 5, 0).is_none());
        // declared string longer than the packet
        let mut p = Vec::new();
        u32b(&mut p, 1);
        u32b(&mut p, 100);
        p.extend_from_slice(&[0u8; 10]);
        assert!(process(&p, 5, 0).is_none());
        // negative-looking count (u32 max)
        let mut p = Vec::new();
        u32b(&mut p, u32::MAX);
        assert!(process(&p, 5, 0).is_none());
    }

    #[test]
    fn caps_accept_boundary_sizes() {
        // a single max-length string is accepted
        let big = "a".repeat(MAX_STRING);
        let mut p = Vec::new();
        u32b(&mut p, 2);
        s(&mut p, &big);
        s(&mut p, &big);
        assert_eq!(indices(&run(5, 0, &p)), vec![0]);
        // row cap boundary with tiny strings
        let mut p = Vec::new();
        u32b(&mut p, MAX_ROWS as u32);
        for _ in 0..MAX_ROWS {
            s(&mut p, "x");
        }
        assert_eq!(indices(&run(5, 0, &p)), vec![0]);
    }
}
