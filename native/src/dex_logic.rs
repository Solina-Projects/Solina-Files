//! Bounded Rust engine (toolBytes op 106) for the remaining pure DEX
//! decisions that were still computed in Kotlin, one batch per call:
//!
//! * mode 0 descriptors: `DexClass` name derivations (`fqcn`, `simpleName`,
//!   `packageName`, `smaliFileName` in `DexTools.kt`) for a batch of types.
//! * mode 1 scope: `DexSearch.inScope` package filtering of class types.
//! * mode 2 snippets: `DexSearch.hit` trim/coerce/240-unit window formatting
//!   (source_search returns full lines; this was the Kotlin formatter).
//! * mode 3 dangling: `DexBatch.scanDangling` filtering against the deleted
//!   set, `fqcn` conversion and first-occurrence `distinct()`.
//! * mode 4 groups: `DexConvert.smaliGroups` split decision, `classes\d*`
//!   directory recognition, numeric directory order and path sorting.
//! * mode 5 partition: `DexBatch.deleteClasses` per-entry hit/kept split,
//!   deleted-class ordering and rewritten-entry selection.
//! * mode 6 labels: the members-sheet label filter in `DexScreen.kt`
//!   (trimmed term, case-insensitive `contains`).
//!
//! Already-native areas are deliberately not duplicated: descriptor/string
//! pool scanning (dex_index), package trie (dex_tree), display order
//! (dex_order), A64 decoding (arm64), Smali flow/members/patch and literal
//! line/class search (source_search). dexlib traversal, file walking, regex
//! matching and all UI stay in Kotlin; only the decisions above cross here.
//!
//! Packet format: little-endian records; a string is `u32 unitLen` followed
//! by UTF-16LE code units, so lone surrogates survive exactly. `a` is the
//! mode, `b` must be 0. `None` always means "use the Kotlin fallback".
//! Modes 0/1/3/5/6 output starts with a `u32` count; mode 2 likewise;
//! mode 4 outputs `u32 groupCount` then per group a name string, a `u32`
//! file count and that many `u32` input-file indices. Mode 5 outputs
//! `u32 entryCount`, per entry `u32 hitCount` + indices then
//! `u32 keptCount` + indices, then `u32 deletedCount` + deleted type
//! strings, then `u32 rewrittenCount` + entry indices.

use std::collections::HashSet;

const MAX_INPUT: usize = 32 * 1024 * 1024;
const MAX_OUTPUT: usize = 32 * 1024 * 1024;
const MAX_RECORDS: usize = 250_000;
const MAX_REFS: usize = 500_000;
const MAX_STRING: usize = 1_048_576;
const MAX_TOTAL_UNITS: usize = 8_000_000;
const SNIPPET: i64 = 240;

type Units = Vec<u16>;

struct Reader<'a> {
    data: &'a [u8],
    at: usize,
    units: usize,
}

impl<'a> Reader<'a> {
    fn new(data: &'a [u8]) -> Self {
        Reader { data, at: 0, units: 0 }
    }
    fn u8(&mut self) -> Option<u8> {
        let v = *self.data.get(self.at)?;
        self.at += 1;
        Some(v)
    }
    fn flag(&mut self) -> Option<bool> {
        match self.u8()? {
            0 => Some(false),
            1 => Some(true),
            _ => None,
        }
    }
    fn u32(&mut self) -> Option<u32> {
        let b = self.data.get(self.at..self.at.checked_add(4)?)?;
        self.at += 4;
        Some(u32::from_le_bytes(b.try_into().ok()?))
    }
    fn i32(&mut self) -> Option<i32> {
        Some(self.u32()? as i32)
    }
    fn count(&mut self, cap: usize) -> Option<usize> {
        let n = self.u32()? as usize;
        if n > cap {
            return None;
        }
        Some(n)
    }
    fn string(&mut self) -> Option<Units> {
        let n = self.u32()? as usize;
        if n > MAX_STRING {
            return None;
        }
        self.units = self.units.checked_add(n)?;
        if self.units > MAX_TOTAL_UNITS {
            return None;
        }
        let bytes = self.data.get(self.at..self.at.checked_add(2 * n)?)?;
        self.at += 2 * n;
        Some(
            bytes
                .chunks_exact(2)
                .map(|c| u16::from_le_bytes([c[0], c[1]]))
                .collect(),
        )
    }
    fn strings(&mut self, cap: usize) -> Option<Vec<Units>> {
        let n = self.count(cap)?;
        // Every string costs at least its 4-byte length in the packet.
        if n > (self.data.len() - self.at) / 4 {
            return None;
        }
        let mut out = Vec::with_capacity(n);
        for _ in 0..n {
            out.push(self.string()?);
        }
        Some(out)
    }
    fn done(&self) -> Option<()> {
        if self.at == self.data.len() {
            Some(())
        } else {
            None
        }
    }
}

struct Writer {
    out: Vec<u8>,
}

impl Writer {
    fn new() -> Self {
        Writer { out: Vec::new() }
    }
    fn raw(&mut self, bytes: &[u8]) -> Option<()> {
        if self.out.len().checked_add(bytes.len())? > MAX_OUTPUT {
            return None;
        }
        self.out.extend_from_slice(bytes);
        Some(())
    }
    fn u32(&mut self, v: u32) -> Option<()> {
        self.raw(&v.to_le_bytes())
    }
    fn i32(&mut self, v: i32) -> Option<()> {
        self.raw(&v.to_le_bytes())
    }
    fn count(&mut self, n: usize) -> Option<()> {
        self.u32(u32::try_from(n).ok()?)
    }
    fn string(&mut self, units: &[u16]) -> Option<()> {
        self.count(units.len())?;
        if self.out.len().checked_add(2 * units.len())? > MAX_OUTPUT {
            return None;
        }
        for u in units {
            self.out.extend_from_slice(&u.to_le_bytes());
        }
        Some(())
    }
    fn indices(&mut self, idx: &[usize]) -> Option<()> {
        self.count(idx.len())?;
        for i in idx {
            self.count(*i)?;
        }
        Some(())
    }
}

/// Kotlin `Char.isWhitespace`: `Character.isWhitespace || isSpaceChar`.
fn whitespace(u: u16) -> bool {
    matches!(u,
        0x09..=0x0d | 0x1c..=0x1f | 0x20 | 0xa0 | 0x1680
        | 0x2000..=0x200a | 0x2028 | 0x2029 | 0x202f | 0x205f | 0x3000)
}

fn trimmed(s: &[u16]) -> &[u16] {
    let start = s.iter().position(|u| !whitespace(*u)).unwrap_or(s.len());
    let end = s
        .iter()
        .rposition(|u| !whitespace(*u))
        .map_or(start, |i| i + 1);
    &s[start..end]
}

/// `DexClass.fqcn`: removePrefix("L").removeSuffix(";").replace('/', '.').
fn fqcn(type_: &[u16]) -> Units {
    let body = if type_.first() == Some(&('L' as u16)) {
        &type_[1..]
    } else {
        type_
    };
    let body = if body.last() == Some(&(';' as u16)) {
        &body[..body.len() - 1]
    } else {
        body
    };
    body.iter()
        .map(|u| if *u == '/' as u16 { '.' as u16 } else { *u })
        .collect()
}

fn simple_name(fqcn: &[u16]) -> &[u16] {
    match fqcn.iter().rposition(|u| *u == '.' as u16) {
        Some(i) => &fqcn[i + 1..],
        None => fqcn,
    }
}

fn package_name(fqcn: &[u16]) -> &[u16] {
    match fqcn.iter().rposition(|u| *u == '.' as u16) {
        Some(i) => &fqcn[..i],
        None => &[],
    }
}

fn smali_file_name(fqcn: &[u16]) -> Units {
    let mut out: Units = fqcn
        .iter()
        .map(|u| if *u == '.' as u16 { '/' as u16 } else { *u })
        .collect();
    out.extend(".smali".encode_utf16());
    out
}

fn descriptors(r: &mut Reader) -> Option<Vec<u8>> {
    let types = r.strings(MAX_RECORDS)?;
    r.done()?;
    let mut w = Writer::new();
    w.count(types.len())?;
    for t in &types {
        let f = fqcn(t);
        w.string(&f)?;
        w.string(simple_name(&f))?;
        w.string(package_name(&f))?;
        w.string(&smali_file_name(&f))?;
    }
    Some(w.out)
}

fn scope(r: &mut Reader) -> Option<Vec<u8>> {
    let pkg = if r.flag()? { Some(r.string()?) } else { None };
    let types = r.strings(MAX_RECORDS)?;
    r.done()?;
    let mut kept = Vec::new();
    for (i, t) in types.iter().enumerate() {
        let inside = match &pkg {
            None => true,
            Some(p) if p.is_empty() => true,
            Some(p) => {
                let f = fqcn(t);
                let name = package_name(&f);
                name == p.as_slice()
                    || (name.len() > p.len()
                        && &name[..p.len()] == p.as_slice()
                        && name[p.len()] == '.' as u16)
            }
        };
        if inside {
            kept.push(i);
        }
    }
    let mut w = Writer::new();
    w.indices(&kept)?;
    Some(w.out)
}

/// Exact `DexSearch.hit` arithmetic, in i64 so hostile start/end values
/// coerce the same way Kotlin's Int coercions do on in-range inputs.
fn snippet(text: &[u16], start: i32, end: i32) -> (Units, i32, i32) {
    let lead = text.iter().take_while(|u| whitespace(**u)).count();
    let shown = trimmed(text);
    let len = shown.len() as i64;
    let mut s = (i64::from(start) - lead as i64).clamp(0, len);
    let mut e = (i64::from(end) - lead as i64).clamp(s, len);
    if len <= SNIPPET {
        return (shown.to_vec(), s as i32, e as i32);
    }
    let from = (s - 60).max(0);
    let to = (e.max(from) + SNIPPET - 60).min(len);
    let prefix = from > 0;
    let suffix = to < len;
    let mut cut = Vec::with_capacity((to - from) as usize + 2);
    if prefix {
        cut.push(0x2026);
    }
    cut.extend_from_slice(&shown[from as usize..to as usize]);
    if suffix {
        cut.push(0x2026);
    }
    let cut_len = cut.len() as i64;
    s = (s - from + i64::from(prefix)).clamp(0, cut_len);
    e = (e - from + i64::from(prefix)).clamp(s, cut_len);
    (cut, s as i32, e as i32)
}

fn snippets(r: &mut Reader) -> Option<Vec<u8>> {
    let n = r.count(MAX_RECORDS)?;
    if n > (r.data.len() - r.at) / 12 {
        return None;
    }
    let mut rows = Vec::with_capacity(n);
    for _ in 0..n {
        let text = r.string()?;
        let start = r.i32()?;
        let end = r.i32()?;
        rows.push(snippet(&text, start, end));
    }
    r.done()?;
    let mut w = Writer::new();
    w.count(rows.len())?;
    for (text, s, e) in &rows {
        w.i32(*s)?;
        w.i32(*e)?;
        w.string(text)?;
    }
    Some(w.out)
}

fn dangling(r: &mut Reader) -> Option<Vec<u8>> {
    let deleted: HashSet<Units> = r.strings(MAX_RECORDS)?.into_iter().collect();
    let n = r.count(MAX_REFS)?;
    if n > (r.data.len() - r.at) / 12 {
        return None;
    }
    let mut seen: HashSet<(Units, Units, Units)> = HashSet::new();
    let mut rows: Vec<(Units, Units, Units)> = Vec::new();
    for _ in 0..n {
        let candidate = r.string()?;
        let by = r.string()?;
        let kind = r.string()?;
        if !deleted.contains(&candidate) {
            continue;
        }
        let row = (fqcn(&candidate), fqcn(&by), kind);
        if seen.insert(row.clone()) {
            rows.push(row);
        }
    }
    r.done()?;
    let mut w = Writer::new();
    w.count(rows.len())?;
    for (a, b, kind) in &rows {
        w.string(a)?;
        w.string(b)?;
        w.string(kind)?;
    }
    Some(w.out)
}

/// `classes\d*` full match; Java `\d` is ASCII-only by default.
fn dex_dir_name(name: &[u16]) -> bool {
    let head: Units = "classes".encode_utf16().collect();
    name.len() >= head.len()
        && name[..head.len()] == head[..]
        && name[head.len()..]
            .iter()
            .all(|u| (b'0' as u16..=b'9' as u16).contains(u))
}

/// `name.removePrefix("classes").toIntOrNull() ?: 1`; overflow is null.
fn dex_dir_key(name: &[u16]) -> i32 {
    let digits = &name["classes".len()..];
    if digits.is_empty() {
        return 1;
    }
    let mut value: i64 = 0;
    for u in digits {
        value = value * 10 + i64::from(u - b'0' as u16);
        if value > i64::from(i32::MAX) {
            return 1;
        }
    }
    value as i32
}

/// Kotlin `name.endsWith(".smali", ignoreCase = true)`. A non-ASCII unit in
/// the suffix window could case-fold onto an ASCII letter (e.g. U+017F onto
/// 's'), so that case returns None and the Kotlin path decides.
fn is_smali_path(path: &[u16]) -> Option<bool> {
    let name = match path.iter().rposition(|u| *u == '/' as u16) {
        Some(i) => &path[i + 1..],
        None => path,
    };
    if name.len() < 6 {
        return Some(false);
    }
    let tail = &name[name.len() - 6..];
    if tail.iter().any(|u| *u >= 128) {
        return None;
    }
    let want: Units = ".smali".encode_utf16().collect();
    Some(
        tail.iter()
            .zip(&want)
            .all(|(a, b)| (*a as u8).eq_ignore_ascii_case(&(*b as u8))),
    )
}

fn groups(r: &mut Reader) -> Option<Vec<u8>> {
    let child_count = r.count(MAX_RECORDS)?;
    if child_count > (r.data.len() - r.at) / 9 {
        return None;
    }
    let mut dirs: Vec<(Units, Units)> = Vec::new();
    for _ in 0..child_count {
        let name = r.string()?;
        let path = r.string()?;
        let is_dir = r.flag()?;
        if is_dir && dex_dir_name(&name) {
            dirs.push((name, path));
        }
    }
    let files = r.strings(MAX_RECORDS)?;
    r.done()?;
    let mut smali: Vec<usize> = Vec::new();
    for (i, f) in files.iter().enumerate() {
        if is_smali_path(f)? {
            smali.push(i);
        }
    }
    let mut w = Writer::new();
    if smali.is_empty() {
        w.count(0)?;
        return Some(w.out);
    }
    // Kotlin `under(f, d) = f.path.startsWith(d.path + File.separator)`;
    // Android's separator is '/', replicated literally.
    let under = |file: usize, dir: &(Units, Units)| {
        let path = &files[file];
        path.len() > dir.1.len()
            && path[..dir.1.len()] == dir.1[..]
            && path[dir.1.len()] == '/' as u16
    };
    let split = dirs.len() >= 2 && smali.iter().all(|f| dirs.iter().any(|d| under(*f, d)));
    let sorted = |mut idx: Vec<usize>| {
        // Kotlin sortedBy { it.path }: UTF-16 lexicographic, stable.
        idx.sort_by(|a, b| files[*a].cmp(&files[*b]));
        idx
    };
    if !split {
        w.count(1)?;
        w.string(&"classes".encode_utf16().collect::<Units>())?;
        w.indices(&sorted(smali))?;
        return Some(w.out);
    }
    let mut ordered: Vec<usize> = (0..dirs.len()).collect();
    ordered.sort_by_key(|i| dex_dir_key(&dirs[*i].0));
    let mut out: Vec<(&Units, Vec<usize>)> = Vec::new();
    for d in ordered {
        let mine: Vec<usize> = smali
            .iter()
            .copied()
            .filter(|f| under(*f, &dirs[d]))
            .collect();
        if !mine.is_empty() {
            out.push((&dirs[d].0, sorted(mine)));
        }
    }
    w.count(out.len())?;
    for (name, idx) in &out {
        w.string(name)?;
        w.indices(idx)?;
    }
    Some(w.out)
}

fn partition(r: &mut Reader) -> Option<Vec<u8>> {
    let wanted: HashSet<Units> = r.strings(MAX_RECORDS)?.into_iter().collect();
    let entry_count = r.count(4096)?;
    let mut entries: Vec<Vec<Units>> = Vec::with_capacity(entry_count);
    let mut total = 0usize;
    for _ in 0..entry_count {
        let types = r.strings(MAX_RECORDS)?;
        total = total.checked_add(types.len())?;
        if total > MAX_REFS {
            return None;
        }
        entries.push(types);
    }
    r.done()?;
    let mut w = Writer::new();
    w.count(entries.len())?;
    // Kotlin appends each entry's hits sorted by fqcn, then stable-sorts the
    // whole deleted list by fqcn again; duplicates across entries remain.
    let mut deleted: Vec<(Units, Units)> = Vec::new();
    let mut rewritten: Vec<usize> = Vec::new();
    for (e, types) in entries.iter().enumerate() {
        let present: HashSet<&Units> = types.iter().collect();
        let mut hit: Vec<usize> = Vec::new();
        let mut kept: Vec<usize> = Vec::new();
        for (i, t) in types.iter().enumerate() {
            if wanted.contains(t) {
                hit.push(i);
            } else {
                kept.push(i);
            }
        }
        w.indices(&hit)?;
        w.indices(&kept)?;
        if !hit.is_empty() {
            rewritten.push(e);
            // `hit` as a set: a duplicated type in one entry is deleted once
            // per entry, matching `types.intersect(present)`.
            let mut seen: HashSet<&Units> = HashSet::new();
            let mut mine: Vec<(Units, Units)> = Vec::new();
            for t in types {
                if wanted.contains(t) && present.contains(t) && seen.insert(t) {
                    mine.push((fqcn(t), t.clone()));
                }
            }
            mine.sort_by(|a, b| a.0.cmp(&b.0));
            deleted.extend(mine);
        }
    }
    deleted.sort_by(|a, b| a.0.cmp(&b.0));
    w.count(deleted.len())?;
    for (_, t) in &deleted {
        w.string(t)?;
    }
    w.indices(&rewritten)?;
    Some(w.out)
}

/// Members-sheet filter. Kotlin `contains(ignoreCase = true)` folds Unicode;
/// only the ASCII case is replicated here, anything else falls back.
fn labels(r: &mut Reader) -> Option<Vec<u8>> {
    let raw_term = r.string()?;
    let labels = r.strings(MAX_RECORDS)?;
    r.done()?;
    let term = trimmed(&raw_term);
    if term.is_empty()
        || term.iter().any(|u| *u >= 128)
        || labels.iter().flatten().any(|u| *u >= 128)
    {
        return None;
    }
    let fold = |u: u16| (u as u8).to_ascii_lowercase();
    let needle: Vec<u8> = term.iter().map(|u| fold(*u)).collect();
    let mut kept = Vec::new();
    for (i, label) in labels.iter().enumerate() {
        let hay: Vec<u8> = label.iter().map(|u| fold(*u)).collect();
        if hay.windows(needle.len()).any(|win| win == needle.as_slice()) {
            kept.push(i);
        }
    }
    let mut w = Writer::new();
    w.indices(&kept)?;
    Some(w.out)
}

pub fn process(data: &[u8], a: i32, b: i32) -> Option<Vec<u8>> {
    if data.len() > MAX_INPUT || b != 0 {
        return None;
    }
    let mut r = Reader::new(data);
    match a {
        0 => descriptors(&mut r),
        1 => scope(&mut r),
        2 => snippets(&mut r),
        3 => dangling(&mut r),
        4 => groups(&mut r),
        5 => partition(&mut r),
        6 => labels(&mut r),
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn u(s: &str) -> Units {
        s.encode_utf16().collect()
    }
    fn pack_string(out: &mut Vec<u8>, s: &[u16]) {
        out.extend_from_slice(&(s.len() as u32).to_le_bytes());
        for c in s {
            out.extend_from_slice(&c.to_le_bytes());
        }
    }
    fn packet(strings: &[&str]) -> Vec<u8> {
        let mut out = (strings.len() as u32).to_le_bytes().to_vec();
        for s in strings {
            pack_string(&mut out, &u(s));
        }
        out
    }
    struct Out {
        data: Vec<u8>,
        at: usize,
    }
    impl Out {
        fn new(data: Vec<u8>) -> Self {
            Out { data, at: 0 }
        }
        fn u32(&mut self) -> u32 {
            let v = u32::from_le_bytes(self.data[self.at..self.at + 4].try_into().unwrap());
            self.at += 4;
            v
        }
        fn i32(&mut self) -> i32 {
            self.u32() as i32
        }
        fn string(&mut self) -> Units {
            let n = self.u32() as usize;
            let mut s = Vec::new();
            for _ in 0..n {
                s.push(u16::from_le_bytes(
                    self.data[self.at..self.at + 2].try_into().unwrap(),
                ));
                self.at += 2;
            }
            s
        }
        fn text(&mut self) -> String {
            String::from_utf16(&self.string()).unwrap()
        }
        fn indices(&mut self) -> Vec<u32> {
            let n = self.u32();
            (0..n).map(|_| self.u32()).collect()
        }
        fn done(&self) {
            assert_eq!(self.at, self.data.len());
        }
    }

    #[test]
    fn descriptors_exact() {
        let input = packet(&[
            "Lcom/example/Foo$Bar;",
            "LFoo;",
            "Lcom/Foo",
            "I",
            "L;",
            ";",
            "L",
            "",
            "La/b/c;",
            "LLx;;",
        ]);
        let mut out = Out::new(process(&input, 0, 0).unwrap());
        assert_eq!(out.u32(), 10);
        let want = [
            ("com.example.Foo$Bar", "Foo$Bar", "com.example", "com/example/Foo$Bar.smali"),
            ("Foo", "Foo", "", "Foo.smali"),
            ("com.Foo", "Foo", "com", "com/Foo.smali"),
            ("I", "I", "", "I.smali"),
            ("", "", "", ".smali"),
            ("", "", "", ".smali"),
            ("", "", "", ".smali"),
            ("", "", "", ".smali"),
            ("a.b.c", "c", "a.b", "a/b/c.smali"),
            ("Lx;", "Lx;", "", "Lx;.smali"),
        ];
        for (f, s, p, file) in want {
            assert_eq!(out.text(), f);
            assert_eq!(out.text(), s);
            assert_eq!(out.text(), p);
            assert_eq!(out.text(), file);
        }
        out.done();
    }

    #[test]
    fn descriptors_keep_lone_surrogates() {
        let mut input = 1u32.to_le_bytes().to_vec();
        pack_string(&mut input, &[b'L' as u16, b'a' as u16, b'/' as u16, 0xd800, b';' as u16]);
        let mut out = Out::new(process(&input, 0, 0).unwrap());
        assert_eq!(out.u32(), 1);
        assert_eq!(out.string(), vec![b'a' as u16, b'.' as u16, 0xd800]);
        assert_eq!(out.string(), vec![0xd800]);
        assert_eq!(out.string(), vec![b'a' as u16]);
        assert_eq!(
            out.string(),
            [vec![b'a' as u16, b'/' as u16, 0xd800], u(".smali")].concat()
        );
        out.done();
    }

    fn scope_packet(pkg: Option<&str>, types: &[&str]) -> Vec<u8> {
        let mut input = vec![u8::from(pkg.is_some())];
        if let Some(p) = pkg {
            pack_string(&mut input, &u(p));
        }
        input.extend(packet(types));
        input
    }

    #[test]
    fn scope_exact() {
        let types = [
            "Lcom/example/Foo;",
            "Lcom/example/sub/Bar;",
            "Lcom/examplex/Baz;",
            "Lcom/Other;",
            "LTop;",
            "Lcom/example;",
        ];
        let mut out = Out::new(process(&scope_packet(Some("com.example"), &types), 1, 0).unwrap());
        assert_eq!(out.indices(), vec![0, 1]);
        out.done();
        // Null and empty package keep everything.
        for pkg in [None, Some("")] {
            let mut out = Out::new(process(&scope_packet(pkg, &types), 1, 0).unwrap());
            assert_eq!(out.indices(), vec![0, 1, 2, 3, 4, 5]);
            out.done();
        }
        // A package that is itself a class name does not match that class:
        // packageName("com.example") is "com".
        let mut out = Out::new(process(&scope_packet(Some("com"), &types), 1, 0).unwrap());
        assert_eq!(out.indices(), vec![0, 1, 2, 3, 5]);
        out.done();
    }

    fn snippet_packet(rows: &[(&str, i32, i32)]) -> Vec<u8> {
        let mut input = (rows.len() as u32).to_le_bytes().to_vec();
        for (text, s, e) in rows {
            pack_string(&mut input, &u(text));
            input.extend(s.to_le_bytes());
            input.extend(e.to_le_bytes());
        }
        input
    }

    #[test]
    fn snippets_short_and_trimmed() {
        let input = snippet_packet(&[
            ("  hello world  ", 2, 7),
            ("\tfoo", 0, 4),
            ("bar", -5, 99),
            ("bar", 2, 1),
            ("   ", 1, 2),
            ("", 0, 0),
            ("\u{a0}x\u{3000}", 1, 2),
        ]);
        let mut out = Out::new(process(&input, 2, 0).unwrap());
        assert_eq!(out.u32(), 7);
        let want = [
            (0, 5, "hello world"),
            (0, 3, "foo"),
            (0, 3, "bar"),
            (2, 2, "bar"),
            (0, 0, ""),
            (0, 0, ""),
            (0, 1, "x"),
        ];
        for (s, e, text) in want {
            assert_eq!(out.i32(), s);
            assert_eq!(out.i32(), e);
            assert_eq!(out.text(), text);
        }
        out.done();
    }

    #[test]
    fn snippets_long_window() {
        let line = "x".repeat(500);
        // Match at 300..305: from=240, to=305+180=485, both ellipses.
        let input = snippet_packet(&[(&line, 300, 305), (&line, 0, 5), (&line, 495, 500)]);
        let mut out = Out::new(process(&input, 2, 0).unwrap());
        assert_eq!(out.u32(), 3);
        assert_eq!((out.i32(), out.i32()), (61, 66));
        let cut = out.text();
        assert_eq!(cut.chars().count(), 1 + 245 + 1);
        assert!(cut.starts_with('…') && cut.ends_with('…'));
        assert_eq!((out.i32(), out.i32()), (0, 5));
        let cut = out.text();
        assert_eq!(cut.chars().count(), 185 + 1);
        assert!(!cut.starts_with('…') && cut.ends_with('…'));
        // from=435, to=min(500+180,500)=500: no suffix, s=495-435+1.
        assert_eq!((out.i32(), out.i32()), (61, 66));
        let cut = out.text();
        assert_eq!(cut.chars().count(), 1 + 65);
        assert!(cut.starts_with('…') && !cut.ends_with('…'));
        out.done();
    }

    #[test]
    fn snippet_exactly_240_not_cut() {
        let line = "y".repeat(240);
        let input = snippet_packet(&[(&line, 10, 20)]);
        let mut out = Out::new(process(&input, 2, 0).unwrap());
        assert_eq!(out.u32(), 1);
        assert_eq!((out.i32(), out.i32()), (10, 20));
        assert_eq!(out.text().len(), 240);
        let line = "y".repeat(241);
        let input = snippet_packet(&[(&line, 10, 20)]);
        let mut out = Out::new(process(&input, 2, 0).unwrap());
        assert_eq!(out.u32(), 1);
        assert_eq!((out.i32(), out.i32()), (10, 20));
        assert_eq!(out.text().chars().count(), 200 + 1);
    }

    #[test]
    fn dangling_exact() {
        let mut input = packet(&["Lcom/Gone;", "Lcom/Also;"]);
        let refs = [
            ("Lcom/Gone;", "Lcom/User;", "method"),
            ("Lcom/Kept;", "Lcom/User;", "field"),
            ("Lcom/Gone;", "Lcom/User;", "method"), // duplicate
            ("Lcom/Gone;", "Lcom/User;", "field"),
            ("Lcom/Also;", "LTop;", "superclass"),
            ("Lcom/Gone;", "Lcom/Gone;", "type"),
        ];
        input.extend((refs.len() as u32).to_le_bytes());
        for (a, b, k) in refs {
            pack_string(&mut input, &u(a));
            pack_string(&mut input, &u(b));
            pack_string(&mut input, &u(k));
        }
        let mut out = Out::new(process(&input, 3, 0).unwrap());
        assert_eq!(out.u32(), 4);
        for want in [
            ("com.Gone", "com.User", "method"),
            ("com.Gone", "com.User", "field"),
            ("com.Also", "Top", "superclass"),
            ("com.Gone", "com.Gone", "type"),
        ] {
            assert_eq!((out.text(), out.text(), out.text()),
                       (want.0.into(), want.1.into(), want.2.into()));
        }
        out.done();
    }

    fn groups_packet(children: &[(&str, &str, bool)], files: &[&str]) -> Vec<u8> {
        let mut input = (children.len() as u32).to_le_bytes().to_vec();
        for (name, path, is_dir) in children {
            pack_string(&mut input, &u(name));
            pack_string(&mut input, &u(path));
            input.push(u8::from(*is_dir));
        }
        input.extend(packet(files));
        input
    }

    #[test]
    fn groups_single_sorted() {
        let input = groups_packet(
            &[("classes2", "/r/classes2", true), ("notes.txt", "/r/notes.txt", false)],
            &["/r/b/B.smali", "/r/a/A.SMALI", "/r/readme.txt", "/r/c/C.smali.bak", "/r/d/D.smali"],
        );
        let mut out = Out::new(process(&input, 4, 0).unwrap());
        assert_eq!(out.u32(), 1);
        assert_eq!(out.text(), "classes");
        assert_eq!(out.indices(), vec![1, 0, 4]);
        out.done();
    }

    #[test]
    fn groups_split_numeric_order() {
        let input = groups_packet(
            &[
                ("classes10", "/r/classes10", true),
                ("classes", "/r/classes", true),
                ("classes2", "/r/classes2", true),
                ("classes3", "/r/classes3", true), // empty: dropped
                ("classesX", "/r/classesX", true), // not a dex dir
                ("classes4", "/r/classes4", false), // not a directory
            ],
            &[
                "/r/classes2/b/B.smali",
                "/r/classes/a/A.smali",
                "/r/classes10/c/C.smali",
                "/r/classes2/a/A.smali",
                "/r/classesX/d/D.smali",
            ],
        );
        // One file is outside every dex dir, so no split happens.
        let mut out = Out::new(process(&input, 4, 0).unwrap());
        assert_eq!(out.u32(), 1);
        assert_eq!(out.text(), "classes");
        assert_eq!(out.indices(), vec![1, 2, 3, 0, 4]);
        out.done();

        let input = groups_packet(
            &[
                ("classes10", "/r/classes10", true),
                ("classes", "/r/classes", true),
                ("classes2", "/r/classes2", true),
                ("classes3", "/r/classes3", true),
            ],
            &[
                "/r/classes2/b/B.smali",
                "/r/classes/a/A.smali",
                "/r/classes10/c/C.smali",
                "/r/classes2/a/A.smali",
            ],
        );
        let mut out = Out::new(process(&input, 4, 0).unwrap());
        assert_eq!(out.u32(), 3);
        assert_eq!(out.text(), "classes");
        assert_eq!(out.indices(), vec![1]);
        assert_eq!(out.text(), "classes2");
        assert_eq!(out.indices(), vec![3, 0]);
        assert_eq!(out.text(), "classes10");
        assert_eq!(out.indices(), vec![2]);
        out.done();
    }

    #[test]
    fn groups_empty_and_overflow_key() {
        let input = groups_packet(&[("classes", "/r/classes", true)], &["/r/a.txt"]);
        let mut out = Out::new(process(&input, 4, 0).unwrap());
        assert_eq!(out.u32(), 0);
        out.done();
        // classes9999999999 overflows Int -> key 1, ties with "classes"
        // (stable order keeps input order).
        let input = groups_packet(
            &[
                ("classes9999999999", "/r/classes9999999999", true),
                ("classes", "/r/classes", true),
                ("classes2", "/r/classes2", true),
            ],
            &[
                "/r/classes/a.smali",
                "/r/classes9999999999/b.smali",
                "/r/classes2/c.smali",
            ],
        );
        let mut out = Out::new(process(&input, 4, 0).unwrap());
        assert_eq!(out.u32(), 3);
        assert_eq!(out.text(), "classes9999999999");
        assert_eq!(out.indices(), vec![1]);
        assert_eq!(out.text(), "classes");
        assert_eq!(out.indices(), vec![0]);
        assert_eq!(out.text(), "classes2");
        assert_eq!(out.indices(), vec![2]);
        out.done();
    }

    #[test]
    fn partition_exact() {
        let mut input = packet(&["Lcom/B;", "Lcom/A;", "Lcom/Z;"]);
        input.extend(3u32.to_le_bytes());
        input.extend(packet(&["Lcom/B;", "Lcom/Keep;", "Lcom/A;", "Lcom/B;"]));
        input.extend(packet(&["Lcom/Keep2;"]));
        input.extend(packet(&["Lcom/Z;", "Lcom/A;"]));
        let mut out = Out::new(process(&input, 5, 0).unwrap());
        assert_eq!(out.u32(), 3);
        assert_eq!(out.indices(), vec![0, 2, 3]); // hits, duplicates kept
        assert_eq!(out.indices(), vec![1]); // kept
        assert_eq!(out.indices(), Vec::<u32>::new());
        assert_eq!(out.indices(), vec![0]);
        assert_eq!(out.indices(), vec![0, 1]);
        assert_eq!(out.indices(), Vec::<u32>::new());
        // Deleted: per entry sorted by fqcn, then globally stable-sorted;
        // com.A appears in two entries and stays twice.
        assert_eq!(out.u32(), 4);
        assert_eq!(out.text(), "Lcom/A;");
        assert_eq!(out.text(), "Lcom/A;");
        assert_eq!(out.text(), "Lcom/B;");
        assert_eq!(out.text(), "Lcom/Z;");
        assert_eq!(out.indices(), vec![0, 2]);
        out.done();
    }

    #[test]
    fn labels_exact() {
        let mut input = Vec::new();
        pack_string(&mut input, &u("  OnCreate "));
        input.extend(packet(&[
            "onCreate(): void",
            "onDestroy(): void",
            "ONCREATE_HELPER: int",
            "x",
        ]));
        let mut out = Out::new(process(&input, 6, 0).unwrap());
        assert_eq!(out.indices(), vec![0, 2]);
        out.done();
        // Non-ASCII anywhere falls back; blank term falls back.
        let mut input = Vec::new();
        pack_string(&mut input, &u("caf"));
        input.extend(packet(&["café(): void"]));
        assert!(process(&input, 6, 0).is_none());
        let mut input = Vec::new();
        pack_string(&mut input, &u("   "));
        input.extend(packet(&["a"]));
        assert!(process(&input, 6, 0).is_none());
    }

    #[test]
    fn malformed_and_caps() {
        assert!(process(&[], 0, 0).is_none());
        assert!(process(&packet(&["La;"]), 7, 0).is_none());
        assert!(process(&packet(&["La;"]), 0, 1).is_none());
        assert!(process(&packet(&["La;"]), -1, 0).is_none());
        // Trailing byte.
        let mut bad = packet(&["La;"]);
        bad.push(0);
        assert!(process(&bad, 0, 0).is_none());
        // Truncated string body.
        let mut bad = packet(&["Lcom/Foo;"]);
        bad.truncate(bad.len() - 2);
        assert!(process(&bad, 0, 0).is_none());
        // Count above cap, and count the packet cannot hold.
        assert!(process(&(MAX_RECORDS as u32 + 1).to_le_bytes(), 0, 0).is_none());
        assert!(process(&1000u32.to_le_bytes(), 0, 0).is_none());
        // String above cap.
        let mut bad = 1u32.to_le_bytes().to_vec();
        bad.extend(((MAX_STRING + 1) as u32).to_le_bytes());
        assert!(process(&bad, 0, 0).is_none());
        // Bad flag values.
        assert!(process(&[2], 1, 0).is_none());
        let bad = groups_packet(&[("classes", "/r/classes", true)], &["/r/a.smali"]);
        let mut bad2 = bad.clone();
        let flag_at = 4 + 4 + 14 + 4 + 20;
        bad2[flag_at] = 9;
        assert!(process(&bad2, 4, 0).is_none());
        // Non-ASCII in a .smali suffix window falls back.
        let input = groups_packet(&[], &["/r/x.\u{17f}mali"]);
        assert!(process(&input, 4, 0).is_none());
        // Oversized input.
        assert!(process(&vec![0u8; MAX_INPUT + 1], 0, 0).is_none());
        // Empty batches are valid.
        let mut out = Out::new(process(&packet(&[]), 0, 0).unwrap());
        assert_eq!(out.u32(), 0);
        out.done();
    }

    #[test]
    fn total_units_cap() {
        // Nine 1M-unit strings exceed the 8M total cap.
        let mut input = 9u32.to_le_bytes().to_vec();
        for _ in 0..9 {
            pack_string(&mut input, &vec![b'a' as u16; MAX_STRING]);
        }
        assert!(process(&input, 0, 0).is_none());
    }

    #[test]
    fn partition_no_hits_and_empty_entries() {
        let mut input = packet(&["Lcom/Gone;"]);
        input.extend(2u32.to_le_bytes());
        input.extend(packet(&["Lcom/A;", "Lcom/B;"]));
        input.extend(packet(&[]));
        let mut out = Out::new(process(&input, 5, 0).unwrap());
        assert_eq!(out.u32(), 2);
        assert_eq!(out.indices(), Vec::<u32>::new());
        assert_eq!(out.indices(), vec![0, 1]);
        assert_eq!(out.indices(), Vec::<u32>::new());
        assert_eq!(out.indices(), Vec::<u32>::new());
        assert_eq!(out.u32(), 0);
        assert_eq!(out.indices(), Vec::<u32>::new());
        out.done();
        // Entry count above cap falls back.
        let mut bad = packet(&[]);
        bad.extend(4097u32.to_le_bytes());
        assert!(process(&bad, 5, 0).is_none());
    }

    #[test]
    fn dangling_empty_deleted_set() {
        let mut input = packet(&[]);
        input.extend(1u32.to_le_bytes());
        for s in ["Lcom/A;", "Lcom/B;", "method"] {
            pack_string(&mut input, &u(s));
        }
        let mut out = Out::new(process(&input, 3, 0).unwrap());
        assert_eq!(out.u32(), 0);
        out.done();
    }

    #[test]
    fn groups_prefix_trap() {
        // /r/classes2/... is not under /r/classes: the separator matters.
        let input = groups_packet(
            &[
                ("classes", "/r/classes", true),
                ("classes2", "/r/classes2", true),
            ],
            &["/r/classes2/a.smali", "/r/classes2/b.smali"],
        );
        let mut out = Out::new(process(&input, 4, 0).unwrap());
        assert_eq!(out.u32(), 1);
        assert_eq!(out.text(), "classes2");
        assert_eq!(out.indices(), vec![0, 1]);
        out.done();
        // A file named exactly ".smali" counts; "x.smali/" does not.
        let input = groups_packet(&[], &["/r/.smali", "/r/x.smali/y.txt", "a.smali"]);
        let mut out = Out::new(process(&input, 4, 0).unwrap());
        assert_eq!(out.u32(), 1);
        assert_eq!(out.text(), "classes");
        assert_eq!(out.indices(), vec![0, 2]);
        out.done();
    }

    #[test]
    fn labels_term_longer_than_label() {
        let mut input = Vec::new();
        pack_string(&mut input, &u("verylongterm"));
        input.extend(packet(&["short", "a verylongterm here"]));
        let mut out = Out::new(process(&input, 6, 0).unwrap());
        assert_eq!(out.indices(), vec![1]);
        out.done();
    }

    #[test]
    fn snippet_whitespace_varieties() {
        // U+2007 and U+202F are space separators: Kotlin trims them.
        let input = snippet_packet(&[("\u{2007}\u{202f}hi\u{2028}", 2, 4)]);
        let mut out = Out::new(process(&input, 2, 0).unwrap());
        assert_eq!(out.u32(), 1);
        assert_eq!((out.i32(), out.i32()), (0, 2));
        assert_eq!(out.text(), "hi");
        out.done();
    }
}
