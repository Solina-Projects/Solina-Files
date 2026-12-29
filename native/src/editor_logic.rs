//! Bounded Rust engine for the text editor's pure logic (op 105).
//!
//! Sora's `CodeEditor` owns rendering, its async searcher/highlighting and
//! its internal undo stack; none of that is reproduced here. This engine
//! owns the planning arithmetic around it: mode 0 FIND (every
//! non-overlapping literal match with UTF-16 range and 0-based
//! line/column, normal/whole-word, case-sensitive or folded), mode 1
//! REPLACE_ALL (the exact resulting document plus first/last replaced
//! range; Kotlin applies it as one Sora replacement only after checking
//! the count against Sora's own matched-position count), mode 2 MAP
//! (batch offset <-> line/column with controller clamping), mode 3 WORD
//! (word range at offsets, ZWNJ/ZWJ word-internal so "می‌شود" is one
//! word), mode 4 HISTORY (undo/redo stack model: push with typing
//! coalescing and redo-tail truncation, undo, redo, cap eviction,
//! strictly verified against the document; Sora's stack stays
//! authoritative for the live view). Regex stays on the Sora path.
//!
//! Wiring: `toolBytes` op 105 -> [`process`]`(data, a, b)`, `a` = mode,
//! `b` = find/replace flags or the history entry cap. Packets are
//! little-endian; a text field is `u32 unit_count` + UTF-16LE units, so
//! lone surrogates, ZWNJ and CRLF survive exactly, and must be consumed
//! exactly. `None` means "run the existing Kotlin/Sora path" and covers
//! empty patterns, unknown modes/flags, malformed packets and all caps.

/// Document cap in UTF-16 units; matches `NativeTooling.MAX_CHARS`.
const MAX_TEXT_UNITS: usize = 8_000_000;
/// Search pattern cap in UTF-16 units.
const MAX_PATTERN_UNITS: usize = 4_096;
/// Replacement cap in UTF-16 units for one replace-all.
const MAX_REPLACEMENT_UNITS: usize = 1_000_000;
/// Match cap; above it the caller falls back instead of receiving a
/// truncated (and therefore wrong) plan.
const MAX_MATCHES: usize = 1_000_000;
/// Line cap for modes that build a line-start table.
const MAX_LINES: usize = 2_000_000;
/// Batch query cap for MAP and WORD.
const MAX_QUERIES: usize = 8_192;
/// History operation cap per packet.
const MAX_HISTORY_OPS: usize = 8_192;
/// Largest history entry cap a caller may request (`b == 0` means 200).
const MAX_HISTORY_ENTRIES: usize = 4_096;
const MAX_HISTORY_ENTRIES_I32: i32 = MAX_HISTORY_ENTRIES as i32;
const DEFAULT_HISTORY_ENTRIES: usize = 200;
/// Per-entry removed+inserted cap and total history payload cap, in units.
const MAX_ENTRY_UNITS: usize = 1_000_000;
const MAX_HISTORY_PAYLOAD_UNITS: usize = 8_000_000;
/// Hard output cap, below the shared 64 MiB tooling boundary.
const MAX_OUTPUT_BYTES: usize = 48 * 1024 * 1024;

pub const MODE_FIND: i32 = 0;
pub const MODE_REPLACE_ALL: i32 = 1;
pub const MODE_MAP: i32 = 2;
pub const MODE_WORD: i32 = 3;
pub const MODE_HISTORY: i32 = 4;

/// `b` flag bits for FIND / REPLACE_ALL.
const FLAG_MATCH_CASE: i32 = 1;
const FLAG_WHOLE_WORD: i32 = 2;

pub fn process(data: &[u8], a: i32, b: i32) -> Option<Vec<u8>> {
    let out = match a {
        MODE_FIND => find_packet(data, b)?,
        MODE_REPLACE_ALL => replace_all_packet(data, b)?,
        MODE_MAP if b == 0 => map_packet(data)?,
        MODE_WORD if b == 0 => word_packet(data)?,
        MODE_HISTORY => history_packet(data, b)?,
        _ => return None,
    };
    (out.len() <= MAX_OUTPUT_BYTES).then_some(out)
}

// -- Packet reading/writing

struct Reader<'a> {
    data: &'a [u8],
    at: usize,
}

impl<'a> Reader<'a> {
    fn new(data: &'a [u8]) -> Self {
        Reader { data, at: 0 }
    }

    fn u32(&mut self) -> Option<u32> {
        let bytes = self.data.get(self.at..self.at + 4)?;
        self.at += 4;
        Some(u32::from_le_bytes([bytes[0], bytes[1], bytes[2], bytes[3]]))
    }

    /// One text field: `u32` unit count, then UTF-16LE units. `cap` is in
    /// units; a count above it is rejected before allocating.
    fn text(&mut self, cap: usize) -> Option<Vec<u16>> {
        let count = self.u32()? as usize;
        if count > cap {
            return None;
        }
        let end = self.at.checked_add(count.checked_mul(2)?)?;
        let bytes = self.data.get(self.at..end)?;
        self.at = end;
        Some(
            bytes
                .chunks_exact(2)
                .map(|c| u16::from_le_bytes([c[0], c[1]]))
                .collect(),
        )
    }

    fn finish(self) -> Option<()> {
        (self.at == self.data.len()).then_some(())
    }
}

fn put_u32(out: &mut Vec<u8>, value: u32) {
    out.extend_from_slice(&value.to_le_bytes());
}

fn put_text(out: &mut Vec<u8>, units: &[u16]) {
    put_u32(out, units.len() as u32);
    for &unit in units {
        out.extend_from_slice(&unit.to_le_bytes());
    }
}

// -- UTF-16 scalar handling

/// Decodes the scalar starting at `at`. Returns `(value, unit_len)`; a lone
/// surrogate decodes as its own value with length 1 so it can still match
/// literally and never gets merged with a neighbour.
fn scalar_at(units: &[u16], at: usize) -> Option<(u32, usize)> {
    let first = *units.get(at)? as u32;
    if (0xD800..0xDC00).contains(&first) {
        if let Some(&second) = units.get(at + 1) {
            let second = second as u32;
            if (0xDC00..0xE000).contains(&second) {
                return Some((0x10000 + ((first - 0xD800) << 10) + (second - 0xDC00), 2));
            }
        }
    }
    Some((first, 1))
}

/// Decodes the scalar ending at `end` (exclusive): `(value, start)`.
fn scalar_before(units: &[u16], end: usize) -> Option<(u32, usize)> {
    if end == 0 || end > units.len() {
        return None;
    }
    let last = units[end - 1] as u32;
    if (0xDC00..0xE000).contains(&last) && end >= 2 {
        let first = units[end - 2] as u32;
        if (0xD800..0xDC00).contains(&first) {
            return Some((0x10000 + ((first - 0xD800) << 10) + (last - 0xDC00), end - 2));
        }
    }
    Some((last, end - 1))
}

/// Case fold approximating Java's char-at-a-time `toUpperCase`/
/// `toLowerCase` comparison (`regionMatches(true, ...)`): uppercase then
/// lowercase, single-scalar mappings only. Final sigma, long s, micro and
/// Kelvin fold like Java; `İ`/`ß` stay themselves. Unit length never
/// changes, so ranges on folded units are exact in the original.
fn fold_scalar(value: u32) -> u32 {
    let Some(ch) = char::from_u32(value) else {
        return value; // lone surrogate
    };
    let upper = single(ch.to_uppercase()).unwrap_or(ch);
    let folded = single(upper.to_lowercase()).unwrap_or(upper);
    if folded.len_utf16() == ch.len_utf16() {
        folded as u32
    } else {
        value
    }
}

fn single(mut iter: impl Iterator<Item = char>) -> Option<char> {
    match (iter.next(), iter.next()) {
        (Some(ch), None) => Some(ch),
        _ => None,
    }
}

/// Folds every scalar in place-value: the result has the same unit length.
fn folded(units: &[u16]) -> Vec<u16> {
    let mut out = Vec::with_capacity(units.len());
    let mut at = 0;
    while at < units.len() {
        let (value, len) = scalar_at(units, at).expect("at < len");
        let folded = fold_scalar(value);
        if len == 2 {
            let v = folded - 0x10000;
            out.push(0xD800 + (v >> 10) as u16);
            out.push(0xDC00 + (v & 0x3FF) as u16);
        } else {
            out.push(folded as u16);
        }
        at += len;
    }
    out
}

/// Word character: Unicode alphanumeric, underscore, ZWNJ/ZWJ
/// (word-internal in Persian/Arabic), and common combining-mark ranges.
/// Everything else (spaces, punctuation, breaks, lone surrogates) bounds.
fn is_word_scalar(value: u32) -> bool {
    match value {
        0x200C | 0x200D => true, // ZWNJ, ZWJ
        0x005F => true,          // underscore
        0x0300..=0x036F
        | 0x064B..=0x065F
        | 0x0670
        | 0x06D6..=0x06ED
        | 0x20D0..=0x20F0
        | 0xFE00..=0xFE0F
        | 0xFE20..=0xFE2F
        | 0xE0100..=0xE01EF => true,
        _ => char::from_u32(value).is_some_and(|ch| ch.is_alphanumeric()),
    }
}

// -- Line table

/// Start offset of every line. LF, CRLF (one break) and lone CR are breaks.
/// A trailing break yields a final empty line, matching editor line counts.
fn line_starts(units: &[u16]) -> Option<Vec<u32>> {
    let mut starts = vec![0u32];
    let mut at = 0usize;
    while at < units.len() {
        match units[at] {
            0x0A => {
                starts.push((at + 1) as u32);
                at += 1;
            }
            0x0D => {
                let next = if units.get(at + 1) == Some(&(b'\n' as u16)) {
                    at + 2
                } else {
                    at + 1
                };
                starts.push(next as u32);
                at = next;
            }
            _ => at += 1,
        }
        if starts.len() > MAX_LINES {
            return None;
        }
    }
    Some(starts)
}

/// Content length of `line` (break excluded), given the line table.
fn line_len(units: &[u16], starts: &[u32], line: usize) -> usize {
    let start = starts[line] as usize;
    let mut end = starts.get(line + 1).map_or(units.len(), |&s| s as usize);
    // Strip the break that precedes the next line start (or ends the text).
    if end > start && units[end - 1] == b'\n' as u16 {
        end -= 1;
        if end > start && units[end - 1] == b'\r' as u16 {
            end -= 1;
        }
    } else if end > start && units[end - 1] == b'\r' as u16 {
        end -= 1;
    }
    end - start
}

/// (line, column) for an offset already clamped to `0..=len`. An offset
/// inside a CRLF pair reports on the line the pair terminates, past its
/// content column; editors cannot place a cursor there, but the mapping
/// stays total and monotone.
fn offset_to_line_col(starts: &[u32], offset: usize) -> (usize, usize) {
    let line = match starts.binary_search(&(offset as u32)) {
        Ok(line) => line,
        Err(insert) => insert - 1,
    };
    (line, offset - starts[line] as usize)
}

// -- Find / replace-all

struct SearchFlags {
    match_case: bool,
    whole_word: bool,
}

fn search_flags(b: i32) -> Option<SearchFlags> {
    if b & !(FLAG_MATCH_CASE | FLAG_WHOLE_WORD) != 0 {
        return None;
    }
    Some(SearchFlags {
        match_case: b & FLAG_MATCH_CASE != 0,
        whole_word: b & FLAG_WHOLE_WORD != 0,
    })
}

/// All non-overlapping matches, left to right — the set a replace-all
/// rewrites ("aa" in "aaa" matches once). KMP over UTF-16 units is linear;
/// folding uses a same-length copy. Whole-word matches may not be flanked
/// by a word scalar.
fn find_matches(text: &[u16], pattern: &[u16], flags: &SearchFlags) -> Option<Vec<(u32, u32)>> {
    if pattern.is_empty() || pattern.len() > text.len() {
        return Some(Vec::new());
    }
    let haystack;
    let needle;
    let (haystack, needle): (&[u16], &[u16]) = if flags.match_case {
        (text, pattern)
    } else {
        haystack = folded(text);
        needle = folded(pattern);
        (&haystack, &needle)
    };
    // KMP failure table for the needle.
    let mut fail = vec![0usize; needle.len()];
    let mut len = 0usize;
    for i in 1..needle.len() {
        while len > 0 && needle[i] != needle[len] {
            len = fail[len - 1];
        }
        if needle[i] == needle[len] {
            len += 1;
        }
        fail[i] = len;
    }
    let mut matches = Vec::new();
    let mut matched = 0usize;
    let mut at = 0usize;
    while at < haystack.len() {
        while matched > 0 && haystack[at] != needle[matched] {
            matched = fail[matched - 1];
        }
        if haystack[at] == needle[matched] {
            matched += 1;
            at += 1;
            if matched == needle.len() {
                let start = at - needle.len();
                if !flags.whole_word || whole_word_at(text, start, at) {
                    matches.push((start as u32, at as u32));
                    if matches.len() > MAX_MATCHES {
                        return None;
                    }
                    matched = 0; // non-overlapping: resume past this match
                } else {
                    // Rejected by the boundary check: fall back through the
                    // failure table so an overlapping candidate starting
                    // inside this one is still considered.
                    matched = fail[matched - 1];
                }
            }
        } else {
            at += 1;
        }
    }
    Some(matches)
}

fn whole_word_at(text: &[u16], start: usize, end: usize) -> bool {
    let before_ok = scalar_before(text, start).is_none_or(|(v, _)| !is_word_scalar(v));
    let after_ok = scalar_at(text, end).is_none_or(|(v, _)| !is_word_scalar(v));
    before_ok && after_ok
}

/// FIND packet: text, pattern. Output: `u32 count`, then per match
/// `u32 start, u32 end, u32 line, u32 column` (0-based, UTF-16 columns).
/// An empty pattern is `None`: the editor treats it as "no search", which
/// Kotlin already handles without a plan.
fn find_packet(data: &[u8], b: i32) -> Option<Vec<u8>> {
    let flags = search_flags(b)?;
    let mut reader = Reader::new(data);
    let text = reader.text(MAX_TEXT_UNITS)?;
    let pattern = reader.text(MAX_PATTERN_UNITS)?;
    reader.finish()?;
    if pattern.is_empty() {
        return None;
    }
    let matches = find_matches(&text, &pattern, &flags)?;
    let starts = line_starts(&text)?;
    let mut out = Vec::with_capacity(4 + matches.len() * 16);
    put_u32(&mut out, matches.len() as u32);
    for (start, end) in matches {
        let (line, column) = offset_to_line_col(&starts, start as usize);
        put_u32(&mut out, start);
        put_u32(&mut out, end);
        put_u32(&mut out, line as u32);
        put_u32(&mut out, column as u32);
    }
    Some(out)
}

/// REPLACE_ALL packet: text, pattern, replacement. Output: `u32 count`,
/// `u32 first_start`, `u32 last_end` (range of the first/last replacement
/// in the new document, `u32::MAX` when count is 0), then the new document
/// as a text field. A result longer than the document cap is `None`, so a
/// small pattern with a huge replacement cannot expand without bound.
fn replace_all_packet(data: &[u8], b: i32) -> Option<Vec<u8>> {
    let flags = search_flags(b)?;
    let mut reader = Reader::new(data);
    let text = reader.text(MAX_TEXT_UNITS)?;
    let pattern = reader.text(MAX_PATTERN_UNITS)?;
    let replacement = reader.text(MAX_REPLACEMENT_UNITS)?;
    reader.finish()?;
    if pattern.is_empty() {
        return None;
    }
    let matches = find_matches(&text, &pattern, &flags)?;
    let removed: usize = matches.iter().map(|(s, e)| (e - s) as usize).sum();
    let new_len = text.len() - removed + matches.len() * replacement.len();
    if new_len > MAX_TEXT_UNITS {
        return None;
    }
    let mut result = Vec::with_capacity(new_len);
    let mut cursor = 0usize;
    let mut first_start = u32::MAX;
    let mut last_end = u32::MAX;
    for &(start, end) in &matches {
        result.extend_from_slice(&text[cursor..start as usize]);
        if first_start == u32::MAX {
            first_start = result.len() as u32;
        }
        result.extend_from_slice(&replacement);
        last_end = result.len() as u32;
        cursor = end as usize;
    }
    result.extend_from_slice(&text[cursor..]);
    debug_assert_eq!(result.len(), new_len);
    let mut out = Vec::with_capacity(16 + result.len() * 2);
    put_u32(&mut out, matches.len() as u32);
    put_u32(&mut out, first_start);
    put_u32(&mut out, last_end);
    put_text(&mut out, &result);
    Some(out)
}

// -- Line/column mapping

/// MAP packet: text, `u32 query_count`, then per query
/// `u32 kind, u32 x, u32 y`. Kind 0 maps offset `x` (clamped to the
/// document, `y` must be 0) to `(line, column)`; kind 1 maps
/// `(line x, column y)`, both clamped the way the controller clamps
/// go-to-line and selection (line to the last line, column to that line's
/// content length), to `(offset, clamped_column)`. Output: `u32 line_count`,
/// `u32 query_count`, then two `u32` per query.
fn map_packet(data: &[u8]) -> Option<Vec<u8>> {
    let mut reader = Reader::new(data);
    let text = reader.text(MAX_TEXT_UNITS)?;
    let count = reader.u32()? as usize;
    if count > MAX_QUERIES {
        return None;
    }
    let mut queries = Vec::with_capacity(count);
    for _ in 0..count {
        queries.push((reader.u32()?, reader.u32()?, reader.u32()?));
    }
    reader.finish()?;
    let starts = line_starts(&text)?;
    let mut out = Vec::with_capacity(8 + count * 8);
    put_u32(&mut out, starts.len() as u32);
    put_u32(&mut out, count as u32);
    for (kind, x, y) in queries {
        match kind {
            0 => {
                if y != 0 {
                    return None;
                }
                let offset = (x as usize).min(text.len());
                let (line, column) = offset_to_line_col(&starts, offset);
                put_u32(&mut out, line as u32);
                put_u32(&mut out, column as u32);
            }
            1 => {
                let line = (x as usize).min(starts.len() - 1);
                let column = (y as usize).min(line_len(&text, &starts, line));
                put_u32(&mut out, starts[line] + column as u32);
                put_u32(&mut out, column as u32);
            }
            _ => return None,
        }
    }
    Some(out)
}

// -- Word ranges

/// Word range at `offset` (clamped): expand from the word scalar at the
/// offset, or just before it (cursor at a word's end selects that word);
/// otherwise empty at the offset. Edge ZWNJ/ZWJ trimmed; surrogate pairs
/// never split.
fn word_range(text: &[u16], offset: usize) -> (usize, usize) {
    let offset = offset.min(text.len());
    // An offset between a surrogate pair's halves anchors on the whole pair.
    if offset > 0 && offset < text.len() {
        if let Some((value, 2)) = scalar_at(text, offset - 1) {
            if is_word_scalar(value) {
                return expand_word(text, offset - 1, offset + 1);
            }
            return (offset, offset);
        }
    }
    // Anchor scalar: the one at the offset, else the one before it.
    let anchor = scalar_at(text, offset)
        .filter(|&(v, _)| is_word_scalar(v))
        .map(|(_, len)| (offset, offset + len))
        .or_else(|| {
            // Cursor just past a word: anchor on the scalar before it.
            scalar_before(text, offset)
                .filter(|&(v, _)| is_word_scalar(v))
                .map(|(value, start)| (start, start + if value >= 0x10000 { 2 } else { 1 }))
        });
    let Some((start, end)) = anchor else {
        return (offset, offset);
    };
    expand_word(text, start, end)
}

/// Expands an anchored word range to its full word and trims edge ZWNJ/ZWJ.
fn expand_word(text: &[u16], mut start: usize, mut end: usize) -> (usize, usize) {
    while let Some((value, prev)) = scalar_before(text, start) {
        if !is_word_scalar(value) {
            break;
        }
        start = prev;
    }
    while let Some((value, len)) = scalar_at(text, end) {
        if !is_word_scalar(value) {
            break;
        }
        end += len;
    }
    while start < end && matches!(text[start], 0x200C | 0x200D) {
        start += 1;
    }
    while end > start && matches!(text[end - 1], 0x200C | 0x200D) {
        end -= 1;
    }
    (start, end)
}

/// WORD packet: text, `u32 count`, then `count` `u32` offsets. Output:
/// `u32 count`, then `u32 start, u32 end` per offset.
fn word_packet(data: &[u8]) -> Option<Vec<u8>> {
    let mut reader = Reader::new(data);
    let text = reader.text(MAX_TEXT_UNITS)?;
    let count = reader.u32()? as usize;
    if count > MAX_QUERIES {
        return None;
    }
    let mut offsets = Vec::with_capacity(count);
    for _ in 0..count {
        offsets.push(reader.u32()? as usize);
    }
    reader.finish()?;
    let mut out = Vec::with_capacity(4 + count * 8);
    put_u32(&mut out, count as u32);
    for offset in offsets {
        let (start, end) = word_range(&text, offset);
        put_u32(&mut out, start as u32);
        put_u32(&mut out, end as u32);
    }
    Some(out)
}

// -- Undo/redo history model

struct Entry {
    start: usize,
    removed: Vec<u16>,
    inserted: Vec<u16>,
}

/// Replaces `text[start..start + expect.len()]` with `replacement`, only if
/// the current content matches `expect` exactly. A mismatch means the
/// caller's history does not describe this document, so the whole packet
/// is `None` and Kotlin keeps its own state instead of corrupting text.
fn apply_edit(
    text: &mut Vec<u16>,
    start: usize,
    expect: &[u16],
    replacement: &[u16],
) -> Option<()> {
    let end = start.checked_add(expect.len())?;
    if end > text.len() || &text[start..end] != expect {
        return None;
    }
    if text.len() - expect.len() + replacement.len() > MAX_TEXT_UNITS {
        return None;
    }
    text.splice(start..end, replacement.iter().copied());
    Some(())
}

/// HISTORY packet: initial text, `u32 op_count`, then per op `u32 kind`:
/// kind 0 PUSH is followed by `u32 start, u32 flags` (bit 0 = coalesce
/// with a contiguous previous insertion, the typing case), then the removed
/// and inserted text fields; kind 1 UNDO and kind 2 REDO have no payload.
/// `b` is the entry cap (`0` = 200, max 4096).
///
/// Semantics: PUSH verifies and applies the edit, truncates any redo tail,
/// then appends (or coalesces into) an entry, evicting oldest entries past
/// the cap. A push whose removed and inserted texts are identical is a
/// no-op and does not truncate redo. UNDO/REDO at either end are no-ops.
/// Cursor after PUSH/REDO is the end of the inserted text; after UNDO it is
/// the end of the restored text (the edit start for an undone insertion).
///
/// Output: `u32 can_undo, u32 can_redo, u32 undo_depth, u32 redo_depth,
/// u32 cursor, u32 evicted, u32 ops_applied`, then the final document as a
/// text field. `ops_applied` counts every op in the packet, including
/// no-op undo/redo at the ends.
fn history_packet(data: &[u8], b: i32) -> Option<Vec<u8>> {
    let cap = match b {
        0 => DEFAULT_HISTORY_ENTRIES,
        1..=MAX_HISTORY_ENTRIES_I32 => b as usize,
        _ => return None,
    };
    let mut reader = Reader::new(data);
    let mut text = reader.text(MAX_TEXT_UNITS)?;
    let op_count = reader.u32()? as usize;
    if op_count > MAX_HISTORY_OPS {
        return None;
    }
    let mut entries: Vec<Entry> = Vec::new();
    let mut applied = 0usize; // entries[..applied] are in effect (undo depth)
    let mut cursor = 0usize;
    let mut evicted = 0u32;
    let mut payload = 0usize;
    for _ in 0..op_count {
        match reader.u32()? {
            0 => {
                let start = reader.u32()? as usize;
                let flags = reader.u32()?;
                if flags & !1 != 0 {
                    return None;
                }
                let removed = reader.text(MAX_ENTRY_UNITS)?;
                let inserted = reader.text(MAX_ENTRY_UNITS)?;
                payload += removed.len() + inserted.len();
                if payload > MAX_HISTORY_PAYLOAD_UNITS {
                    return None;
                }
                if removed == inserted {
                    // Verify the range still describes the document, then
                    // leave history (and any redo tail) untouched.
                    let end = start.checked_add(removed.len())?;
                    if end > text.len() || &text[start..end] != removed.as_slice() {
                        return None;
                    }
                    cursor = start + inserted.len();
                    continue;
                }
                apply_edit(&mut text, start, &removed, &inserted)?;
                cursor = start + inserted.len();
                entries.truncate(applied);
                let coalesce = flags & 1 != 0
                    && removed.is_empty()
                    && entries.last().is_some_and(|last| {
                        last.removed.is_empty()
                            && last.start + last.inserted.len() == start
                            && last.inserted.len() + inserted.len() <= MAX_ENTRY_UNITS
                    });
                if coalesce {
                    entries
                        .last_mut()
                        .expect("coalesce checked last")
                        .inserted
                        .extend_from_slice(&inserted);
                } else {
                    entries.push(Entry {
                        start,
                        removed,
                        inserted,
                    });
                    applied += 1;
                    while entries.len() > cap {
                        entries.remove(0);
                        applied -= 1;
                        evicted += 1;
                    }
                }
            }
            1 => {
                if applied > 0 {
                    let entry = &entries[applied - 1];
                    let (start, removed, inserted) =
                        (entry.start, entry.removed.clone(), entry.inserted.clone());
                    apply_edit(&mut text, start, &inserted, &removed)?;
                    applied -= 1;
                    cursor = start + removed.len();
                }
            }
            2 => {
                if applied < entries.len() {
                    let entry = &entries[applied];
                    let (start, removed, inserted) =
                        (entry.start, entry.removed.clone(), entry.inserted.clone());
                    apply_edit(&mut text, start, &removed, &inserted)?;
                    applied += 1;
                    cursor = start + inserted.len();
                }
            }
            _ => return None,
        }
    }
    reader.finish()?;
    let mut out = Vec::with_capacity(32 + text.len() * 2);
    put_u32(&mut out, u32::from(applied > 0));
    put_u32(&mut out, u32::from(applied < entries.len()));
    put_u32(&mut out, applied as u32);
    put_u32(&mut out, (entries.len() - applied) as u32);
    put_u32(&mut out, cursor as u32);
    put_u32(&mut out, evicted);
    put_u32(&mut out, op_count as u32);
    put_text(&mut out, &text);
    Some(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn units(s: &str) -> Vec<u16> {
        s.encode_utf16().collect()
    }

    fn packet(fields: &[&[u16]]) -> Vec<u8> {
        let mut out = Vec::new();
        for field in fields {
            put_text(&mut out, field);
        }
        out
    }

    fn read_u32s(bytes: &[u8]) -> Vec<u32> {
        bytes
            .chunks_exact(4)
            .map(|c| u32::from_le_bytes([c[0], c[1], c[2], c[3]]))
            .collect()
    }

    fn find(text: &str, pattern: &str, b: i32) -> Option<Vec<u32>> {
        let data = packet(&[&units(text), &units(pattern)]);
        process(&data, MODE_FIND, b).map(|out| read_u32s(&out))
    }

    fn replace(text: &str, pattern: &str, replacement: &str, b: i32) -> Option<(Vec<u32>, Vec<u16>)> {
        let data = packet(&[&units(text), &units(pattern), &units(replacement)]);
        let out = process(&data, MODE_REPLACE_ALL, b)?;
        let head = read_u32s(&out[..12]);
        let len = u32::from_le_bytes([out[12], out[13], out[14], out[15]]) as usize;
        let body: Vec<u16> = out[16..16 + len * 2]
            .chunks_exact(2)
            .map(|c| u16::from_le_bytes([c[0], c[1]]))
            .collect();
        assert_eq!(out.len(), 16 + len * 2);
        Some((head, body))
    }

    // -- find ---------------------------------------------------------------

    #[test]
    fn find_exact_matches_with_line_and_column() {
        // "ab\ncd ab\r\nab": matches at 0, 6 (line 1 col 3), 10 (line 2 col 0).
        let out = find("ab\ncd ab\r\nab", "ab", FLAG_MATCH_CASE).unwrap();
        assert_eq!(out, vec![3, 0, 2, 0, 0, 6, 8, 1, 3, 10, 12, 2, 0]);
    }

    #[test]
    fn find_is_non_overlapping_left_to_right() {
        assert_eq!(find("aaa", "aa", 1).unwrap(), vec![1, 0, 2, 0, 0]);
        assert_eq!(find("ababab", "abab", 1).unwrap(), vec![1, 0, 4, 0, 0]);
        assert_eq!(
            find("aaaa", "aa", 1).unwrap(),
            vec![2, 0, 2, 0, 0, 2, 4, 0, 2]
        );
    }

    #[test]
    fn find_no_match_and_pattern_longer_than_text() {
        assert_eq!(find("سلام", "x", 1).unwrap(), vec![0]);
        assert_eq!(find("ab", "abc", 1).unwrap(), vec![0]);
        assert_eq!(find("", "a", 1).unwrap(), vec![0]);
    }

    #[test]
    fn find_empty_pattern_and_bad_flags_fall_back() {
        assert_eq!(find("abc", "", 1), None);
        assert_eq!(find("abc", "a", 4), None);
        assert_eq!(find("abc", "a", -1), None);
        let data = packet(&[&units("abc"), &units("a")]);
        assert_eq!(process(&data, 99, 0), None);
        assert_eq!(process(&data, MODE_MAP, 1), None);
        assert_eq!(process(&data, MODE_WORD, -1), None);
    }

    #[test]
    fn find_case_insensitive_ascii_and_latin() {
        let out = find("Ab aB AB ab", "ab", 0).unwrap();
        assert_eq!(out[0], 4);
        assert_eq!(find("Ab", "ab", FLAG_MATCH_CASE).unwrap(), vec![0]);
        // É/é and the Kelvin sign fold like Java's char API.
        assert_eq!(find("Été", "été", 0).unwrap()[0], 1);
        assert_eq!(find("\u{212A}", "k", 0).unwrap()[0], 1);
        // Final sigma equals sigma under Java regionMatches semantics.
        assert_eq!(find("ΟΣ", "ος", 0).unwrap()[0], 1);
        assert_eq!(find("ſecret", "secret", 0).unwrap()[0], 1);
        // İ does not fold to i (Java char API has no single-char mapping).
        assert_eq!(find("İ", "i", 0).unwrap(), vec![0]);
        assert_eq!(find("ß", "ẞ", 0).unwrap()[0], 1);
    }

    #[test]
    fn find_persian_zwnj_and_digits() {
        // می‌شود twice; ZWNJ is part of the pattern and must match exactly.
        let text = "می‌شود و نمی‌شود";
        let out = find(text, "می‌شود", FLAG_MATCH_CASE).unwrap();
        // Second hit is inside نمی‌شود starting after ن (offset 10).
        assert_eq!(out, vec![2, 0, 6, 0, 0, 10, 16, 0, 10]);
        // Without ZWNJ there is no match.
        assert_eq!(find(text, "میشود", 1).unwrap(), vec![0]);
        assert_eq!(find("عدد ۱۲۳ و 123", "۱۲۳", 1).unwrap()[1], 4);
    }

    #[test]
    fn find_whole_word_boundaries() {
        let b = FLAG_MATCH_CASE | FLAG_WHOLE_WORD;
        // "cat scatter cat_cat cat.": underscore is a word char, so the
        // cat_cat pair gives none; matches at 0 and 20 only.
        let out = find("cat scatter cat_cat cat.", "cat", b).unwrap();
        assert_eq!(out, vec![2, 0, 3, 0, 0, 20, 23, 0, 20]);
        // Persian: شود inside می‌شود is not a whole word (ZWNJ joins),
        // standalone شود is.
        let out = find("می‌شود شود", "شود", b).unwrap();
        assert_eq!(out, vec![1, 7, 10, 0, 7]);
        assert_eq!(find("می‌شود", "می‌شود", b).unwrap()[0], 1);
        // Whole word at both document edges, digits are word chars.
        assert_eq!(find("a1 a", "a", b).unwrap(), vec![1, 3, 4, 0, 3]);
        // Rejected candidate must not hide an overlapping later one:
        // "xaa aa" whole-word "aa" matches only the standalone pair.
        assert_eq!(find("xaa aa", "aa", b).unwrap(), vec![1, 4, 6, 0, 4]);
    }

    #[test]
    fn find_surrogate_pairs_and_lone_surrogates() {
        // 😀 is two units; match after it starts at unit 3.
        let out = find("😀x😀x", "x", 1).unwrap();
        assert_eq!(out, vec![2, 2, 3, 0, 2, 5, 6, 0, 5]);
        assert_eq!(find("a😀b", "😀", 1).unwrap(), vec![1, 1, 3, 0, 1]);
        // Lone surrogates match literally, unit for unit.
        let text = [0x61u16, 0xD800, 0x62, 0xD800];
        let pattern = [0xD800u16];
        let data = packet(&[&text, &pattern]);
        let out = read_u32s(&process(&data, MODE_FIND, 1).unwrap());
        assert_eq!(out, vec![2, 1, 2, 0, 1, 3, 4, 0, 3]);
        // A high surrogate alone does not match half of a real pair when the
        // pattern is the pair, and vice versa the pair pattern needs both.
        let pair = units("😀");
        let data = packet(&[&pair, &[0xD83D]]);
        let out = read_u32s(&process(&data, MODE_FIND, 1).unwrap());
        assert_eq!(out, vec![1, 0, 1, 0, 0]);
    }

    #[test]
    fn find_across_crlf_and_cr_lines() {
        let out = find("a\r\nb\rc\nd", "b", 1).unwrap();
        assert_eq!(out, vec![1, 3, 4, 1, 0]);
        let out = find("a\r\nb\rc\nd", "d", 1).unwrap();
        assert_eq!(out, vec![1, 7, 8, 3, 0]);
        // Pattern containing a newline matches across lines.
        let out = find("ab\ncd", "b\nc", 1).unwrap();
        assert_eq!(out, vec![1, 1, 4, 0, 1]);
    }

    #[test]
    fn find_caps_and_malformed_packets() {
        // Pattern above cap.
        let big_pattern = vec![b'a' as u16; MAX_PATTERN_UNITS + 1];
        let data = packet(&[&units("aaa"), &big_pattern]);
        assert_eq!(process(&data, MODE_FIND, 1), None);
        // Trailing byte, truncated field, bogus count.
        let mut data = packet(&[&units("aaa"), &units("a")]);
        data.push(0);
        assert_eq!(process(&data, MODE_FIND, 1), None);
        let data = packet(&[&units("aaa"), &units("a")]);
        assert_eq!(process(&data[..data.len() - 1], MODE_FIND, 1), None);
        assert_eq!(process(&[0xFF, 0xFF, 0xFF, 0xFF], MODE_FIND, 1), None);
        assert_eq!(process(&[], MODE_FIND, 1), None);
        // Match cap: 1_000_001 single-char matches fall back, 1_000_000 pass.
        let text = vec![b'a' as u16; MAX_MATCHES + 1];
        let data = packet(&[&text, &units("a")]);
        assert_eq!(process(&data, MODE_FIND, 1), None);
        let text = vec![b'a' as u16; MAX_MATCHES];
        let data = packet(&[&text, &units("a")]);
        let out = process(&data, MODE_FIND, 1).unwrap();
        assert_eq!(read_u32s(&out[..4]), vec![MAX_MATCHES as u32]);
    }

    // -- replace-all ----------------------------------------------------------

    #[test]
    fn replace_all_exact_result_and_ranges() {
        let (head, body) = replace("foo bar foo", "foo", "bazqux", 1).unwrap();
        assert_eq!(head, vec![2, 0, 17]);
        assert_eq!(body, units("bazqux bar bazqux"));
        // Deletion.
        let (head, body) = replace("aXbXc", "X", "", 1).unwrap();
        assert_eq!(head, vec![2, 1, 2]);
        assert_eq!(body, units("abc"));
        // No match: identity, sentinel ranges.
        let (head, body) = replace("سلام", "x", "y", 1).unwrap();
        assert_eq!(head, vec![0, u32::MAX, u32::MAX]);
        assert_eq!(body, units("سلام"));
        // Replacement containing the pattern is not rescanned.
        let (head, body) = replace("a a", "a", "aa", 1).unwrap();
        assert_eq!(head, vec![2, 0, 5]);
        assert_eq!(body, units("aa aa"));
    }

    #[test]
    fn replace_all_persian_case_and_whole_word() {
        let (head, body) = replace("می‌شود، می‌شود", "می‌شود", "شد", 1).unwrap();
        assert_eq!(head[0], 2);
        assert_eq!(body, units("شد، شد"));
        let (head, body) = replace("Cat cat CAT", "cat", "dog", 0).unwrap();
        assert_eq!(head, vec![3, 0, 11]);
        assert_eq!(body, units("dog dog dog"));
        let b = FLAG_MATCH_CASE | FLAG_WHOLE_WORD;
        let (head, body) = replace("cat scatter cat", "cat", "dog", b).unwrap();
        assert_eq!(head[0], 2);
        assert_eq!(body, units("dog scatter dog"));
    }

    #[test]
    fn replace_all_preserves_crlf_and_surrogates() {
        let (head, body) = replace("a\r\n😀\r\n😀", "😀", "x", 1).unwrap();
        assert_eq!(head[0], 2);
        assert_eq!(body, units("a\r\nx\r\nx"));
        // Lone surrogate in text and replacement passes through untouched.
        let text = [0xD800u16, b'a' as u16];
        let data = packet(&[&text, &units("a"), &[0xDC00]]);
        let out = process(&data, MODE_REPLACE_ALL, 1).unwrap();
        assert_eq!(&out[16..], &[0x00, 0xD8, 0x00, 0xDC]);
    }

    #[test]
    fn replace_all_expansion_cap() {
        // 100 matches x 100_000-unit replacement would exceed the doc cap.
        let text = vec![b'a' as u16; 100];
        let replacement = vec![b'b' as u16; 100_000];
        let data = packet(&[&text, &units("a"), &replacement]);
        assert_eq!(process(&data, MODE_REPLACE_ALL, 1), None);
        // Replacement field itself above its cap.
        let replacement = vec![b'b' as u16; MAX_REPLACEMENT_UNITS + 1];
        let data = packet(&[&units("a"), &units("a"), &replacement]);
        assert_eq!(process(&data, MODE_REPLACE_ALL, 1), None);
        assert_eq!(replace("abc", "", "x", 1), None);
    }

    // -- map ------------------------------------------------------------------

    fn map(text: &str, queries: &[(u32, u32, u32)]) -> Option<Vec<u32>> {
        let mut data = packet(&[&units(text)]);
        put_u32(&mut data, queries.len() as u32);
        for &(kind, x, y) in queries {
            put_u32(&mut data, kind);
            put_u32(&mut data, x);
            put_u32(&mut data, y);
        }
        process(&data, MODE_MAP, 0).map(|out| read_u32s(&out))
    }

    #[test]
    fn map_offset_to_line_column() {
        // "ab\r\nc\nd" lines: [0..2] [4..5] [6..7]
        let out = map("ab\r\nc\nd", &[(0, 0, 0), (0, 2, 0), (0, 4, 0), (0, 5, 0), (0, 7, 0)]).unwrap();
        assert_eq!(out, vec![3, 5, 0, 0, 0, 2, 1, 0, 1, 1, 2, 1]);
        // Offset past the end clamps to the document end.
        let out = map("ab", &[(0, 999, 0)]).unwrap();
        assert_eq!(out, vec![1, 1, 0, 2]);
        // Empty document is one empty line.
        assert_eq!(map("", &[(0, 0, 0)]).unwrap(), vec![1, 1, 0, 0]);
        // Trailing break opens a final empty line.
        assert_eq!(map("a\n", &[(0, 2, 0)]).unwrap(), vec![2, 1, 1, 0]);
        // CR alone is a break; CRLF is one break, not two.
        assert_eq!(map("a\rb", &[(0, 2, 0)]).unwrap(), vec![2, 1, 1, 0]);
        assert_eq!(map("a\r\nb", &[(0, 3, 0)]).unwrap(), vec![2, 1, 1, 0]);
    }

    #[test]
    fn map_line_column_to_offset_with_clamping() {
        let out = map("ab\r\nc\nd", &[(1, 0, 0), (1, 0, 2), (1, 1, 5), (1, 99, 99)]).unwrap();
        // (offset, clamped column): line1 "c" clamps col 5 -> 1, offset 5;
        // line 99 clamps to line 2 "d", col 1, offset 7.
        assert_eq!(out, vec![3, 4, 0, 0, 2, 2, 5, 1, 7, 1]);
        assert_eq!(map("", &[(1, 0, 0), (1, 3, 3)]).unwrap(), vec![1, 2, 0, 0, 0, 0]);
    }

    #[test]
    fn map_round_trip_on_persian_and_surrogates() {
        let text = "سلام دنیا\n😀 می‌شود\r\nپایان";
        let total = units(text).len() as u32;
        let queries: Vec<(u32, u32, u32)> = (0..=total).map(|o| (0, o, 0)).collect();
        let out = map(text, &queries).unwrap();
        assert_eq!(out[0], 3);
        // Every offset maps to a line/column whose inverse is the offset,
        // except offsets inside the CRLF pair, which clamp to line content.
        let inverse: Vec<(u32, u32, u32)> = (0..=total)
            .map(|i| (1, out[2 + (i as usize) * 2], out[3 + (i as usize) * 2]))
            .collect();
        let back = map(text, &inverse).unwrap();
        for offset in 0..=total {
            let got = back[2 + (offset as usize) * 2];
            let inside_crlf = units(text).get(offset as usize) == Some(&(b'\n' as u16))
                && offset > 0
                && units(text)[offset as usize - 1] == b'\r' as u16;
            if inside_crlf {
                assert_eq!(got, offset - 1);
            } else {
                assert_eq!(got, offset, "offset {offset}");
            }
        }
    }

    #[test]
    fn map_rejects_bad_queries() {
        assert_eq!(map("ab", &[(2, 0, 0)]), None);
        assert_eq!(map("ab", &[(0, 0, 1)]), None);
        let mut data = packet(&[&units("ab")]);
        put_u32(&mut data, (MAX_QUERIES + 1) as u32);
        assert_eq!(process(&data, MODE_MAP, 0), None);
        // Zero queries still reports the line count.
        assert_eq!(map("a\nb\nc", &[]).unwrap(), vec![3, 0]);
    }

    // -- word -----------------------------------------------------------------

    fn word(text: &str, offsets: &[u32]) -> Option<Vec<u32>> {
        let mut data = packet(&[&units(text)]);
        put_u32(&mut data, offsets.len() as u32);
        for &offset in offsets {
            put_u32(&mut data, offset);
        }
        process(&data, MODE_WORD, 0).map(|out| read_u32s(&out))
    }

    #[test]
    fn word_range_ascii_and_underscore() {
        let out = word("foo bar_baz qux", &[0, 2, 3, 5, 10, 11, 15]).unwrap();
        assert_eq!(
            out,
            vec![7, 0, 3, 0, 3, 0, 3, 4, 11, 4, 11, 4, 11, 12, 15]
        );
        // Offset on punctuation between words selects the word before it
        // (cursor-at-end semantics); at the very start it is empty.
        assert_eq!(word(".foo", &[0]).unwrap(), vec![1, 0, 0]);
        assert_eq!(word("foo.", &[3]).unwrap(), vec![1, 0, 3]);
        assert_eq!(word("", &[0]).unwrap(), vec![1, 0, 0]);
        // Offset past the end clamps, then selects the last word.
        assert_eq!(word("foo", &[999]).unwrap(), vec![1, 0, 3]);
    }

    #[test]
    fn word_range_persian_zwnj_is_one_word() {
        // "می‌شود رفت": first word is 6 units including ZWNJ.
        let out = word("می‌شود رفت", &[0, 3, 5, 6, 8]).unwrap();
        assert_eq!(out, vec![5, 0, 6, 0, 6, 0, 6, 0, 6, 7, 10]);
        // Edge ZWNJ is trimmed from the range.
        let out = word("\u{200C}سلام\u{200C} دنیا", &[2]).unwrap();
        assert_eq!(out, vec![1, 1, 5]);
        // Arabic vowel marks stay inside the word.
        let out = word("سَلَام", &[2]).unwrap();
        assert_eq!(out, vec![1, 0, 6]);
        // Persian digits join letters.
        assert_eq!(word("ماده۱۲", &[2]).unwrap(), vec![1, 0, 6]);
    }

    #[test]
    fn word_range_surrogate_pair_never_split() {
        // Deseret capital letter (supplementary, alphanumeric) inside a word.
        let text = "a\u{10400}b c";
        // Units: a=0, pair=1..3, b=3, space=4, c=5.
        let out = word(text, &[1, 2, 3]).unwrap();
        assert_eq!(out, vec![3, 0, 4, 0, 4, 0, 4]);
        // Emoji is a boundary, not a word.
        assert_eq!(word("😀", &[0]).unwrap(), vec![1, 0, 0]);
        assert_eq!(word("a😀b", &[1]).unwrap(), vec![1, 0, 1]);
        assert_eq!(word("a😀b", &[2]).unwrap(), vec![1, 2, 2]);
    }

    // -- history --------------------------------------------------------------

    enum Op {
        Push(u32, bool, &'static str, &'static str),
        Undo,
        Redo,
    }

    fn history(initial: &str, ops: &[Op], cap: i32) -> Option<(Vec<u32>, Vec<u16>)> {
        let mut data = packet(&[&units(initial)]);
        put_u32(&mut data, ops.len() as u32);
        for op in ops {
            match op {
                Op::Push(start, coalesce, removed, inserted) => {
                    put_u32(&mut data, 0);
                    put_u32(&mut data, *start);
                    put_u32(&mut data, u32::from(*coalesce));
                    put_text(&mut data, &units(removed));
                    put_text(&mut data, &units(inserted));
                }
                Op::Undo => put_u32(&mut data, 1),
                Op::Redo => put_u32(&mut data, 2),
            }
        }
        let out = process(&data, MODE_HISTORY, cap)?;
        let head = read_u32s(&out[..28]);
        let len = u32::from_le_bytes([out[28], out[29], out[30], out[31]]) as usize;
        let body: Vec<u16> = out[32..32 + len * 2]
            .chunks_exact(2)
            .map(|c| u16::from_le_bytes([c[0], c[1]]))
            .collect();
        assert_eq!(out.len(), 32 + len * 2);
        Some((head, body))
    }

    #[test]
    fn history_push_undo_redo_exact_state() {
        use Op::*;
        // Type "سلام", delete last char, undo, undo, redo.
        let (head, body) = history(
            "",
            &[
                Push(0, false, "", "سلام"),
                Push(3, false, "م", ""),
                Undo,
                Undo,
                Redo,
            ],
            0,
        )
        .unwrap();
        // can_undo, can_redo, undo_depth, redo_depth, cursor, evicted, ops
        assert_eq!(head, vec![1, 1, 1, 1, 4, 0, 5]);
        assert_eq!(body, units("سلام"));
    }

    #[test]
    fn history_push_truncates_redo_tail() {
        use Op::*;
        let (head, body) = history(
            "a",
            &[
                Push(1, false, "", "b"),
                Push(2, false, "", "c"),
                Undo,
                Push(2, false, "", "X"),
                Redo, // nothing to redo: tail was truncated
            ],
            0,
        )
        .unwrap();
        assert_eq!(head, vec![1, 0, 2, 0, 3, 0, 5]);
        assert_eq!(body, units("abX"));
    }

    #[test]
    fn history_coalescing_typing_and_its_limits() {
        use Op::*;
        // Three coalesced keystrokes are one undo step.
        let (head, body) = history(
            "",
            &[
                Push(0, true, "", "م"),
                Push(1, true, "", "ی"),
                Push(2, true, "", "\u{200C}شود"),
                Undo,
            ],
            0,
        )
        .unwrap();
        assert_eq!(head, vec![0, 1, 0, 1, 0, 0, 4]);
        assert_eq!(body, units(""));
        // Non-contiguous or non-insert pushes do not coalesce.
        let (head, _) = history(
            "ab",
            &[Push(2, true, "", "c"), Push(0, true, "", "X"), Undo],
            0,
        )
        .unwrap();
        assert_eq!(head[2], 1); // one entry left applied after one undo
        let (head, body) = history(
            "ab",
            &[Push(2, true, "", "c"), Push(2, true, "c", "d"), Undo],
            0,
        )
        .unwrap();
        assert_eq!(head[2], 1);
        assert_eq!(body, units("abc"));
        // Coalesce flag off: separate entries.
        let (head, _) = history(
            "",
            &[Push(0, false, "", "a"), Push(1, false, "", "b"), Undo],
            0,
        )
        .unwrap();
        assert_eq!(head[2], 1);
    }

    #[test]
    fn history_eviction_at_cap() {
        use Op::*;
        let (head, body) = history(
            "",
            &[
                Push(0, false, "", "1"),
                Push(1, false, "", "2"),
                Push(2, false, "", "3"),
                Push(3, false, "", "4"),
                Undo,
                Undo,
                Undo, // only 2 entries retained at cap 2: third undo is a no-op
            ],
            2,
        )
        .unwrap();
        assert_eq!(head, vec![0, 1, 0, 2, 2, 2, 7]);
        assert_eq!(body, units("12"));
        assert_eq!(history("", &[], 4097), None);
        assert_eq!(history("", &[], -1), None);
        // Empty history on a document is identity.
        let (head, body) = history("سلام", &[], 0).unwrap();
        assert_eq!(head, vec![0, 0, 0, 0, 0, 0, 0]);
        assert_eq!(body, units("سلام"));
    }

    #[test]
    fn history_noop_push_keeps_redo_and_ends_are_noops() {
        use Op::*;
        let (head, body) = history(
            "ab",
            &[
                Undo, // nothing to undo
                Push(2, false, "", "c"),
                Undo,
                Push(1, false, "b", "b"), // identical: no-op, redo survives
                Redo,
                Redo, // nothing to redo
            ],
            0,
        )
        .unwrap();
        assert_eq!(head, vec![1, 0, 1, 0, 3, 0, 6]);
        assert_eq!(body, units("abc"));
    }

    #[test]
    fn history_mismatch_and_bad_ops_fall_back() {
        use Op::*;
        // Removed text does not match the document.
        assert_eq!(history("abc", &[Push(0, false, "x", "y")], 0), None);
        // Start past the end.
        assert_eq!(history("abc", &[Push(9, false, "", "y")], 0), None);
        // Unknown op kind and unknown push flags.
        let mut data = packet(&[&units("abc")]);
        put_u32(&mut data, 1);
        put_u32(&mut data, 7);
        assert_eq!(process(&data, MODE_HISTORY, 0), None);
        let mut data = packet(&[&units("abc")]);
        put_u32(&mut data, 1);
        put_u32(&mut data, 0);
        put_u32(&mut data, 0);
        put_u32(&mut data, 2);
        put_text(&mut data, &[]);
        put_text(&mut data, &units("x"));
        assert_eq!(process(&data, MODE_HISTORY, 0), None);
        // Op count above cap.
        let mut data = packet(&[&units("")]);
        put_u32(&mut data, (MAX_HISTORY_OPS + 1) as u32);
        assert_eq!(process(&data, MODE_HISTORY, 0), None);
    }

    #[test]
    fn history_multiline_and_surrogate_edits() {
        use Op::*;
        let (head, body) = history(
            "a\r\nb",
            &[
                Push(4, false, "", "😀"),
                Push(0, false, "a\r\n", ""),
                Undo,
                Undo,
            ],
            0,
        )
        .unwrap();
        assert_eq!(head, vec![0, 1, 0, 2, 4, 0, 4]);
        assert_eq!(body, units("a\r\nb"));
        // Cursor after undoing a deletion is the end of the restored text.
        let (head, _) = history("سلام دنیا", &[Push(4, false, " دنیا", ""), Undo], 0).unwrap();
        assert_eq!(head[4], 9);
    }

    // -- cross-mode -----------------------------------------------------------

    #[test]
    fn find_then_replace_agree_on_counts() {
        for (text, pattern, b) in [
            ("aaaa", "aa", 1),
            ("Cat cat", "cat", 0),
            ("می‌شود نمی‌شود شود", "شود", 3),
            ("a😀a😀a", "😀", 1),
            ("x\r\ny\r\nx", "x", 1),
        ] {
            let found = find(text, pattern, b).unwrap()[0];
            let (head, _) = replace(text, pattern, "Z", b).unwrap();
            assert_eq!(found, head[0], "{text} / {pattern}");
        }
    }

    #[test]
    fn large_document_find_is_exact() {
        // 200k units with a needle every 10k units.
        let mut text = vec![b'x' as u16; 200_000];
        for at in (0..200_000).step_by(10_000) {
            text[at] = b'N' as u16;
        }
        let data = packet(&[&text, &units("N")]);
        let out = read_u32s(&process(&data, MODE_FIND, 1).unwrap());
        assert_eq!(out[0], 20);
        assert_eq!(out[1], 0);
        assert_eq!(out[1 + 19 * 4], 190_000);
    }
}
