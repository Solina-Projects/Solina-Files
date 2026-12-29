//! Remaining pure PDF document/selection logic (op 104): page-text
//! hit-testing, header version, stream-length decision, and the trailer
//! merge plans for the xref chain and for repair.
//!
//! Everything already covered elsewhere stays there: layout/unit building
//! (`pdf_layout`), highlight rectangles (`pdf_highlight`), bracket repair
//! and line bounds (`pdf_reader`), bidi order (`pdf_bidi`), page tree
//! (`pdf_pages`), lexer/xref/filters. Unicode classification and ligature
//! normalization remain JVM policy, as in `pdf_layout`.
//!
//! Packets are fixed-width little-endian records; dictionary keys travel
//! as UTF-16 code units so key equality matches Kotlin `String` equality
//! exactly (including lone surrogates). `None` always means: run the
//! existing Kotlin path unchanged. Float comparisons in the hit test are
//! transcribed literally from `PageText.indexAt`, including NaN and
//! infinity behaviour, rather than sanitised.

use std::collections::HashSet;

const MAX_INPUT: usize = 32 * 1024 * 1024;
const MAX_TEXT: usize = 250_000;
const MAX_LINES: usize = 250_001;
const MAX_POINTS: usize = 65_536;
const MAX_WORK: usize = 33_554_432;
const MAX_SECTIONS: usize = 4_096;
const MAX_KEYS: usize = 262_144;
const MAX_KEY_UNITS: usize = 1_024;
const MAX_TOTAL_UNITS: usize = 2_000_000;
const MAX_HEAD: usize = 1_024;

struct Reader<'a> {
    data: &'a [u8],
    at: usize,
}

impl<'a> Reader<'a> {
    fn new(data: &'a [u8]) -> Self {
        Self { data, at: 0 }
    }
    fn take(&mut self, n: usize) -> Option<&'a [u8]> {
        let end = self.at.checked_add(n)?;
        let slice = self.data.get(self.at..end)?;
        self.at = end;
        Some(slice)
    }
    fn u32(&mut self) -> Option<u32> {
        Some(u32::from_le_bytes(self.take(4)?.try_into().ok()?))
    }
    fn i32(&mut self) -> Option<i32> {
        Some(i32::from_le_bytes(self.take(4)?.try_into().ok()?))
    }
    fn i64(&mut self) -> Option<i64> {
        Some(i64::from_le_bytes(self.take(8)?.try_into().ok()?))
    }
    fn f32(&mut self) -> Option<f32> {
        Some(f32::from_le_bytes(self.take(4)?.try_into().ok()?))
    }
    fn done(&self) -> bool {
        self.at == self.data.len()
    }
}

fn put_u32(out: &mut Vec<u8>, v: u32) {
    out.extend_from_slice(&v.to_le_bytes());
}
fn put_i32(out: &mut Vec<u8>, v: i32) {
    out.extend_from_slice(&v.to_le_bytes());
}
fn put_i64(out: &mut Vec<u8>, v: i64) {
    out.extend_from_slice(&v.to_le_bytes());
}

/// Entry point for op 104. `a` selects the sub-operation; `b` must be 0.
pub fn process(data: &[u8], a: i32, b: i32) -> Option<Vec<u8>> {
    if data.len() > MAX_INPUT || b != 0 {
        return None;
    }
    match a {
        0 => hit_test(data),
        1 => header_version(data),
        2 => stream_length(data),
        3 => xref_merge_plan(data),
        4 => repair_merge_plan(data),
        _ => None,
    }
}

// ---------------------------------------------------------------------------
// a=0: batch PageText.indexAt
//
// Packet: u32 text_len, u32 line_count, u32 point_count, u32 flags
// (bit 0: line bounds present), i32 line_starts[line_count],
// f32 bounds[2*line_count] if flagged, f32 boxes[4*text_len]
// (left, top, right, bottom per UTF-16 slot), then per point
// f32 x, f32 y, f32 slop. Exact length required.
// Output per point: i32 index (-1 = null), i32 line (-1 = no line chosen
// or slop exceeded; otherwise the chosen line even when it has no
// visible glyph and the index is -1).
//
// Kotlin semantics preserved exactly:
// * a line's vertical span is its cached bounds, or the min top / max
//   bottom over visible boxes (right > left && bottom > top) in
//   [start, line_end), where line_end is the next start minus one (the
//   newline slot) or text_len for the last line;
// * lines with top > bottom are skipped (covers the MAX/MIN sentinel
//   `pdf_reader::prepare` emits for blank lines);
// * vertical distance is 0 inside the span, else the gap; the first
//   line with the strictly smallest distance wins, and the hit is null
//   when that distance exceeds slop;
// * within the chosen line the first visible glyph with the strictly
//   smallest horizontal distance wins; no visible glyph means null,
//   even if another line would have had one.
// ---------------------------------------------------------------------------

fn hit_test(data: &[u8]) -> Option<Vec<u8>> {
    let mut r = Reader::new(data);
    let text_len = r.u32()? as usize;
    let line_count = r.u32()? as usize;
    let point_count = r.u32()? as usize;
    let flags = r.u32()?;
    if text_len > MAX_TEXT
        || line_count == 0
        || line_count > MAX_LINES
        || point_count == 0
        || point_count > MAX_POINTS
        || flags & !1 != 0
    {
        return None;
    }
    let has_bounds = flags & 1 == 1;
    let expected = 16usize
        .checked_add(line_count.checked_mul(4)?)?
        .checked_add(if has_bounds {
            line_count.checked_mul(8)?
        } else {
            0
        })?
        .checked_add(text_len.checked_mul(16)?)?
        .checked_add(point_count.checked_mul(12)?)?;
    if data.len() != expected {
        return None;
    }
    if point_count.checked_mul(line_count)? > MAX_WORK {
        return None;
    }

    let mut starts = Vec::with_capacity(line_count);
    for _ in 0..line_count {
        starts.push(r.i32()? as i64);
    }
    // Line ranges, validated the way Kotlin would touch the box array:
    // a non-empty range must lie inside the text, anything else would
    // throw there and must fall back here.
    let mut ranges = Vec::with_capacity(line_count);
    for line in 0..line_count {
        let start = starts[line];
        let end = if line + 1 < line_count {
            starts[line + 1] - 1
        } else {
            text_len as i64
        };
        if start < end && (start < 0 || end > text_len as i64) {
            return None;
        }
        ranges.push((start, end));
    }

    let bounds: Vec<(f32, f32)> = if has_bounds {
        let mut v = Vec::with_capacity(line_count);
        for _ in 0..line_count {
            v.push((r.f32()?, r.f32()?));
        }
        v
    } else {
        Vec::new()
    };

    let boxes_at = r.at;
    let box_at = |i: usize| -> (f32, f32, f32, f32) {
        let at = boxes_at + i * 16;
        let f = |o: usize| f32::from_le_bytes(data[at + o..at + o + 4].try_into().unwrap());
        (f(0), f(4), f(8), f(12))
    };
    r.take(text_len * 16)?;

    // Vertical span per line, computed once for the whole batch. This is
    // the work Kotlin repeats per point when lineBounds is absent.
    let mut spans = Vec::with_capacity(line_count);
    for (line, &(start, end)) in ranges.iter().enumerate() {
        if has_bounds {
            spans.push(bounds[line]);
            continue;
        }
        let mut top = f32::MAX;
        let mut bottom = -f32::MAX;
        if start < end {
            for i in start as usize..end as usize {
                let (l, t, right, b) = box_at(i);
                if right > l && b > t {
                    top = top.min(t);
                    bottom = bottom.max(b);
                }
            }
        }
        spans.push((top, bottom));
    }

    let mut out = Vec::with_capacity(point_count * 8);
    let mut char_budget = MAX_WORK;
    for _ in 0..point_count {
        let x = r.f32()?;
        let y = r.f32()?;
        let slop = r.f32()?;
        let mut best_line: i64 = -1;
        let mut best_distance = f32::MAX;
        for (line, &(top, bottom)) in spans.iter().enumerate() {
            if top > bottom {
                continue;
            }
            let d = if y < top {
                top - y
            } else if y > bottom {
                y - bottom
            } else {
                0.0
            };
            if d < best_distance {
                best_distance = d;
                best_line = line as i64;
            }
        }
        if best_line < 0 || best_distance > slop {
            put_i32(&mut out, -1);
            put_i32(&mut out, -1);
            continue;
        }
        let (start, end) = ranges[best_line as usize];
        let mut best: i64 = -1;
        let mut best_dx = f32::MAX;
        if start < end {
            char_budget = char_budget.checked_sub((end - start) as usize)?;
            for i in start as usize..end as usize {
                let (l, t, right, b) = box_at(i);
                if !(right > l && b > t) {
                    continue;
                }
                let d = if x < l {
                    l - x
                } else if x > right {
                    x - right
                } else {
                    0.0
                };
                if d < best_dx {
                    best_dx = d;
                    best = i as i64;
                }
            }
        }
        put_i32(&mut out, best as i32);
        put_i32(&mut out, best_line as i32);
    }
    if !r.done() {
        return None;
    }
    Some(out)
}

// ---------------------------------------------------------------------------
// a=1: PdfFile.header version scan.
//
// Packet: the head bytes Kotlin reads, min(source size, 1024).
// Output: [0] when "%PDF-" is absent (Kotlin returns null), otherwise
// [1, 3, major, b'.', minor] where the version is the \d\.\d right
// after "%PDF-" or the "1.4" fallback, exactly as the Kotlin regex
// `^\d\.\d` (ASCII digits) on the ISO-8859-1 head string behaves.
// ---------------------------------------------------------------------------

fn header_version(data: &[u8]) -> Option<Vec<u8>> {
    if data.len() > MAX_HEAD {
        return None;
    }
    let needle = b"%PDF-";
    let at = data.windows(needle.len()).position(|w| w == needle);
    let Some(at) = at else {
        return Some(vec![0]);
    };
    let rest = &data[at + needle.len()..];
    let version: [u8; 3] = if rest.len() >= 3
        && rest[0].is_ascii_digit()
        && rest[1] == b'.'
        && rest[2].is_ascii_digit()
    {
        [rest[0], b'.', rest[2]]
    } else {
        *b"1.4"
    };
    Some(vec![1, 3, version[0], version[1], version[2]])
}

// ---------------------------------------------------------------------------
// a=2: PdfFile.streamLength decision.
//
// Packet: i64 data_start, i64 declared, i64 source_size,
// i64 found_offset, u32 declared_present, u32 found_state
// (0 = endstream not scanned yet, 1 = found at found_offset,
// 2 = scanned, not found), u32 head_len, i32 byte_before_found,
// i32 byte_two_before_found, then head_len bytes: the up-to-32 bytes
// starting at data_start + declared that Kotlin's endstreamAt reads
// (only sent when the declared length is in range; then head_len must
// be exactly min(32, bytes remaining), else fall back).
// Byte values are -1 when unread/not applicable, else 0..=255; Kotlin
// only ever compares them against '\n' and '\r'.
// Output: i64 length, u32 status (0 = final length, 1 = caller must
// scan for "endstream" and call again with found_state 1 or 2).
// ---------------------------------------------------------------------------

fn is_space(c: u8) -> bool {
    matches!(c, 0 | 9 | 10 | 12 | 13 | 32)
}

fn endstream_at(head: &[u8]) -> bool {
    let mut i = 0;
    while i < head.len() && is_space(head[i]) {
        i += 1;
    }
    head[i..].starts_with(b"endstream")
}

fn stream_length(data: &[u8]) -> Option<Vec<u8>> {
    let mut r = Reader::new(data);
    let data_start = r.i64()?;
    let declared = r.i64()?;
    let source_size = r.i64()?;
    let found_offset = r.i64()?;
    let declared_present = r.u32()?;
    let found_state = r.u32()?;
    let head_len = r.u32()? as usize;
    let byte_before = r.i32()?;
    let byte_two_before = r.i32()?;
    let head = r.take(head_len)?;
    if !r.done()
        || data_start < 0
        || source_size < 0
        || declared_present > 1
        || found_state > 2
        || head_len > 32
        || !(-1..=255).contains(&byte_before)
        || !(-1..=255).contains(&byte_two_before)
    {
        return None;
    }
    if found_state == 1 && (found_offset < data_start || found_offset > source_size) {
        return None;
    }

    let declared_in_range = declared_present == 1
        && declared >= 0
        && data_start <= source_size
        && declared <= source_size - data_start;
    if declared_in_range {
        let remaining = source_size - (data_start + declared);
        if head_len as i64 != remaining.min(32) {
            return None;
        }
        if endstream_at(head) {
            return Some(stream_result(declared, 0));
        }
    } else if head_len != 0 {
        return None;
    }

    match found_state {
        0 => Some(stream_result(0, 1)),
        1 => {
            // Kotlin: trim one trailing '\n', then one trailing '\r',
            // never moving before data_start.
            let mut end = found_offset;
            if end > data_start && byte_before == 10 {
                end -= 1;
                if end > data_start && byte_two_before == 13 {
                    end -= 1;
                }
            } else if end > data_start && byte_before == 13 {
                end -= 1;
            }
            Some(stream_result(end - data_start, 0))
        }
        _ => {
            // Kotlin: (declared ?: 0).coerceIn(0, source_size - data_start),
            // which throws when data_start > source_size: fall back so
            // the Kotlin path throws exactly as before.
            if source_size < data_start {
                return None;
            }
            let want = if declared_present == 1 { declared } else { 0 };
            Some(stream_result(want.clamp(0, source_size - data_start), 0))
        }
    }
}

fn stream_result(length: i64, status: u32) -> Vec<u8> {
    let mut out = Vec::with_capacity(12);
    put_i64(&mut out, length);
    put_u32(&mut out, status);
    out
}

// ---------------------------------------------------------------------------
// Dictionary key lists shared by the two merge plans.
// Packet fragment: u32 list_count, then per list u32 key_count, then
// per key u32 unit_count + UTF-16LE units. Caps bound total work;
// exceeding any cap falls back to the Kotlin merge.
// ---------------------------------------------------------------------------

struct KeyBudget {
    keys: usize,
    units: usize,
}

impl KeyBudget {
    fn key(&mut self, r: &mut Reader) -> Option<Vec<u16>> {
        let n = r.u32()? as usize;
        if n > MAX_KEY_UNITS {
            return None;
        }
        self.keys = self.keys.checked_add(1)?;
        self.units = self.units.checked_add(n)?;
        if self.keys > MAX_KEYS || self.units > MAX_TOTAL_UNITS {
            return None;
        }
        let bytes = r.take(n.checked_mul(2)?)?;
        Some(
            bytes
                .chunks_exact(2)
                .map(|p| u16::from_le_bytes([p[0], p[1]]))
                .collect(),
        )
    }
    fn list(&mut self, r: &mut Reader) -> Option<Vec<Vec<u16>>> {
        let count = r.u32()? as usize;
        if count > MAX_KEYS {
            return None;
        }
        let mut keys = Vec::with_capacity(count.min(1024));
        for _ in 0..count {
            keys.push(self.key(r)?);
        }
        Some(keys)
    }
    fn lists(&mut self, r: &mut Reader) -> Option<Vec<Vec<Vec<u16>>>> {
        let count = r.u32()? as usize;
        if count > MAX_SECTIONS {
            return None;
        }
        let mut lists = Vec::with_capacity(count.min(1024));
        for _ in 0..count {
            lists.push(self.list(r)?);
        }
        Some(lists)
    }
}

fn key_is(key: &[u16], ascii: &str) -> bool {
    key.len() == ascii.len()
        && key
            .iter()
            .zip(ascii.bytes())
            .all(|(&unit, byte)| unit == byte as u16)
}

// ---------------------------------------------------------------------------
// a=3: PdfFile.readXref trailer merge plan.
//
// Packet: key lists of every xref section in traversal order (the
// section Kotlin reached first, then each Prev section).
// Output: u32 apply_count, then (u32 section, u32 key_index) records
// in application order. Section 0 becomes the trailer wholesale and
// is not listed; for later sections a key applies only when it is
// neither "Prev" nor "XRefStm" and is not already present in the
// trailer (section 0 keys included), matching the Kotlin merge.
// Prev/XRefStm removal afterwards stays in Kotlin.
// ---------------------------------------------------------------------------

fn xref_merge_plan(data: &[u8]) -> Option<Vec<u8>> {
    let mut r = Reader::new(data);
    let mut budget = KeyBudget { keys: 0, units: 0 };
    let sections = budget.lists(&mut r)?;
    if sections.is_empty() || !r.done() {
        return None;
    }
    let mut present: HashSet<&[u16]> = HashSet::new();
    for key in &sections[0] {
        present.insert(key.as_slice());
    }
    let mut records: Vec<(u32, u32)> = Vec::new();
    for (section, keys) in sections.iter().enumerate().skip(1) {
        for (index, key) in keys.iter().enumerate() {
            if key_is(key, "Prev") || key_is(key, "XRefStm") {
                continue;
            }
            if present.insert(key.as_slice()) {
                records.push((section as u32, index as u32));
            }
        }
    }
    let mut out = Vec::with_capacity(4 + records.len() * 8);
    put_u32(&mut out, records.len() as u32);
    for (section, index) in records {
        put_u32(&mut out, section);
        put_u32(&mut out, index);
    }
    Some(out)
}

// ---------------------------------------------------------------------------
// a=4: PdfFile.repair trailer merge plan.
//
// Packet: key lists of every "trailer" dictionary in file order, then
// u32 xref_occurrence_count, then per occurrence one key (u32
// unit_count + UTF-16LE units). An occurrence is one of
// Root/Info/ID/Encrypt present in an XRef stream dictionary, listed
// in the order Kotlin visits them (streams by ascending object
// number, keys in Root, Info, ID, Encrypt order per stream).
// Output: u32 apply_count, then (u32 kind, u32 index, u32 key_index)
// records: kind 0 = trailer dictionary `index`, key `key_index`,
// applied unconditionally in order so later trailers overwrite
// earlier ones; kind 1 = xref occurrence `index` (key_index 0),
// applied only when the key is still absent after all trailers and
// earlier xref occurrences (Kotlin's putIfAbsent). Security setup,
// packed-object registration, catalog search and Prev/XRefStm
// removal stay in Kotlin, in their original order.
// ---------------------------------------------------------------------------

fn repair_merge_plan(data: &[u8]) -> Option<Vec<u8>> {
    let mut r = Reader::new(data);
    let mut budget = KeyBudget { keys: 0, units: 0 };
    let trailers = budget.lists(&mut r)?;
    let occurrences = r.u32()? as usize;
    if occurrences > MAX_KEYS {
        return None;
    }
    let mut xref_keys = Vec::with_capacity(occurrences.min(1024));
    for _ in 0..occurrences {
        xref_keys.push(budget.key(&mut r)?);
    }
    if !r.done() {
        return None;
    }

    let mut present: HashSet<&[u16]> = HashSet::new();
    let mut records: Vec<(u32, u32, u32)> = Vec::new();
    for (trailer, keys) in trailers.iter().enumerate() {
        for (index, key) in keys.iter().enumerate() {
            present.insert(key.as_slice());
            records.push((0, trailer as u32, index as u32));
        }
    }
    for (index, key) in xref_keys.iter().enumerate() {
        if present.insert(key.as_slice()) {
            records.push((1, index as u32, 0));
        }
    }
    let mut out = Vec::with_capacity(4 + records.len() * 12);
    put_u32(&mut out, records.len() as u32);
    for (kind, index, key_index) in records {
        put_u32(&mut out, kind);
        put_u32(&mut out, index);
        put_u32(&mut out, key_index);
    }
    Some(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    // ----- packet builders -------------------------------------------------
    fn hit_packet(
        starts: &[i32],
        bounds: Option<&[(f32, f32)]>,
        boxes: &[(f32, f32, f32, f32)],
        points: &[(f32, f32, f32)],
    ) -> Vec<u8> {
        let mut data = Vec::new();
        put_u32(&mut data, boxes.len() as u32);
        put_u32(&mut data, starts.len() as u32);
        put_u32(&mut data, points.len() as u32);
        put_u32(&mut data, u32::from(bounds.is_some()));
        for s in starts {
            put_i32(&mut data, *s);
        }
        if let Some(bounds) = bounds {
            for (top, bottom) in bounds {
                data.extend_from_slice(&top.to_le_bytes());
                data.extend_from_slice(&bottom.to_le_bytes());
            }
        }
        for (l, t, r, b) in boxes {
            for v in [l, t, r, b] {
                data.extend_from_slice(&v.to_le_bytes());
            }
        }
        for (x, y, slop) in points {
            for v in [x, y, slop] {
                data.extend_from_slice(&v.to_le_bytes());
            }
        }
        data
    }

    fn hit_results(data: &[u8]) -> Vec<(i32, i32)> {
        let out = process(data, 0, 0).expect("hit packet accepted");
        out.chunks_exact(8)
            .map(|p| {
                (
                    i32::from_le_bytes(p[..4].try_into().unwrap()),
                    i32::from_le_bytes(p[4..].try_into().unwrap()),
                )
            })
            .collect()
    }

    /// Literal transcription of Kotlin `PageText.indexAt`, used as the
    /// reference oracle for generated cases.
    fn kotlin_index_at(
        starts: &[i32],
        bounds: Option<&[(f32, f32)]>,
        boxes: &[(f32, f32, f32, f32)],
        x: f32,
        y: f32,
        slop: f32,
    ) -> (i32, i32) {
        let len = boxes.len() as i64;
        if len == 0 {
            return (-1, -1);
        }
        let line_end = |line: usize| -> i64 {
            if line + 1 < starts.len() {
                starts[line + 1] as i64 - 1
            } else {
                len
            }
        };
        let has_box = |i: usize| boxes[i].2 > boxes[i].0 && boxes[i].3 > boxes[i].1;
        let mut best_line: i64 = -1;
        let mut best_distance = f32::MAX;
        for line in 0..starts.len() {
            let (mut top, mut bottom) = (f32::MAX, -f32::MAX);
            if let Some(bounds) = bounds {
                top = bounds[line].0;
                bottom = bounds[line].1;
            } else {
                for k in starts[line] as i64..line_end(line) {
                    if !has_box(k as usize) {
                        continue;
                    }
                    top = top.min(boxes[k as usize].1);
                    bottom = bottom.max(boxes[k as usize].3);
                }
            }
            if top > bottom {
                continue;
            }
            let d = if y < top {
                top - y
            } else if y > bottom {
                y - bottom
            } else {
                0.0
            };
            if d < best_distance {
                best_distance = d;
                best_line = line as i64;
            }
        }
        if best_line < 0 || best_distance > slop {
            return (-1, -1);
        }
        let mut best: i64 = -1;
        let mut best_dx = f32::MAX;
        for k in starts[best_line as usize] as i64..line_end(best_line as usize) {
            if !has_box(k as usize) {
                continue;
            }
            let (l, _, r, _) = boxes[k as usize];
            let d = if x < l {
                l - x
            } else if x > r {
                x - r
            } else {
                0.0
            };
            if d < best_dx {
                best_dx = d;
                best = k;
            }
        }
        (best as i32, best_line as i32)
    }

    // Two lines: "سلام" (logical order, boxes right-to-left visually)
    // then a newline slot, then "ab". Line starts 0 and 5.
    fn persian_page() -> (Vec<i32>, Vec<(f32, f32, f32, f32)>) {
        let starts = vec![0, 5];
        let boxes = vec![
            (90.0, 10.0, 100.0, 20.0), // س
            (80.0, 10.0, 90.0, 20.0),  // ل
            (70.0, 10.0, 80.0, 20.0),  // ا
            (60.0, 10.0, 70.0, 20.0),  // م
            (0.0, 0.0, 0.0, 0.0),      // \n
            (10.0, 30.0, 20.0, 40.0),  // a
            (20.0, 30.0, 30.0, 40.0),  // b
        ];
        (starts, boxes)
    }

    #[test]
    fn hit_rtl_visual_order_and_lines() {
        let (starts, boxes) = persian_page();
        let points = [
            (95.0, 15.0, 0.0),  // inside س (first logical, rightmost)
            (65.0, 15.0, 0.0),  // inside م (last logical, leftmost)
            (85.0, 15.0, 0.0),  // ل
            (15.0, 35.0, 0.0),  // a
            (25.0, 35.0, 0.0),  // b
            (95.0, 25.0, 0.0),  // between lines, no slop: null
            (95.0, 25.0, 5.0),  // exactly slop away from both: first line
            (95.0, 25.0, 4.9),  // just beyond slop
            (200.0, 15.0, 0.0), // right of line: nearest is س
            (-50.0, 15.0, 0.0), // left of line: nearest is م
            (75.0, 5.0, 5.0),   // above, within slop: ا
            (75.0, 5.0, 4.0),   // above, beyond slop
        ];
        let got = hit_results(&hit_packet(&starts, None, &boxes, &points));
        assert_eq!(
            got,
            [
                (0, 0),
                (3, 0),
                (1, 0),
                (5, 1),
                (6, 1),
                (-1, -1),
                (0, 0),
                (-1, -1),
                (0, 0),
                (3, 0),
                (2, 0),
                (-1, -1),
            ]
        );
    }

    #[test]
    fn hit_bounds_sentinel_and_empty_chosen_line() {
        // Line 0 blank (sentinel bounds), line 1 has bounds but its only
        // glyph is invisible, line 2 normal. Kotlin picks line 1 for a
        // point inside its bounds and returns null without trying line 2.
        let starts = [0, 2, 4];
        let bounds = [(f32::MAX, -f32::MAX), (10.0, 20.0), (30.0, 40.0)];
        let boxes = [
            (0.0, 0.0, 0.0, 0.0),
            (0.0, 0.0, 0.0, 0.0),
            (5.0, 12.0, 5.0, 18.0), // zero width: invisible
            (0.0, 0.0, 0.0, 0.0),
            (5.0, 32.0, 15.0, 38.0),
        ];
        let points = [(7.0, 15.0, 0.0), (7.0, 35.0, 0.0), (7.0, 25.0, 5.0)];
        let got = hit_results(&hit_packet(&starts, Some(&bounds), &boxes, &points));
        assert_eq!(got, [(-1, 1), (4, 2), (-1, 1)]);
    }

    #[test]
    fn hit_ties_first_wins_and_overlap() {
        // Overlapping glyphs (combining mark shares the base box) and
        // two lines with identical spans: first line / first glyph win.
        let starts = [0, 3];
        let boxes = [
            (10.0, 0.0, 20.0, 10.0),
            (10.0, 0.0, 20.0, 10.0),
            (0.0, 0.0, 0.0, 0.0),
            (10.0, 0.0, 20.0, 10.0),
            (30.0, 0.0, 40.0, 10.0),
        ];
        let points = [(15.0, 5.0, 0.0), (25.0, 5.0, 0.0)];
        // x=25 is 5 from glyph 0/1's right edge; glyph 1 ties glyph 0.
        let got = hit_results(&hit_packet(&starts, None, &boxes, &points));
        assert_eq!(got, [(0, 0), (0, 0)]);
    }

    #[test]
    fn hit_nan_and_infinity_match_kotlin() {
        let (starts, boxes) = persian_page();
        let points = [
            (f32::NAN, 15.0, 0.0),       // dx 0 everywhere: first visible
            (95.0, f32::NAN, 0.0),       // d 0 on first line
            (95.0, 25.0, f32::NAN),      // distance > NaN is false: hit
            (f32::INFINITY, 15.0, 0.0),  // dx inf, never < MAX: null index
            (95.0, f32::INFINITY, 1e30), // d inf, never < MAX: no line
            (f32::NEG_INFINITY, 35.0, 0.0),
        ];
        let got = hit_results(&hit_packet(&starts, None, &boxes, &points));
        assert_eq!(got, [(0, 0), (0, 0), (0, 0), (-1, 0), (-1, -1), (-1, 1)]);
        for (point, expected) in points.iter().zip(got.iter()) {
            assert_eq!(
                kotlin_index_at(&starts, None, &boxes, point.0, point.1, point.2),
                *expected
            );
        }
    }

    #[test]
    fn hit_generated_cases_match_kotlin_oracle() {
        // Deterministic pseudo-random pages: mixed visible/invisible
        // boxes, RTL and LTR runs, with and without cached bounds.
        let mut state = 0x2545_F491u32;
        let mut next = move || {
            state = state.wrapping_mul(1_664_525).wrapping_add(1_013_904_223);
            (state >> 8) as f32 / 16_777_216.0
        };
        for round in 0..40 {
            let lines = 1 + (next() * 6.0) as usize;
            let mut starts = Vec::new();
            let mut boxes = Vec::new();
            for line in 0..lines {
                starts.push(boxes.len() as i32);
                let glyphs = (next() * 12.0) as usize;
                let rtl = next() < 0.5;
                for g in 0..glyphs {
                    let x = if rtl {
                        200.0 - g as f32 * 11.0
                    } else {
                        g as f32 * 11.0
                    };
                    let y = line as f32 * 24.0 + next() * 3.0;
                    if next() < 0.15 {
                        boxes.push((0.0, 0.0, 0.0, 0.0));
                    } else {
                        boxes.push((x, y, x + 9.0, y + 14.0));
                    }
                }
                if line + 1 < lines {
                    boxes.push((0.0, 0.0, 0.0, 0.0)); // newline slot
                }
            }
            if boxes.is_empty() {
                boxes.push((0.0, 0.0, 0.0, 0.0));
            }
            let bounds: Vec<(f32, f32)> = (0..lines)
                .map(|line| {
                    if next() < 0.2 {
                        (f32::MAX, -f32::MAX)
                    } else {
                        (line as f32 * 24.0, line as f32 * 24.0 + 16.0)
                    }
                })
                .collect();
            let use_bounds = round % 2 == 0;
            let points: Vec<(f32, f32, f32)> = (0..24)
                .map(|_| (next() * 260.0 - 30.0, next() * 170.0 - 20.0, next() * 20.0))
                .collect();
            let packet = hit_packet(
                &starts,
                use_bounds.then_some(bounds.as_slice()),
                &boxes,
                &points,
            );
            let got = hit_results(&packet);
            for (point, expected) in points.iter().zip(got.iter()) {
                let oracle = kotlin_index_at(
                    &starts,
                    use_bounds.then_some(bounds.as_slice()),
                    &boxes,
                    point.0,
                    point.1,
                    point.2,
                );
                assert_eq!(oracle, *expected, "round {round} point {point:?}");
            }
        }
    }

    #[test]
    fn hit_malformed_and_caps() {
        let (starts, boxes) = persian_page();
        let good = hit_packet(&starts, None, &boxes, &[(95.0, 15.0, 0.0)]);
        for len in 0..good.len() {
            assert!(process(&good[..len], 0, 0).is_none(), "truncated {len}");
        }
        let mut extra = good.clone();
        extra.push(0);
        assert!(process(&extra, 0, 0).is_none());
        let mut bad_flags = good.clone();
        bad_flags[12] = 2;
        assert!(process(&bad_flags, 0, 0).is_none());
        // Line range outside the text would throw in Kotlin: fall back.
        let bad_range = hit_packet(&[0, 99], None, &boxes, &[(0.0, 0.0, 0.0)]);
        assert!(process(&bad_range, 0, 0).is_none());
        let bad_negative = hit_packet(&[-3], None, &boxes, &[(0.0, 0.0, 0.0)]);
        assert!(process(&bad_negative, 0, 0).is_none());
        // Empty text with the EMPTY page shape: every point null.
        let empty = hit_packet(&[0], None, &[], &[(1.0, 1.0, 10.0)]);
        assert_eq!(hit_results(&empty), [(-1, -1)]);
        // Caps: text, points, and points*lines work.
        let mut header = Vec::new();
        for v in [250_001u32, 1, 1, 0] {
            put_u32(&mut header, v);
        }
        assert!(process(&header, 0, 0).is_none());
        let mut header = Vec::new();
        for v in [0u32, 1, 65_537, 0] {
            put_u32(&mut header, v);
        }
        assert!(process(&header, 0, 0).is_none());
        assert!(process(&good, 0, 1).is_none());
        assert!(process(&good, 5, 0).is_none());
        assert!(process(&good, -1, 0).is_none());
    }

    // ----- header version --------------------------------------------------
    #[test]
    fn header_versions() {
        let cases: &[(&[u8], &[u8])] = &[
            (b"%PDF-1.7\nrest", &[1, 3, b'1', b'.', b'7']),
            (b"%PDF-2.0", &[1, 3, b'2', b'.', b'0']),
            (b"junk%PDF-1.4", &[1, 3, b'1', b'.', b'4']),
            (b"\x00\x01%PDF-1.3", &[1, 3, b'1', b'.', b'3']),
            (b"%PDF-", &[1, 3, b'1', b'.', b'4']),
            (b"%PDF-1", &[1, 3, b'1', b'.', b'4']),
            (b"%PDF-12.3", &[1, 3, b'1', b'.', b'4']),
            (b"%PDF-a.b", &[1, 3, b'1', b'.', b'4']),
            (b"%PDF-1.x", &[1, 3, b'1', b'.', b'4']),
            (b"not a pdf", &[0]),
            (b"", &[0]),
            (b"%PDF", &[0]),
            // First occurrence wins, even a bogus one in leading junk.
            (b"%PDF-x %PDF-1.7", &[1, 3, b'1', b'.', b'4']),
        ];
        for (input, expected) in cases {
            assert_eq!(process(input, 1, 0).unwrap(), *expected, "{input:?}");
        }
        assert!(process(&vec![b'x'; 1025], 1, 0).is_none());
        assert_eq!(process(&vec![b'x'; 1024], 1, 0).unwrap(), [0]);
    }

    // ----- stream length ---------------------------------------------------
    fn stream_packet(
        data_start: i64,
        declared: Option<i64>,
        source_size: i64,
        found_state: u32,
        found_offset: i64,
        byte_before: i32,
        byte_two_before: i32,
        head: &[u8],
    ) -> Vec<u8> {
        let mut data = Vec::new();
        put_i64(&mut data, data_start);
        put_i64(&mut data, declared.unwrap_or(0));
        put_i64(&mut data, source_size);
        put_i64(&mut data, found_offset);
        put_u32(&mut data, u32::from(declared.is_some()));
        put_u32(&mut data, found_state);
        put_u32(&mut data, head.len() as u32);
        put_i32(&mut data, byte_before);
        put_i32(&mut data, byte_two_before);
        data.extend_from_slice(head);
        data
    }

    fn stream_result_of(data: &[u8]) -> (i64, u32) {
        let out = process(data, 2, 0).expect("stream packet accepted");
        assert_eq!(out.len(), 12);
        (
            i64::from_le_bytes(out[..8].try_into().unwrap()),
            u32::from_le_bytes(out[8..].try_into().unwrap()),
        )
    }

    #[test]
    fn stream_declared_length_accepted() {
        // Declared 100 from offset 50 in a 1000-byte file; the 32 head
        // bytes at 150 start with whitespace then "endstream".
        let mut head = b"\r\nendstream".to_vec();
        head.resize(32, b' ');
        let packet = stream_packet(50, Some(100), 1000, 0, 0, -1, -1, &head);
        assert_eq!(stream_result_of(&packet), (100, 0));
        // Declared length reaching exactly EOF: head is empty, so
        // endstreamAt is false and a scan is requested.
        let packet = stream_packet(50, Some(950), 1000, 0, 0, -1, -1, &[]);
        assert_eq!(stream_result_of(&packet), (0, 1));
        // Zero-length stream immediately followed by endstream.
        let mut head = b"endstream".to_vec();
        head.resize(32, 0);
        let packet = stream_packet(50, Some(0), 1000, 0, 0, -1, -1, &head);
        assert_eq!(stream_result_of(&packet), (0, 0));
        // All PDF whitespace kinds are skipped before the keyword.
        let mut head = vec![0, 9, 10, 12, 13, 32];
        head.extend_from_slice(b"endstream");
        head.resize(32, b'x');
        let packet = stream_packet(0, Some(10), 1000, 0, 0, -1, -1, &head);
        assert_eq!(stream_result_of(&packet), (10, 0));
        // A comment byte is not whitespace: declared length rejected.
        let mut head = b"%endstream".to_vec();
        head.resize(32, b' ');
        let packet = stream_packet(0, Some(10), 1000, 0, 0, -1, -1, &head);
        assert_eq!(stream_result_of(&packet), (0, 1));
    }

    #[test]
    fn stream_scan_trimming() {
        // found at 200, data from 50: "\r\n" before the keyword trims 2.
        let packet = stream_packet(50, Some(999), 1000, 1, 200, 10, 13, &[]);
        // declared 999 is out of range (50+999 > 1000): no head allowed.
        assert_eq!(stream_result_of(&packet), (148, 0));
        // Only '\n' before: trims 1. Only '\r': trims 1. Neither: 0.
        let p = stream_packet(50, None, 1000, 1, 200, 10, b'x' as i32, &[]);
        assert_eq!(stream_result_of(&p), (149, 0));
        let p = stream_packet(50, None, 1000, 1, 200, 13, 10, &[]);
        assert_eq!(stream_result_of(&p), (149, 0));
        let p = stream_packet(50, None, 1000, 1, 200, b'x' as i32, 10, &[]);
        assert_eq!(stream_result_of(&p), (150, 0));
        // Keyword at data_start: empty stream, no trimming past start.
        let p = stream_packet(50, None, 1000, 1, 50, -1, -1, &[]);
        assert_eq!(stream_result_of(&p), (0, 0));
        // Single '\n' byte is the whole stream data: trims to empty.
        let p = stream_packet(50, None, 1000, 1, 51, 10, -1, &[]);
        assert_eq!(stream_result_of(&p), (0, 0));
        // Unreadable byte before (-1) trims nothing.
        let p = stream_packet(50, None, 1000, 1, 200, -1, -1, &[]);
        assert_eq!(stream_result_of(&p), (150, 0));
    }

    #[test]
    fn stream_not_found_coerces_declared() {
        let p = stream_packet(50, Some(10_000), 1000, 2, 0, -1, -1, &[]);
        assert_eq!(stream_result_of(&p), (950, 0));
        let p = stream_packet(50, Some(-5), 1000, 2, 0, -1, -1, &[]);
        assert_eq!(stream_result_of(&p), (0, 0));
        let p = stream_packet(50, None, 1000, 2, 0, -1, -1, &[]);
        assert_eq!(stream_result_of(&p), (0, 0));
        // In-range declared: the head bytes travel in both phases; a
        // non-"endstream" head leaves the coerced declared length.
        let p = stream_packet(50, Some(120), 1000, 2, 0, -1, -1, &[b'x'; 32]);
        assert_eq!(stream_result_of(&p), (120, 0));
        // data_start past EOF: Kotlin coerceIn throws; fall back.
        let p = stream_packet(2000, Some(10), 1000, 2, 0, -1, -1, &[]);
        assert!(process(&p, 2, 0).is_none());
    }

    #[test]
    fn stream_malformed() {
        let good = stream_packet(50, Some(100), 1000, 0, 0, -1, -1, &[b'x'; 32]);
        for len in 0..good.len() {
            assert!(process(&good[..len], 2, 0).is_none(), "truncated {len}");
        }
        // Head length must match the bytes Kotlin would have read.
        let short_head = stream_packet(50, Some(100), 1000, 0, 0, -1, -1, &[b'x'; 31]);
        assert!(process(&short_head, 2, 0).is_none());
        // Head sent although declared is out of range.
        let stray_head = stream_packet(50, Some(9999), 1000, 0, 0, -1, -1, &[b'x'; 4]);
        assert!(process(&stray_head, 2, 0).is_none());
        // Found offset before the stream data.
        let bad_found = stream_packet(50, None, 1000, 1, 49, -1, -1, &[]);
        assert!(process(&bad_found, 2, 0).is_none());
        let bad_state = stream_packet(50, None, 1000, 3, 0, -1, -1, &[]);
        assert!(process(&bad_state, 2, 0).is_none());
        let bad_byte = stream_packet(50, None, 1000, 1, 200, 256, -1, &[]);
        assert!(process(&bad_byte, 2, 0).is_none());
        let bad_start = stream_packet(-1, None, 1000, 2, 0, -1, -1, &[]);
        assert!(process(&bad_start, 2, 0).is_none());
    }

    // ----- merge plans -----------------------------------------------------
    fn key_packet(lists: &[&[&str]]) -> Vec<u8> {
        let mut data = Vec::new();
        put_u32(&mut data, lists.len() as u32);
        for list in lists {
            put_u32(&mut data, list.len() as u32);
            for key in *list {
                let units: Vec<u16> = key.encode_utf16().collect();
                put_u32(&mut data, units.len() as u32);
                for unit in units {
                    data.extend_from_slice(&unit.to_le_bytes());
                }
            }
        }
        data
    }

    fn records<const N: usize>(out: &[u8]) -> Vec<[u32; N]> {
        let count = u32::from_le_bytes(out[..4].try_into().unwrap()) as usize;
        assert_eq!(out.len(), 4 + count * 4 * N);
        (0..count)
            .map(|i| {
                let mut record = [0u32; N];
                for (j, slot) in record.iter_mut().enumerate() {
                    let at = 4 + (i * N + j) * 4;
                    *slot = u32::from_le_bytes(out[at..at + 4].try_into().unwrap());
                }
                record
            })
            .collect()
    }

    #[test]
    fn xref_merge_first_section_wins() {
        let packet = key_packet(&[
            &["Size", "Root", "Prev", "Info"],
            &["Root", "Prev", "Encrypt", "XRefStm", "ID"],
            &["Encrypt", "ID", "W"],
        ]);
        let out = process(&packet, 3, 0).unwrap();
        // Encrypt + ID from section 1; section 2 adds only W.
        assert_eq!(records::<2>(&out), [[1, 2], [1, 4], [2, 2]]);
    }

    #[test]
    fn xref_merge_single_and_empty_sections() {
        let out = process(&key_packet(&[&["Root", "Prev"]]), 3, 0).unwrap();
        assert_eq!(records::<2>(&out), Vec::<[u32; 2]>::new());
        let out = process(&key_packet(&[&[], &["Root"], &[]]), 3, 0).unwrap();
        assert_eq!(records::<2>(&out), [[1, 0]]);
        // No sections at all is a caller bug: fall back.
        assert!(process(&key_packet(&[]), 3, 0).is_none());
        // Duplicate key inside a later section applies once.
        let out = process(&key_packet(&[&["Size"], &["Root", "Root"]]), 3, 0).unwrap();
        assert_eq!(records::<2>(&out), [[1, 0]]);
        // "Prev" with different case is an ordinary key.
        let out = process(&key_packet(&[&["Size"], &["prev", "PREV"]]), 3, 0).unwrap();
        assert_eq!(records::<2>(&out), [[1, 0], [1, 1]]);
    }

    #[test]
    fn repair_merge_trailers_overwrite_xref_fills_gaps() {
        let mut packet = key_packet(&[&["Root", "Size", "Prev"], &["Root", "Encrypt"]]);
        // XRef occurrences: Root (already present), ID (new), ID again.
        put_u32(&mut packet, 3);
        for key in ["Root", "ID", "ID"] {
            let units: Vec<u16> = key.encode_utf16().collect();
            put_u32(&mut packet, units.len() as u32);
            for unit in units {
                packet.extend_from_slice(&unit.to_le_bytes());
            }
        }
        let out = process(&packet, 4, 0).unwrap();
        assert_eq!(
            records::<3>(&out),
            [
                [0, 0, 0],
                [0, 0, 1],
                [0, 0, 2],
                [0, 1, 0],
                [0, 1, 1],
                [1, 1, 0],
            ]
        );
    }

    #[test]
    fn repair_merge_no_trailers() {
        let mut packet = key_packet(&[]);
        put_u32(&mut packet, 2);
        for key in ["Root", "Info"] {
            let units: Vec<u16> = key.encode_utf16().collect();
            put_u32(&mut packet, units.len() as u32);
            for unit in units {
                packet.extend_from_slice(&unit.to_le_bytes());
            }
        }
        let out = process(&packet, 4, 0).unwrap();
        assert_eq!(records::<3>(&out), [[1, 0, 0], [1, 1, 0]]);
    }

    #[test]
    fn merge_keys_are_utf16_exact() {
        // Persian key and a lone-surrogate key: equality is by code
        // unit, so a repeated key applies once and distinct units
        // never collide.
        let mut packet = Vec::new();
        put_u32(&mut packet, 2); // sections
        put_u32(&mut packet, 1); // section 0 keys
        let persian: Vec<u16> = "ریشه".encode_utf16().collect();
        put_u32(&mut packet, persian.len() as u32);
        for unit in &persian {
            packet.extend_from_slice(&unit.to_le_bytes());
        }
        put_u32(&mut packet, 3); // section 1 keys
        for units in [persian.clone(), vec![0xD800], vec![0xD800, 0xDC00]] {
            put_u32(&mut packet, units.len() as u32);
            for unit in units {
                packet.extend_from_slice(&unit.to_le_bytes());
            }
        }
        let out = process(&packet, 3, 0).unwrap();
        assert_eq!(records::<2>(&out), [[1, 1], [1, 2]]);
    }

    #[test]
    fn merge_malformed_and_caps() {
        let good = key_packet(&[&["Root"], &["Info", "ID"]]);
        for len in 0..good.len() {
            assert!(process(&good[..len], 3, 0).is_none(), "truncated {len}");
        }
        let mut extra = good.clone();
        extra.push(0);
        assert!(process(&extra, 3, 0).is_none());
        // Repair packet missing its occurrence count.
        assert!(process(&good, 4, 0).is_none());
        // Section count cap.
        let mut packet = Vec::new();
        put_u32(&mut packet, 4097);
        assert!(process(&packet, 3, 0).is_none());
        // Key length cap.
        let mut packet = Vec::new();
        put_u32(&mut packet, 1);
        put_u32(&mut packet, 1);
        put_u32(&mut packet, 1025);
        assert!(process(&packet, 3, 0).is_none());
        // Total key cap: header alone claiming too many keys in a list.
        let mut packet = Vec::new();
        put_u32(&mut packet, 1);
        put_u32(&mut packet, 262_145);
        assert!(process(&packet, 3, 0).is_none());
    }

    #[test]
    fn merge_generated_matches_naive_model() {
        let pool = [
            "Root", "Info", "ID", "Encrypt", "Prev", "XRefStm", "Size", "W",
        ];
        let mut state = 0x9E37_79B9u32;
        let mut next = move || {
            state = state.wrapping_mul(1_664_525).wrapping_add(1_013_904_223);
            (state >> 16) as usize
        };
        for _ in 0..60 {
            let sections: Vec<Vec<&str>> = (0..1 + next() % 5)
                .map(|_| (0..next() % 7).map(|_| pool[next() % pool.len()]).collect())
                .collect();
            let lists: Vec<&[&str]> = sections.iter().map(|s| s.as_slice()).collect();
            let out = process(&key_packet(&lists), 3, 0).unwrap();
            // Naive Kotlin merge.
            let mut present: HashSet<&str> = sections[0].iter().copied().collect();
            let mut expected = Vec::new();
            for (section, keys) in sections.iter().enumerate().skip(1) {
                for (index, key) in keys.iter().enumerate() {
                    if *key == "Prev" || *key == "XRefStm" {
                        continue;
                    }
                    if present.insert(key) {
                        expected.push([section as u32, index as u32]);
                    }
                }
            }
            assert_eq!(records::<2>(&out), expected);
        }
    }
}
