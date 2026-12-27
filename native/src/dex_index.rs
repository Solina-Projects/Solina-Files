//! Read-only DEX class descriptors and literal string-pool candidates. The
//! dexlib container supplies exact entry names/order; Rust never rewrites DEX
//! or replaces final disassembly/reference analysis. DEX v041 containers,
//! compact dex, odex, big-endian and unknown layouts return compatibility.
use crate::copy::stamp;
use crate::queue_record::decode_modified;
use std::collections::HashSet;
#[cfg(test)]
use std::fs::File;
use std::fs::OpenOptions;
use std::io::{Read, Seek, SeekFrom};
use std::os::unix::fs::OpenOptionsExt;
use std::path::Path;
const MAX_DEX: usize = 128 * 1024 * 1024;
const MAX_TOTAL: usize = 384 * 1024 * 1024;
const MAX_STRINGS: usize = 1_000_000;
const MAX_TYPES: usize = 65_536;
const MAX_OUTPUT: usize = 32 * 1024 * 1024;
const MAX_STRING: usize = 1_048_576;
const MAX_DEXES: usize = 512;
type Units = Vec<u16>;

fn u32at(b: &[u8], at: usize) -> Option<usize> {
    Some(u32::from_le_bytes(b.get(at..at.checked_add(4)?)?.try_into().ok()?) as usize)
}
#[derive(Clone, Copy)]
struct Table {
    start: usize,
    size: usize,
    stride: usize,
}
impl Table {
    fn parse(b: &[u8], at: usize, stride: usize, max: usize, data_start: usize) -> Option<Self> {
        let size = u32at(b, at)?;
        let start = u32at(b, at + 4)?;
        if size > max || size == 0 && start != 0 || size != 0 && (start < 112 || start % 4 != 0) {
            return None;
        }
        if start.checked_add(size.checked_mul(stride)?)? > data_start {
            return None;
        }
        Some(Self {
            start,
            size,
            stride,
        })
    }
    fn at(self, i: usize) -> Option<usize> {
        (i < self.size).then(|| self.start + i * self.stride)
    }
    fn end(self) -> usize {
        self.start + self.size * self.stride
    }
}
struct Dex<'a> {
    bytes: &'a [u8],
    strings: Table,
    types: Table,
    classes: Table,
    fields: Table,
    methods: Table,
    data_start: usize,
}
fn uleb(b: &[u8], at: usize) -> Option<(usize, usize)> {
    let mut value = 0u32;
    for i in 0..5 {
        let v = *b.get(at.checked_add(i)?)?;
        if i == 4 && v > 15 {
            return None;
        }
        value |= ((v & 127) as u32) << (i * 7);
        if v & 128 == 0 {
            return Some((value as usize, at + i + 1));
        }
    }
    None
}
fn fold(u: u16) -> u16 {
    if (65..=90).contains(&u) {
        u + 32
    } else {
        u
    }
}
// KMP avoids repeated scans of a long adversarial literal.
struct Literal {
    pattern: Vec<u16>,
    prefix: Vec<usize>,
    sensitive: bool,
}
impl Literal {
    fn new(query: &[u16], sensitive: bool) -> Self {
        let pattern: Vec<u16> = query
            .iter()
            .map(|&u| if sensitive { u } else { fold(u) })
            .collect();
        let mut prefix = vec![0; pattern.len()];
        for i in 1..pattern.len() {
            let mut j = prefix[i - 1];
            while j > 0 && pattern[i] != pattern[j] {
                j = prefix[j - 1];
            }
            if pattern[i] == pattern[j] {
                j += 1;
            }
            prefix[i] = j;
        }
        Self {
            pattern,
            prefix,
            sensitive,
        }
    }
    fn matches(&self, value: &[u16]) -> bool {
        if self.pattern.is_empty() {
            return false;
        }
        let mut j = 0;
        for &u in value {
            let u = if self.sensitive { u } else { fold(u) };
            while j > 0 && u != self.pattern[j] {
                j = self.prefix[j - 1];
            }
            if u == self.pattern[j] {
                j += 1;
            }
            if j == self.pattern.len() {
                return true;
            }
        }
        false
    }
}
impl<'a> Dex<'a> {
    fn parse(b: &'a [u8]) -> Option<Self> {
        if b.len() < 112
            || b.len() > MAX_DEX
            || &b[..4] != b"dex\n"
            || b[7] != 0
            || !matches!(&b[4..7], b"035" | b"037" | b"038" | b"039" | b"040")
            || u32at(b, 32)? != b.len()
            || u32at(b, 36)? != 112
            || u32at(b, 40)? != 0x12345678
        {
            return None;
        }
        let size = u32at(b, 104)?;
        let data_start = u32at(b, 108)?;
        if data_start < 112 || data_start % 4 != 0 || data_start.checked_add(size)? != b.len() {
            return None;
        }
        let strings = Table::parse(b, 56, 4, MAX_STRINGS, data_start)?;
        let types = Table::parse(b, 64, 4, MAX_TYPES, data_start)?;
        let proto = Table::parse(b, 72, 12, MAX_TYPES, data_start)?;
        let fields = Table::parse(b, 80, 8, MAX_TYPES, data_start)?;
        let methods = Table::parse(b, 88, 8, MAX_TYPES, data_start)?;
        let classes = Table::parse(b, 96, 32, MAX_TYPES, data_start)?;
        let mut spans = [strings, types, proto, fields, methods, classes]
            .into_iter()
            .filter(|t| t.size != 0)
            .collect::<Vec<_>>();
        spans.sort_by_key(|t| t.start);
        let mut end = 112;
        for t in spans {
            if t.start < end {
                return None;
            }
            end = t.end();
        }
        Some(Self {
            bytes: b,
            strings,
            types,
            classes,
            fields,
            methods,
            data_start,
        })
    }
    fn string(&self, index: usize) -> Option<Units> {
        let off = u32at(self.bytes, self.strings.at(index)?)?;
        if off < self.data_start || off >= self.bytes.len() {
            return None;
        }
        let (units, start) = uleb(self.bytes, off)?;
        if units > MAX_STRING {
            return None;
        }
        let rest = self.bytes.get(start..)?;
        let limit = units.checked_mul(3)?.checked_add(1)?.min(rest.len());
        let end = memchr::memchr(0, rest.get(..limit)?)?;
        let decoded = decode_modified(&rest[..end])?;
        (decoded.len() == units).then_some(decoded)
    }
    fn descriptor(&self, index: usize) -> Option<Units> {
        let string_index = u32at(self.bytes, self.types.at(index)?)?;
        self.string(string_index)
    }
    fn classes(&self, out: &mut Output) -> Option<()> {
        let mut seen = HashSet::new();
        for i in 0..self.classes.size {
            let index = u32at(self.bytes, self.classes.at(i)?)?;
            if !seen.insert(index) {
                return None;
            }
            let value = self.descriptor(index)?;
            if value.len() < 3
                || value.first() != Some(&(b'L' as u16))
                || value.last() != Some(&(b';' as u16))
                || value.contains(&0)
            {
                return None;
            }
            out.add(&value)?;
        }
        Some(())
    }
    // Pre-filter *declared* members, not all references in method_ids or
    // field_ids. Class data encodes four independently delta-coded lists.
    // Unicode case-insensitive names are conservatively retained for JVM.
    fn member_candidates(
        &self,
        query: &[u16],
        sensitive: bool,
        methods: bool,
        out: &mut Output,
    ) -> Option<()> {
        let literal = Literal::new(query, sensitive);
        let target = if methods { self.methods } else { self.fields };
        let mut matches = Vec::with_capacity(target.size);
        let mut units = 0usize;
        for i in 0..target.size {
            let at = target.at(i)?;
            let name = self.string(u32at(self.bytes, at + 4)?)?;
            units = units.checked_add(name.len())?;
            if units > MAX_DEX || name.is_empty() || name.contains(&0) {
                return None;
            }
            matches.push(!sensitive && name.iter().any(|&v| v > 127) || literal.matches(&name));
        }
        let mut classes = HashSet::new();
        let mut offsets = HashSet::new();
        let mut member_budget = 500_000usize;
        for class in 0..self.classes.size {
            let at = self.classes.at(class)?;
            let owner = u32at(self.bytes, at)?;
            if owner >= self.types.size || !classes.insert(owner) {
                return None;
            }
            let mut cursor = u32at(self.bytes, at + 24)?;
            if cursor == 0 {
                continue;
            }
            if cursor < self.data_start || cursor >= self.bytes.len() || !offsets.insert(cursor) {
                return None;
            }
            let counts = {
                let mut counts = [0; 4];
                for count in &mut counts {
                    (*count, cursor) = uleb(self.bytes, cursor)?;
                }
                counts
            };
            if counts[0].checked_add(counts[1])? > self.fields.size
                || counts[2].checked_add(counts[3])? > self.methods.size
            {
                return None;
            }
            let mut hit = false;
            let mut declared_fields = HashSet::new();
            let mut declared_methods = HashSet::new();
            for (list, count) in counts.into_iter().enumerate() {
                let is_method = list >= 2;
                let table = if is_method { self.methods } else { self.fields };
                let declared = if is_method {
                    &mut declared_methods
                } else {
                    &mut declared_fields
                };
                member_budget = member_budget.checked_sub(count)?;
                let mut index = 0usize;
                for row in 0..count {
                    let delta;
                    (delta, cursor) = uleb(self.bytes, cursor)?;
                    if row != 0 && delta == 0 {
                        return None;
                    }
                    index = index.checked_add(delta)?;
                    let entry = table.at(index)?;
                    let declaring_type =
                        u16::from_le_bytes(self.bytes.get(entry..entry + 2)?.try_into().ok()?)
                            as usize;
                    if declaring_type != owner || !declared.insert(index) {
                        return None;
                    }
                    // Access flags; code offset follows for methods only.
                    (_, cursor) = uleb(self.bytes, cursor)?;
                    if is_method {
                        let code;
                        (code, cursor) = uleb(self.bytes, cursor)?;
                        if code != 0
                            && (code < self.data_start
                                || code % 4 != 0
                                || code.checked_add(16)? > self.bytes.len())
                        {
                            return None;
                        }
                    }
                    if is_method == methods && matches[index] {
                        hit = true;
                    }
                }
            }
            if hit {
                let value = self.descriptor(owner)?;
                if value.len() < 3
                    || value.first() != Some(&(b'L' as u16))
                    || value.last() != Some(&(b';' as u16))
                    || value.contains(&0)
                {
                    return None;
                }
                out.add(&value)?;
            }
        }
        Some(())
    }
    fn matches(&self, query: &[u16], sensitive: bool, out: &mut Output) -> Option<()> {
        let literal = Literal::new(query, sensitive);
        let mut scan_units = 0usize;
        for i in 0..self.strings.size {
            let s = self.string(i)?;
            scan_units = scan_units.checked_add(s.len())?;
            if scan_units > MAX_DEX {
                return None;
            }
            // Non-ASCII names retain Java case-insensitive semantics.
            let hit = !sensitive && s.iter().any(|&u| u > 127) || literal.matches(&s);
            if hit {
                out.add(&s)?;
            }
        }
        Some(())
    }
}
/// Packet: group count followed by (row count, exact UTF-16 strings) groups
/// in the same order as the caller's entry names. Empty groups are valid.
struct Output {
    bytes: Vec<u8>,
    start: usize,
    count: u32,
}
impl Output {
    fn new(n: usize) -> Self {
        Self {
            bytes: (n as u32).to_be_bytes().to_vec(),
            start: 4,
            count: 0,
        }
    }
    fn begin(&mut self) -> Option<()> {
        if self.bytes.len() + 4 > MAX_OUTPUT {
            return None;
        }
        self.start = self.bytes.len();
        self.count = 0;
        self.bytes.extend_from_slice(&0u32.to_be_bytes());
        Some(())
    }
    fn add(&mut self, s: &[u16]) -> Option<()> {
        let bytes = s.len().checked_mul(2)?.checked_add(4)?;
        if self.bytes.len().checked_add(bytes)? > MAX_OUTPUT {
            return None;
        }
        self.bytes
            .extend_from_slice(&(s.len() as u32).to_be_bytes());
        for v in s {
            self.bytes.extend_from_slice(&v.to_be_bytes());
        }
        self.count = self.count.checked_add(1)?;
        Some(())
    }
    fn finish(&mut self) {
        self.bytes[self.start..self.start + 4].copy_from_slice(&self.count.to_be_bytes());
    }
}
fn read_exact_dex(reader: &mut impl Read, expected: usize) -> Option<Vec<u8>> {
    if !(112..=MAX_DEX).contains(&expected) {
        return None;
    }
    let mut out = Vec::with_capacity(expected);
    reader
        .take(expected as u64 + 1)
        .read_to_end(&mut out)
        .ok()?;
    (out.len() == expected).then_some(out)
}
fn identity(s: crate::copy::Stamp) -> [i64; 7] {
    [s.0 as i64, s.1 as i64, s.2 as i64, s.3, s.4, s.5, s.6]
}
pub fn file_identity(path: &Path) -> Option<[i64; 7]> {
    let meta = std::fs::symlink_metadata(path).ok()?;
    meta.is_file().then(|| identity(stamp(&meta)))
}
pub fn scan(
    path: &Path,
    names: &[String],
    mode: i32,
    query: &[u16],
    sensitive: bool,
    expected_identity: Option<&[i64]>,
) -> Option<Vec<u8>> {
    if names.is_empty()
        || names.len() > MAX_DEXES
        || !matches!(mode, 0..=3)
        || mode != 0
            && (query.is_empty()
                || query.len() > 4096
                || !sensitive && query.iter().any(|&v| v > 127))
    {
        return None;
    }
    let mut file = OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
        .open(path)
        .ok()?;
    let meta = file.metadata().ok()?;
    if !meta.is_file() {
        return None;
    }
    let expected = stamp(&meta);
    if expected_identity.is_some_and(|id| id != identity(expected)) {
        return None;
    }
    let mut magic = [0; 4];
    file.read_exact(&mut magic).ok()?;
    file.seek(SeekFrom::Start(0)).ok()?;
    let mut out = Output::new(names.len());
    let mut total = 0usize;
    let mut process = |data: Vec<u8>, out: &mut Output| -> Option<()> {
        total = total.checked_add(data.len())?;
        if total > MAX_TOTAL {
            return None;
        }
        let dex = Dex::parse(&data)?;
        out.begin()?;
        match mode {
            0 => dex.classes(out)?,
            1 => dex.matches(query, sensitive, out)?,
            2 | 3 => dex.member_candidates(query, sensitive, mode == 2, out)?,
            _ => return None,
        }
        out.finish();
        Some(())
    };
    if &magic == b"dex\n" {
        if names.len() != 1 {
            return None;
        }
        let data = read_exact_dex(&mut file, usize::try_from(meta.len()).ok()?)?;
        process(data, &mut out)?;
    } else if &magic == b"PK\x03\x04" {
        let count = crate::unpack::zip_count(&mut file).ok()?;
        let mut zip = zip::ZipArchive::new(&mut file).ok()?;
        if zip.len() != count {
            return None;
        }
        let wanted: HashSet<_> = names.iter().map(String::as_str).collect();
        if wanted.len() != names.len() {
            return None;
        }
        let mut found = HashSet::new();
        for i in 0..zip.len() {
            let e = zip.by_index_raw(i).ok()?;
            if wanted.contains(e.name())
                && (!found.insert(e.name().to_owned()) || e.name_raw() != e.name().as_bytes())
            {
                return None;
            }
        }
        if found.len() != names.len() {
            return None;
        }
        for name in names {
            let mut e = zip.by_name(name).ok()?;
            if e.encrypted()
                || !matches!(
                    e.compression(),
                    zip::CompressionMethod::Stored | zip::CompressionMethod::Deflated
                )
            {
                return None;
            }
            let expected = usize::try_from(e.size()).ok()?;
            let data = read_exact_dex(&mut e, expected)?;
            process(data, &mut out)?;
        }
    } else {
        return None;
    }
    if stamp(&file.metadata().ok()?) != expected
        || stamp(&std::fs::symlink_metadata(path).ok()?) != expected
    {
        return None;
    }
    Some(out.bytes)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Write;
    fn put(b: &mut [u8], at: usize, value: usize) {
        b[at..at + 4].copy_from_slice(&(value as u32).to_le_bytes());
    }
    fn fixture() -> Vec<u8> {
        let mut b = vec![0; 164];
        b[..8].copy_from_slice(b"dex\n035\0");
        put(&mut b, 36, 112);
        put(&mut b, 40, 0x12345678);
        put(&mut b, 56, 4);
        put(&mut b, 60, 112);
        put(&mut b, 64, 1);
        put(&mut b, 68, 128);
        put(&mut b, 96, 1);
        put(&mut b, 100, 132);
        put(&mut b, 108, 164);
        for (i, s) in [
            b"LFoo;".as_slice(),
            b"Hello",
            b"hELLo",
            b"\xd8\xb3\xd9\x84\xd8\xa7\xd9\x85",
        ]
        .iter()
        .enumerate()
        {
            let at = b.len();
            put(&mut b, 112 + i * 4, at);
            b.push(if i == 3 { 4 } else { 5 });
            b.extend_from_slice(s);
            b.push(0);
        }
        let len = b.len();
        put(&mut b, 32, len);
        put(&mut b, 104, len - 164);
        b
    }
    #[test]
    fn checked_tables_unicode_and_matching() {
        let b = fixture();
        let dex = Dex::parse(&b).unwrap();
        assert_eq!(
            String::from_utf16(&dex.descriptor(0).unwrap()).unwrap(),
            "LFoo;"
        );
        assert_eq!(String::from_utf16(&dex.string(3).unwrap()).unwrap(), "سلام");
        let mut out = Output::new(1);
        out.begin().unwrap();
        dex.matches(&"hello".encode_utf16().collect::<Vec<_>>(), false, &mut out)
            .unwrap();
        out.finish();
        // Two ASCII hits and a Unicode candidate, which JVM will filter.
        assert_eq!(out.count, 3);
        let mut bad = b.clone();
        put(&mut bad, 60, 163);
        assert!(Dex::parse(&bad).is_none());
        let mut bad = b.clone();
        put(&mut bad, 112, 112);
        assert!(Dex::parse(&bad).unwrap().descriptor(0).is_none());
        let mut bad = b.clone();
        let last = bad.len() - 1;
        bad[last] = 1;
        assert!(Dex::parse(&bad).unwrap().string(3).is_none());
    }
    #[test]
    fn member_prefilter_uses_declarations_and_rejects_bad_deltas() {
        // String table: class type, field name, method name, unrelated ID.
        let mut b = vec![0; 200];
        b[..8].copy_from_slice(b"dex\n035\0");
        for (at, value) in [
            (36, 112),
            (40, 0x12345678),
            (56, 4),
            (60, 112),
            (64, 1),
            (68, 128),
            (80, 1),
            (84, 132),
            (88, 2),
            (92, 140),
            (96, 1),
            (100, 156),
            (108, 200),
        ] {
            put(&mut b, at, value);
        }
        put(&mut b, 136, 1);
        put(&mut b, 144, 2);
        put(&mut b, 152, 3);
        for (i, value) in ["LTest;", "fieldName", "methodName", "unrelated"]
            .iter()
            .enumerate()
        {
            let at = b.len();
            put(&mut b, 112 + i * 4, at);
            b.push(value.len() as u8);
            b.extend_from_slice(value.as_bytes());
            b.push(0);
        }
        let data = b.len();
        put(&mut b, 180, data);
        // 1 static field, 0 instance, 1 direct method, 0 virtual.
        b.extend_from_slice(&[1, 0, 1, 0, 0, 1, 0, 1, 0]);
        let len = b.len();
        put(&mut b, 32, len);
        put(&mut b, 104, len - 200);
        let candidates = |b: &[u8], q: &str, methods: bool| -> Option<u32> {
            let dex = Dex::parse(b)?;
            let mut out = Output::new(1);
            out.begin()?;
            dex.member_candidates(
                &q.encode_utf16().collect::<Vec<_>>(),
                true,
                methods,
                &mut out,
            )?;
            Some(out.count)
        };
        assert_eq!(candidates(&b, "method", true), Some(1));
        assert_eq!(candidates(&b, "unrelated", true), Some(0));
        assert_eq!(candidates(&b, "field", false), Some(1));
        assert_eq!(candidates(&b, "field", true), Some(0));
        b[data + 6] = 2; // method index is outside table
        assert_eq!(candidates(&b, "method", true), None);
    }
    #[test]
    fn multiple_entries_in_caller_order() {
        let path =
            std::env::temp_dir().join(format!("solina-dex-index-{}.zip", std::process::id()));
        let mut z = zip::ZipWriter::new(File::create(&path).unwrap());
        for s in ["classes2.dex", "classes.dex"] {
            z.start_file(s, zip::write::SimpleFileOptions::default())
                .unwrap();
            z.write_all(&fixture()).unwrap();
        }
        z.finish().unwrap();
        let data = scan(
            &path,
            &["classes.dex".into(), "classes2.dex".into()],
            0,
            &[],
            true,
            None,
        )
        .unwrap();
        assert_eq!(u32::from_be_bytes(data[..4].try_into().unwrap()), 2);
        assert!(scan(&path, &["classes3.dex".into()], 0, &[], true, None).is_none());
        std::fs::remove_file(path).unwrap();
    }
}
