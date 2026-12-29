//! Bounded engine for `core/fs/Mounts.kt` (toolBytes op 97).
//!
//! Reproduces `/proc/self/mounts` parsing (Java regex `\s` field split,
//! octal unescape), longest-prefix `mountOf` with the reversed-scan
//! tie-break (later duplicate mount point wins) and `readOnly`
//! exactly, on raw UTF-16 unit slices. Kotlin supplies the canonical
//! path, `canWrite`, and `viaRoot` facts for `readOnly`.
//!
//! One deliberate boundary: line trimming uses Kotlin `String.trim()`
//! (Unicode whitespace). This engine implements the exact
//! `Character.isWhitespace` set; the Kotlin adapter falls back if the
//! text contains U+00A0/U+2007/U+202F (non-breaking spaces, the only
//! chars where Kotlin/JVM trim could differ), so behaviour stays exact.
//!
//! Packet (little-endian u32; string = u32 unit count + UTF-16LE units).
//! Sub-op in `a`:
//!   0 parse          : input = text string.
//!                      output = u32 count; per entry device, point, type
//!                      strings, u32 optionCount, option strings.
//!   1 mountOf        : input = entries, path string.
//!                      output = i32 entry index, -1 for none.
//!   2 readOnly       : input = entries, path string; `b` bit0 = viaRoot,
//!                      bit1 = canWrite. output = u32 flag, i32 mount index.
//!   entries = u32 count; per entry point, type strings, u32 optionCount,
//!             option strings (device is not needed by ops 1/2).
//! Malformed, trailing, or over-bound input returns None (Kotlin falls
//! back to the original implementation).

const MAX_ENTRIES: usize = 100_000;
const MAX_OPTIONS: usize = 4_096;
const MAX_UNITS: usize = 8_000_000;
const MAX_STR: usize = 65_535;
const MAX_OUT: usize = 64 * 1024 * 1024;
const SLASH: &[u8] = &[0x2f, 0x00];

const STORAGE_VIEWS: &[&str] = &["fuse", "fuseblk", "sdcardfs", "esdfs"];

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
    /// The mounts text may exceed MAX_STR; it is bounded by the unit budget.
    fn text(&mut self) -> Option<&'a [u8]> {
        let units = self.u32()? as usize;
        self.budget = self.budget.checked_sub(units)?;
        let end = self.pos.checked_add(units.checked_mul(2)?)?;
        let s = self.data.get(self.pos..end)?;
        self.pos = end;
        Some(s)
    }
    fn done(&self) -> bool {
        self.pos == self.data.len()
    }
}

fn units(s: &[u8]) -> usize {
    s.len() / 2
}
fn unit(s: &[u8], i: usize) -> u16 {
    u16::from_le_bytes([s[i * 2], s[i * 2 + 1]])
}
fn eq_ascii(s: &[u8], ascii: &str) -> bool {
    units(s) == ascii.len()
        && ascii
            .bytes()
            .enumerate()
            .all(|(i, b)| unit(s, i) == b as u16)
}
fn in_set(s: &[u8], set: &[&str]) -> bool {
    set.iter().any(|&v| eq_ascii(s, v))
}
fn push_u32(out: &mut Vec<u8>, n: u32) {
    out.extend_from_slice(&n.to_le_bytes());
}
fn push_str(out: &mut Vec<u8>, s: &[u8]) {
    push_u32(out, units(s) as u32);
    out.extend_from_slice(s);
}
fn push_units(out: &mut Vec<u8>, s: &[u16]) {
    push_u32(out, s.len() as u32);
    for c in s {
        out.extend_from_slice(&c.to_le_bytes());
    }
}

/// `Character.isWhitespace` — the set Kotlin `trim()` removes on JVM,
/// minus the non-breaking spaces the adapter guards (see module docs).
fn kotlin_whitespace(c: u16) -> bool {
    matches!(c,
        0x09..=0x0d | 0x1c..=0x1f | 0x20 | 0x1680 | 0x2000..=0x2006
        | 0x2008..=0x200a | 0x2028 | 0x2029 | 0x205f | 0x3000)
}
/// Java regex `\s` = [ \t\n\x0B\f\r], ASCII only.
fn java_space(c: u16) -> bool {
    matches!(c, 0x09 | 0x0a | 0x0b | 0x0c | 0x0d | 0x20)
}

/// Kotlin `unescape`: replace `\` + exactly 3 octal digits with the char
/// of that octal value (0..=511), scanning left to right without overlap.
fn unescape(s: &[u8]) -> Vec<u16> {
    let n = units(s);
    let mut out: Vec<u16> = Vec::with_capacity(n);
    let mut i = 0;
    while i < n {
        let c = unit(s, i);
        if c == 0x5c && i + 3 < n {
            let (d1, d2, d3) = (unit(s, i + 1), unit(s, i + 2), unit(s, i + 3));
            if (0x30..=0x37).contains(&d1)
                && (0x30..=0x37).contains(&d2)
                && (0x30..=0x37).contains(&d3)
            {
                out.push(((d1 - 0x30) << 6) | ((d2 - 0x30) << 3) | (d3 - 0x30));
                i += 4;
                continue;
            }
        }
        out.push(c);
        i += 1;
    }
    out
}

fn parse(text: &[u8]) -> Option<Vec<u8>> {
    // First pass collects entries so the count can lead the packet.
    // (device, point) are unescaped copies; type/options stay slices.
    struct Entry<'a> {
        device: Vec<u16>,
        point: Vec<u16>,
        ty: &'a [u8],
        options: &'a [u8],
    }
    let mut entries: Vec<Entry> = Vec::new();
    let n = units(text);
    let mut start = 0usize;
    let mut i = 0usize;
    // Kotlin lineSequence delimiters: \r\n, \n, \r. A trailing empty
    // segment is yielded here too; it trims to empty and is skipped,
    // exactly like Kotlin's skipped <4-field lines.
    loop {
        let at_end = i >= n;
        if at_end || unit(text, i) == 0x0a || unit(text, i) == 0x0d {
            let line = &text[start * 2..i * 2];
            // trim()
            let mut lo = 0;
            let mut hi = units(line);
            while lo < hi && kotlin_whitespace(unit(line, lo)) {
                lo += 1;
            }
            while hi > lo && kotlin_whitespace(unit(line, hi - 1)) {
                hi -= 1;
            }
            let line = &line[lo * 2..hi * 2];
            // split(Regex("\\s+")): after trim, fields are the maximal
            // runs of non-Java-space units (no leading/trailing empties).
            let mut fields: Vec<&[u8]> = Vec::new();
            let m = units(line);
            let mut j = 0;
            while j < m {
                if java_space(unit(line, j)) {
                    j += 1;
                    continue;
                }
                let fstart = j;
                while j < m && !java_space(unit(line, j)) {
                    j += 1;
                }
                fields.push(&line[fstart * 2..j * 2]);
            }
            if fields.len() >= 4 {
                if entries.len() >= MAX_ENTRIES {
                    return None;
                }
                entries.push(Entry {
                    device: unescape(fields[0]),
                    point: unescape(fields[1]),
                    ty: fields[2],
                    options: fields[3],
                });
            }
            if at_end {
                break;
            }
            // Consume \r\n as one delimiter.
            if unit(text, i) == 0x0d && i + 1 < n && unit(text, i + 1) == 0x0a {
                i += 1;
            }
            i += 1;
            start = i;
        } else {
            i += 1;
        }
    }
    let mut out: Vec<u8> = Vec::new();
    push_u32(&mut out, entries.len() as u32);
    for e in &entries {
        push_units(&mut out, &e.device);
        push_units(&mut out, &e.point);
        push_str(&mut out, e.ty);
        // options.split(',') keeps empty pieces, including trailing.
        let opts = e.options;
        let count = (0..units(opts)).filter(|&k| unit(opts, k) == 0x2c).count() + 1;
        if count > MAX_OPTIONS {
            return None;
        }
        push_u32(&mut out, count as u32);
        let mut piece_start = 0usize;
        for k in 0..=units(opts) {
            if k == units(opts) || unit(opts, k) == 0x2c {
                push_str(&mut out, &opts[piece_start * 2..k * 2]);
                piece_start = k + 1;
            }
        }
    }
    finish(out)
}

struct Mount<'a> {
    point: &'a [u8],
    ty: &'a [u8],
    read_only: bool,
}

fn read_entries<'a>(r: &mut Reader<'a>) -> Option<Vec<Mount<'a>>> {
    let n = r.count(MAX_ENTRIES)?;
    let mut entries: Vec<Mount> = Vec::with_capacity(n);
    for _ in 0..n {
        let point = r.string()?;
        let ty = r.string()?;
        let m = r.count(MAX_OPTIONS)?;
        let mut read_only = false;
        for _ in 0..m {
            if eq_ascii(r.string()?, "ro") {
                read_only = true;
            }
        }
        entries.push(Mount {
            point,
            ty,
            read_only,
        });
    }
    Some(entries)
}

/// Kotlin `mountOf(path, entries)`: p = path.trimEnd('/').ifEmpty { "/" };
/// entries.asReversed().filter { point == "/" || p == point ||
/// p.startsWith(point.trimEnd('/') + "/") }.maxByOrNull { point.length }.
/// maxByOrNull keeps the first maximum in reversed order, so among equal
/// point lengths the later entry in the original list wins.
fn mount_of(entries: &[Mount], path: &[u8]) -> Option<usize> {
    let mut end = units(path);
    while end > 0 && unit(path, end - 1) == 0x2f {
        end -= 1;
    }
    let p: &[u8] = if end == 0 { SLASH } else { &path[..end * 2] };
    let mut best: Option<usize> = None;
    let mut best_len = 0usize;
    for (idx, m) in entries.iter().enumerate().rev() {
        let point = m.point;
        let matches = eq_ascii(point, "/") || p == point || {
            let mut pend = units(point);
            while pend > 0 && unit(point, pend - 1) == 0x2f {
                pend -= 1;
            }
            // p.startsWith(point.trimEnd('/') + "/")
            units(p) > pend && p[..pend * 2] == point[..pend * 2] && unit(p, pend) == 0x2f
        };
        if matches && (best.is_none() || units(point) > best_len) {
            best = Some(idx);
            best_len = units(point);
        }
    }
    best
}

pub fn process(data: &[u8], a: i32, b: i32) -> Option<Vec<u8>> {
    let mut r = Reader::new(data);
    let mut out: Vec<u8> = Vec::new();
    match a {
        0 => {
            let text = r.text()?;
            if !r.done() {
                return None;
            }
            return parse(text);
        }
        1 | 2 => {
            let entries = read_entries(&mut r)?;
            let path = r.string()?;
            if !r.done() {
                return None;
            }
            let idx = mount_of(&entries, path);
            if a == 1 {
                push_u32(&mut out, idx.map(|i| i as u32).unwrap_or(u32::MAX));
            } else {
                let via_root = b & 1 != 0;
                let can_write = b & 2 != 0;
                let ro_fs = idx
                    .map(|i| entries[i].read_only && !in_set(entries[i].ty, STORAGE_VIEWS))
                    .unwrap_or(false);
                let flag = ro_fs || (!via_root && !can_write);
                push_u32(&mut out, flag as u32);
                push_u32(&mut out, idx.map(|i| i as u32).unwrap_or(u32::MAX));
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
    fn get_str(bytes: &[u8], pos: &mut usize) -> Vec<u16> {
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
    }
    fn get_u32(bytes: &[u8], pos: &mut usize) -> u32 {
        let v = u32::from_le_bytes(bytes[*pos..*pos + 4].try_into().unwrap());
        *pos += 4;
        v
    }

    #[derive(Debug, PartialEq)]
    struct Parsed {
        device: Vec<u16>,
        point: Vec<u16>,
        ty: Vec<u16>,
        options: Vec<Vec<u16>>,
    }
    fn parse_text(text: &str) -> Vec<Parsed> {
        let mut p = Vec::new();
        put_str(&mut p, &u(text));
        let out = process(&p, 0, 0).unwrap();
        let mut pos = 0;
        let count = get_u32(&out, &mut pos) as usize;
        let mut entries = Vec::new();
        for _ in 0..count {
            let device = get_str(&out, &mut pos);
            let point = get_str(&out, &mut pos);
            let ty = get_str(&out, &mut pos);
            let m = get_u32(&out, &mut pos) as usize;
            let options = (0..m).map(|_| get_str(&out, &mut pos)).collect();
            entries.push(Parsed {
                device,
                point,
                ty,
                options,
            });
        }
        assert_eq!(pos, out.len());
        entries
    }

    fn entries_packet(entries: &[(&str, &str, &[&str])], path: &str) -> Vec<u8> {
        let mut p = Vec::new();
        p.extend_from_slice(&(entries.len() as u32).to_le_bytes());
        for (point, ty, options) in entries {
            put_str(&mut p, &u(point));
            put_str(&mut p, &u(ty));
            p.extend_from_slice(&(options.len() as u32).to_le_bytes());
            for o in *options {
                put_str(&mut p, &u(o));
            }
        }
        put_str(&mut p, &u(path));
        p
    }
    fn mount_index(entries: &[(&str, &str, &[&str])], path: &str) -> i32 {
        let out = process(&entries_packet(entries, path), 1, 0).unwrap();
        i32::from_le_bytes(out[..4].try_into().unwrap())
    }
    #[test]
    fn parse_basic() {
        let e = parse_text(
            "/dev/block/dm-0 / erofs ro,seclabel,relatime 0 0\n\
             tmpfs /dev tmpfs rw,nosuid 0 0\n",
        );
        assert_eq!(e.len(), 2);
        assert_eq!(e[0].device, u("/dev/block/dm-0"));
        assert_eq!(e[0].point, u("/"));
        assert_eq!(e[0].ty, u("erofs"));
        assert_eq!(e[0].options, vec![u("ro"), u("seclabel"), u("relatime")]);
        assert_eq!(e[1].point, u("/dev"));
    }

    #[test]
    fn parse_escaped_spaces_and_octal() {
        // \040 = space, \011 = tab, \134 = backslash, \777 = U+01FF.
        let e = parse_text("/dev/sd\\040a /mnt/my\\040disk\\011x ext4 rw 0 0\n");
        assert_eq!(e[0].device, u("/dev/sd a"));
        assert_eq!(e[0].point, u("/mnt/my disk\tx"));
        let e = parse_text("a\\134b /x\\777y ext4 rw 0 0");
        assert_eq!(e[0].device, u("a\\b"));
        assert_eq!(e[0].point, vec![0x2f, 0x78, 0x01ff, 0x79]);
        // Incomplete / non-octal escapes stay literal.
        let e = parse_text("a\\04 b\\08c ext4 rw 0 0\nd\\ e f g h");
        assert_eq!(e[0].device, u("a\\04"));
        assert_eq!(e[0].point, u("b\\08c"));
        // Double backslash: regex matches the second one + digits.
        let e = parse_text("a\\\\040b /x ext4 rw 0 0");
        assert_eq!(e[0].device, u("a\\ b"));
        // Type and options are NOT unescaped.
        let e = parse_text("dev /x ext\\0404 rw\\040x 0 0");
        assert_eq!(e[0].ty, u("ext\\0404"));
        assert_eq!(e[0].options, vec![u("rw\\040x")]);
    }

    #[test]
    fn parse_java_space_split_and_trim() {
        // Tabs, VT, FF and runs of spaces are Java \s separators.
        let e = parse_text("  dev\t/mnt\u{b}ext4\u{c}rw,ro   0 0  \n");
        assert_eq!(e.len(), 1);
        assert_eq!(e[0].point, u("/mnt"));
        assert_eq!(e[0].options, vec![u("rw"), u("ro")]);
        // NBSP is not Java \s: it stays inside the field (adapter guards
        // the trim ambiguity separately; here it is mid-field).
        let e = parse_text("dev /mnt\u{a0}x ext4 rw 0 0");
        assert_eq!(e[0].point, u("/mnt\u{a0}x"));
        // Kotlin-trim-only whitespace at line edges is trimmed.
        let e = parse_text("\u{3000}dev /x ext4 rw 0 0\u{2003}\n");
        assert_eq!(e.len(), 1);
        assert_eq!(e[0].device, u("dev"));
    }

    #[test]
    fn parse_line_endings_and_short_lines() {
        let e = parse_text("a /x ext4 rw 0 0\r\nb /y ext4 rw 0 0\rc /z ext4 rw\r\nshort line\r\n\r\nd /w ext4 rw 0 0");
        let points: Vec<_> = e.iter().map(|x| x.point.clone()).collect();
        assert_eq!(points, vec![u("/x"), u("/y"), u("/z"), u("/w")]);
        assert!(parse_text("").is_empty());
        assert!(parse_text("\n\n   \n").is_empty());
        assert!(parse_text("only three fields").is_empty());
        // Exactly 4 fields is enough; extra fields ignored.
        let e = parse_text("a /x ext4 rw extra fields here");
        assert_eq!(e.len(), 1);
        assert_eq!(e[0].options, vec![u("rw")]);
    }

    #[test]
    fn parse_options_split_keeps_empties() {
        let e = parse_text("a /x ext4 rw,,ro, 0 0");
        assert_eq!(e[0].options, vec![u("rw"), u(""), u("ro"), u("")]);
        let e = parse_text("a /x ext4 , 0 0");
        assert_eq!(e[0].options, vec![u(""), u("")]);
    }

    #[test]
    fn parse_persian_and_surrogate_points() {
        let e = parse_text(
            "dev /storage/حافظه\u{200c}داخلی fuse rw 0 0\ndev /mnt/\u{1f600} ext4 rw 0 0",
        );
        assert_eq!(e[0].point, u("/storage/حافظه\u{200c}داخلی"));
        assert_eq!(e[1].point, u("/mnt/\u{1f600}"));
    }

    #[test]
    fn mount_of_longest_prefix_and_boundary() {
        let entries: &[(&str, &str, &[&str])] = &[
            ("/", "erofs", &["ro"]),
            ("/system", "erofs", &["ro"]),
            ("/system_ext", "erofs", &["ro"]),
            ("/data", "f2fs", &["rw"]),
        ];
        assert_eq!(mount_index(entries, "/system/lib64"), 1);
        assert_eq!(mount_index(entries, "/system"), 1);
        assert_eq!(mount_index(entries, "/system/"), 1);
        // Prefix must end at a '/' boundary: /systematic is not /system.
        assert_eq!(mount_index(entries, "/systematic"), 0);
        assert_eq!(mount_index(entries, "/system_ext/lib"), 2);
        assert_eq!(mount_index(entries, "/data/user/0"), 3);
        assert_eq!(mount_index(entries, "/"), 0);
        assert_eq!(mount_index(entries, ""), 0);
        assert_eq!(mount_index(entries, "///"), 0);
    }

    #[test]
    fn mount_of_duplicate_points_later_wins() {
        let entries: &[(&str, &str, &[&str])] = &[
            ("/data", "f2fs", &["rw"]),
            ("/", "erofs", &["ro"]),
            ("/data", "ext4", &["ro"]),
        ];
        assert_eq!(mount_index(entries, "/data/x"), 2);
        // Equal-length different points both matching: later wins.
        // "/ab" and "/a/" (length 3 vs 3): p="/ab" matches "/ab" exactly
        // and "/a/" via prefix "/a/"? No: "/ab" does not start with "/a/".
        // Use points "/a/b" and "/a/b/" trimmed-prefix quirks instead:
        let entries: &[(&str, &str, &[&str])] = &[
            ("/a/b", "ext4", &["rw"]),
            ("/a/b", "f2fs", &["rw"]),
            ("/a", "ext4", &["rw"]),
        ];
        assert_eq!(mount_index(entries, "/a/b/c"), 1);
    }

    #[test]
    fn mount_of_point_quirks() {
        // Point with trailing slash: "/a/" never matches p="/a" (p is
        // slash-trimmed) but matches children via prefix "/a/".
        let entries: &[(&str, &str, &[&str])] =
            &[("/", "erofs", &["ro"]), ("/a/", "ext4", &["rw"])];
        assert_eq!(mount_index(entries, "/a"), 0);
        assert_eq!(mount_index(entries, "/a/b"), 1);
        // Empty point matches absolute paths via prefix "/" but loses on
        // length to any real point; alone it still matches.
        let entries: &[(&str, &str, &[&str])] = &[("", "ext4", &["rw"])];
        assert_eq!(mount_index(entries, "/anything"), 0);
        assert_eq!(mount_index(entries, "relative"), -1);
        // "//" point: trimEnd('/') is "" so prefix is "/".
        let entries: &[(&str, &str, &[&str])] = &[("//", "ext4", &["rw"])];
        assert_eq!(mount_index(entries, "/x"), 0);
        // No entries / no match.
        assert_eq!(mount_index(&[], "/x"), -1);
        let entries: &[(&str, &str, &[&str])] = &[("/data", "f2fs", &["rw"])];
        assert_eq!(mount_index(entries, "/system"), -1);
        // Relative path under a relative point.
        let entries: &[(&str, &str, &[&str])] = &[("mnt", "ext4", &["rw"])];
        assert_eq!(mount_index(entries, "mnt/sub"), 0);
        assert_eq!(mount_index(entries, "mntx"), -1);
    }

    #[test]
    fn mount_of_length_is_utf16_units() {
        // Persian point (5 units incl. slashes) vs ASCII point of 4 units:
        // both match their own subtrees; longest unit length wins.
        let entries: &[(&str, &str, &[&str])] =
            &[("/mnt", "ext4", &["rw"]), ("/mnt/داده", "f2fs", &["rw"])];
        assert_eq!(mount_index(entries, "/mnt/داده/فایل"), 1);
        assert_eq!(mount_index(entries, "/mnt/other"), 0);
    }

    #[test]
    fn read_only_matrix() {
        let ro_system: &[(&str, &str, &[&str])] = &[("/system", "erofs", &["ro"])];
        // b: bit0 viaRoot, bit1 canWrite.
        let check = |entries: &[(&str, &str, &[&str])], path: &str, b: i32| -> (u32, i32) {
            let out = process(&entries_packet(entries, path), 2, b).unwrap();
            (
                u32::from_le_bytes(out[..4].try_into().unwrap()),
                i32::from_le_bytes(out[4..8].try_into().unwrap()),
            )
        };
        // ro filesystem: read-only even if canWrite / viaRoot.
        assert_eq!(check(ro_system, "/system/x", 0b10), (1, 0));
        assert_eq!(check(ro_system, "/system/x", 0b11), (1, 0));
        // Storage views are exempt from the ro-filesystem rule.
        for ty in ["fuse", "fuseblk", "sdcardfs", "esdfs"] {
            let e: &[(&str, &str, &[&str])] = &[("/storage", ty, &["ro"])];
            assert_eq!(check(e, "/storage/x", 0b10), (0, 0), "{ty}");
            // ...but canWrite=false without root still means read-only.
            assert_eq!(check(e, "/storage/x", 0b00), (1, 0), "{ty}");
            assert_eq!(check(e, "/storage/x", 0b01), (0, 0), "{ty}");
        }
        // rw mount + canWrite -> writable; no mount at all -> canWrite decides.
        let rw: &[(&str, &str, &[&str])] = &[("/data", "f2fs", &["rw"])];
        assert_eq!(check(rw, "/data/x", 0b10), (0, 0));
        assert_eq!(check(rw, "/elsewhere", 0b10), (0, -1));
        assert_eq!(check(rw, "/elsewhere", 0b00), (1, -1));
        assert_eq!(check(rw, "/elsewhere", 0b01), (0, -1));
        // "ro" must be a whole option, not a substring.
        let e: &[(&str, &str, &[&str])] = &[("/x", "ext4", &["root", "errors=ro"])];
        assert_eq!(check(e, "/x/y", 0b10), (0, 0));
    }

    #[test]
    fn malformed_inputs_return_none() {
        assert!(process(&[], 0, 0).is_none());
        assert!(process(&[0, 0, 0], 1, 0).is_none());
        assert!(process(&entries_packet(&[], "/x"), 99, 0).is_none());
        let mut p = entries_packet(&[], "/x");
        p.push(0);
        assert!(process(&p, 1, 0).is_none());
        // Entry count over bound.
        let mut p = Vec::new();
        p.extend_from_slice(&((MAX_ENTRIES as u32 + 1).to_le_bytes()));
        assert!(process(&p, 1, 0).is_none());
        // Option count over bound.
        let mut p = Vec::new();
        p.extend_from_slice(&1u32.to_le_bytes());
        put_str(&mut p, &u("/x"));
        put_str(&mut p, &u("ext4"));
        p.extend_from_slice(&((MAX_OPTIONS as u32 + 1).to_le_bytes()));
        assert!(process(&p, 1, 0).is_none());
        // Truncated text.
        let mut p = Vec::new();
        p.extend_from_slice(&100u32.to_le_bytes());
        p.extend_from_slice(&[0x61, 0x00]);
        assert!(process(&p, 0, 0).is_none());
    }
}
