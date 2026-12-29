//! One-shot IL2CPP `global-metadata.dat` dump: parse + render `dump.cs`-style
//! text in a single native call, byte-for-byte matching the Kotlin path
//! (`Il2CppMetadataParser` in Il2CppMetadata.kt + `Il2CppDumper.render` /
//! `renderType` in Il2CppDumper.kt).
//!
//! Self-contained: it needs nothing from `il2cpp.rs` (the row decoder); the
//! record layouts below re-derive the same offsets that module encodes.
//! No crates beyond std.
//!
//! Contract: [`dump`] returns `None` on *any* malformed, unsupported or
//! over-cap input; the caller then falls back to the Kotlin path, which
//! reproduces the exact error / output. It must never return a packet that
//! differs from what Kotlin would have produced for the same bytes.
//!
//! Packet (all little-endian):
//! ```text
//! u32 version_code   240 = "24", 241 = "24.1", else 27 / 28 / 29
//! u32 image_count
//! u32 type_count
//! u32 method_count
//! u32 field_count
//! u32 string_literal_count
//! u32 text_len       number of UTF-16 code units that follow
//! u16[text_len]      rendered dump, UTF-16LE (lone surrogates preserved,
//!                    e.g. from the APK name or a System.Char default)
//! ```
//! Total packet length is exactly `28 + 2 * text_len` and <= 64 MiB.

use std::collections::{HashMap, HashSet};
use std::rc::Rc;

const MAX_METADATA: usize = 32 * 1024 * 1024;
const MAX_OUTPUT: usize = 64 * 1024 * 1024;
/// Same per-table row cap the existing native row decoder uses
/// (`nativeRows` in Kotlin / `MAX_ROWS` in il2cpp.rs).
const MAX_ROWS: usize = 500_000;
/// Index arrays (interfaces / nested types) are not row tables in Kotlin;
/// bound them generously (a 32 MiB section holds at most 8M i32s).
const MAX_INDEX_ARRAY: usize = 4_000_000;
const MAX_APK_NAME: usize = 65_535;
/// Total elementary steps (member-range iterations, declaring-chain steps,
/// string bytes scanned/cloned). Guards against quadratic blow-ups from
/// hostile ranges/chains that the output cap alone would not stop (e.g.
/// 500k types each claiming 65535 out-of-range methods, which render
/// nothing). Exceeding it returns None and Kotlin handles the file.
const MAX_WORK: u64 = 64_000_000;

type U16s = Rc<[u16]>;

fn u16s(s: &str) -> U16s {
    s.encode_utf16().collect::<Vec<_>>().into()
}

/// Bounded UTF-16 output sink. `push` returns false once the cap would be
/// exceeded; callers propagate that as `None`.
struct Writer {
    buf: Vec<u16>,
    cap_units: usize,
}

impl Writer {
    fn new(cap_units: usize) -> Self {
        Writer {
            buf: Vec::new(),
            cap_units,
        }
    }
    fn push(&mut self, units: &[u16]) -> bool {
        if units.len() > self.cap_units.saturating_sub(self.buf.len()) {
            return false;
        }
        self.buf.extend_from_slice(units);
        true
    }
    fn push_str(&mut self, s: &str) -> bool {
        // ASCII fast path is unnecessary; encode_utf16 is fine at this size.
        if s.len() > self.cap_units.saturating_sub(self.buf.len()) && s.is_ascii() {
            return false;
        }
        let start = self.buf.len();
        self.buf.extend(s.encode_utf16());
        if self.buf.len() > self.cap_units {
            self.buf.truncate(start);
            return false;
        }
        true
    }
    fn blank(&mut self) -> bool {
        self.push(&[b'\n' as u16])
    }
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
enum Version {
    V24,
    V24_1,
    V27,
    V28,
    V29,
}

impl Version {
    fn code(self) -> u32 {
        match self {
            Version::V24 => 240,
            Version::V24_1 => 241,
            Version::V27 => 27,
            Version::V28 => 28,
            Version::V29 => 29,
        }
    }
    fn label(self) -> &'static str {
        match self {
            Version::V24 => "24",
            Version::V24_1 => "24.1",
            Version::V27 => "27",
            Version::V28 => "28",
            Version::V29 => "29",
        }
    }
    fn is24(self) -> bool {
        self == Version::V24
    }
    fn legacy(self) -> bool {
        matches!(self, Version::V24 | Version::V24_1)
    }
    // Record sizes, mirroring Il2CppMetadataParser.parse().
    fn image_stride(self) -> usize {
        if self.is24() {
            32
        } else {
            40
        }
    }
    fn assembly_stride(self) -> usize {
        // 24.1 keeps the v24 assembly record (68), unlike the other tables.
        if self.legacy() {
            68
        } else {
            64
        }
    }
    fn type_stride(self) -> usize {
        match self {
            Version::V24 => 104,
            Version::V24_1 => 96,
            _ => 88,
        }
    }
    fn method_stride(self) -> usize {
        match self {
            Version::V24 => 56,
            Version::V24_1 => 52,
            _ => 36,
        }
    }
    fn parameter_stride(self) -> usize {
        if self.is24() {
            16
        } else {
            12
        }
    }
    fn field_stride(self) -> usize {
        if self.is24() {
            16
        } else {
            12
        }
    }
    fn property_stride(self) -> usize {
        if self.is24() {
            24
        } else {
            20
        }
    }
    fn event_stride(self) -> usize {
        if self.is24() {
            28
        } else {
            24
        }
    }
}

#[derive(Clone, Copy, Default)]
struct Section {
    offset: i32,
    size: i32,
}

struct TypeDef {
    name_index: i32,
    namespace_index: i32,
    byval_type_index: i32,
    declaring_type_index: i32,
    parent_index: i32,
    element_type_index: i32,
    generic_container_index: i32,
    flags: i32,
    field_start: i32,
    method_start: i32,
    event_start: i32,
    property_start: i32,
    interfaces_start: i32,
    method_count: i32,
    property_count: i32,
    field_count: i32,
    event_count: i32,
    interfaces_count: i32,
    bitfield: i32,
}

struct MethodDef {
    name_index: i32,
    return_type: i32,
    parameter_start: i32,
    flags: i32,
    parameter_count: i32,
}

struct Parser<'a> {
    bytes: &'a [u8],
    version: Version,
    string_offset: i32,
    string_size: i32,
    default_value_data_offset: i32,
    images: Vec<(i32, i32, i32, i32)>, // name, assembly, type_start, type_count
    assemblies: Vec<i32>,              // name indices
    type_defs: Vec<TypeDef>,
    method_defs: Vec<MethodDef>,
    field_defs: Vec<(i32, i32)>,         // name, type
    parameter_defs: Vec<(i32, i32)>,     // name, type
    property_defs: Vec<(i32, i32, i32)>, // name, get, set
    event_defs: Vec<(i32, i32)>,         // name, type
    generic_containers: Vec<(i32, i32)>, // type_argc, generic_parameter_start
    generic_parameters: Vec<i32>,        // name indices
    interface_indices: Vec<i32>,
    field_defaults: HashMap<i32, i32>, // field index -> data index (last wins)
    string_literal_count: usize,
    byval_to_def: HashMap<i32, usize>, // first wins
    string_cache: HashMap<i32, U16s>,
    qualified_cache: HashMap<usize, U16s>,
    work: u64,
}

impl<'a> Parser<'a> {
    fn tick(&mut self, n: u64) -> Option<()> {
        self.work = self.work.checked_add(n)?;
        if self.work > MAX_WORK {
            None
        } else {
            Some(())
        }
    }

    fn i32_at(&self, off: usize) -> Option<i32> {
        let b = self.bytes.get(off..off + 4)?;
        Some(i32::from_le_bytes(b.try_into().ok()?))
    }
    fn u16_at(&self, off: usize) -> Option<i32> {
        let b = self.bytes.get(off..off + 2)?;
        Some(u16::from_le_bytes(b.try_into().ok()?) as i32)
    }

    /// Kotlin `checkCount` plus the native row cap.
    fn check_count(&self, size: i32, record: usize) -> Option<usize> {
        if size < 0 || (size as usize) % record != 0 {
            return None;
        }
        let count = size as usize / record;
        if count > MAX_ROWS {
            return None;
        }
        Some(count)
    }

    /// Kotlin `stringAt`: out-of-range index yields "", the string runs to
    /// the first NUL or the end of the string section. Java decodes UTF-8
    /// with U+FFFD replacement; rather than emulate its malformed-sequence
    /// rules we reject invalid UTF-8 to the Kotlin fallback (real metadata
    /// names are valid UTF-8; a hostile file just takes the slow path).
    fn string_at(&mut self, index: i32) -> Option<U16s> {
        if let Some(s) = self.string_cache.get(&index) {
            return Some(s.clone());
        }
        if index < 0 || index >= self.string_size {
            return Some(u16s(""));
        }
        let start = (self.string_offset + index) as usize;
        let limit = (self.string_offset + self.string_size) as usize;
        let slice = self.bytes.get(start..limit)?;
        let end = slice.iter().position(|&b| b == 0).unwrap_or(slice.len());
        // A single name this long cannot be a real identifier; rejecting
        // keeps allocations bounded and Kotlin renders it instead.
        if end > 4 * 1024 * 1024 {
            return None;
        }
        self.tick(end as u64 + 1)?;
        let text = std::str::from_utf8(&slice[..end]).ok()?;
        let value: U16s = text.encode_utf16().collect::<Vec<_>>().into();
        self.string_cache.insert(index, value.clone());
        Some(value)
    }

    fn type_name(&mut self, type_index: i32) -> Option<U16s> {
        if type_index < 0 {
            return Some(u16s("?"));
        }
        match self.byval_to_def.get(&type_index).copied() {
            None => Some(u16s(&format!("type#{type_index}"))),
            Some(def_idx) => self.qualified_name(def_idx),
        }
    }

    fn qualified_name(&mut self, def_idx: usize) -> Option<U16s> {
        if let Some(s) = self.qualified_cache.get(&def_idx) {
            return Some(s.clone());
        }
        // Declaring-type chain, innermost last; `seen` breaks cycles exactly
        // like Kotlin (the repeated type is not emitted twice).
        let mut chain: Vec<U16s> = Vec::new();
        let mut seen: HashSet<usize> = HashSet::new();
        let mut cur: Option<i32> = Some(def_idx as i32);
        while let Some(c) = cur {
            if c < 0 || c as usize >= self.type_defs.len() || !seen.insert(c as usize) {
                break;
            }
            self.tick(1)?;
            let name_index = self.type_defs[c as usize].name_index;
            let declaring = self.type_defs[c as usize].declaring_type_index;
            chain.push(self.string_at(name_index)?);
            cur = if declaring >= 0 {
                Some(declaring)
            } else {
                None
            };
        }
        // Bound the assembled name before allocating it: many defs can
        // share one long name index, so chain length alone is no bound.
        let chain_units: usize = chain.iter().map(|p| p.len() + 1).sum();
        if chain_units > MAX_OUTPUT / 2 {
            return None;
        }
        chain.reverse();
        let namespace_index = self.type_defs[def_idx].namespace_index;
        let namespace = self.string_at(namespace_index)?;
        let mut out: Vec<u16> = Vec::new();
        if !namespace.is_empty() {
            out.extend_from_slice(&namespace);
            out.push(b'.' as u16);
        }
        for (i, part) in chain.iter().enumerate() {
            if i > 0 {
                out.push(b'.' as u16);
            }
            out.extend_from_slice(part);
        }
        let suffix = self.generic_suffix(def_idx)?;
        out.extend_from_slice(&suffix);
        self.tick(out.len() as u64)?;
        let value: U16s = out.into();
        self.qualified_cache.insert(def_idx, value.clone());
        Some(value)
    }

    fn generic_suffix(&mut self, def_idx: usize) -> Option<U16s> {
        let container_idx = self.type_defs[def_idx].generic_container_index;
        if container_idx < 0 || container_idx as usize >= self.generic_containers.len() {
            return Some(u16s(""));
        }
        let (type_argc, start) = self.generic_containers[container_idx as usize];
        if type_argc <= 0 {
            return Some(u16s(""));
        }
        // Kotlin coerceIn quirks: a negative start clamps the first index to
        // 0 while the end is computed from the unclamped start.
        let total = self.generic_parameters.len() as i64;
        let first = (start as i64).clamp(0, total);
        let end = (start as i64 + type_argc as i64).clamp(0, total);
        if first >= end {
            return Some(u16s(""));
        }
        let mut out: Vec<u16> = vec![b'<' as u16];
        for k in first..end {
            self.tick(1)?;
            if k > first {
                out.extend_from_slice(&u16s(", "));
            }
            let name_index = self.generic_parameters[k as usize];
            let name = self.string_at(name_index)?;
            if out.len() + name.len() > MAX_OUTPUT / 2 {
                return None;
            }
            out.extend_from_slice(&name);
        }
        out.push(b'>' as u16);
        Some(out.into())
    }

    fn access_name(flags: i32) -> &'static str {
        match flags & 0x7 {
            1 => "private",
            2 => "private protected",
            3 => "internal",
            4 => "protected",
            5 => "protected internal",
            6 => "public",
            _ => "",
        }
    }

    /// Iterate a Kotlin `(start until start + count)` member range with
    /// 32-bit wrapping on the end, yielding only in-table indices. The
    /// iteration itself is work-capped even when every index is filtered.
    fn member_range(&mut self, start: i32, count: i32, table_len: usize) -> Option<Vec<usize>> {
        let end = start.wrapping_add(count);
        let mut out = Vec::new();
        if start < end {
            self.tick((end as i64 - start as i64) as u64)?;
            let lo = (start as i64).max(0);
            let hi = (end as i64).min(table_len as i64);
            if lo < hi {
                out.extend((lo..hi).map(|k| k as usize));
            }
        }
        Some(out)
    }

    fn default_value(&mut self, field_idx: usize, field_type_index: i32) -> Option<Option<U16s>> {
        let data_index = match self.field_defaults.get(&(field_idx as i32)) {
            None => return Some(None),
            Some(&d) => d,
        };
        // Kotlin: Int addition that can wrap; then a whole-file bounds check
        // (not bounded to the default-value data section).
        let off = self.default_value_data_offset.wrapping_add(data_index);
        if off < 0 || off as usize >= self.bytes.len() {
            return Some(None);
        }
        let off = off as usize;
        let mut decode_name = self.type_name(field_type_index)?;
        // Enums decode with their underlying (element) type.
        if let Some(&def_idx) = self.byval_to_def.get(&field_type_index) {
            let def = &self.type_defs[def_idx];
            if (def.bitfield >> 1) & 0x1 != 0 && def.element_type_index >= 0 {
                decode_name = self.type_name(def.element_type_index)?;
            }
        }
        let name: String = char::decode_utf16(decode_name.iter().copied())
            .map(|r| r.unwrap_or('\u{FFFD}'))
            .collect();
        let b = self.bytes;
        let has = |n: usize| off + n < b.len(); // Kotlin: off + n - 1 < size, i.e. off+n<size for n>=1 widths below
        let value: Option<U16s> = match name.as_str() {
            "System.Boolean" => Some(u16s(if b[off] != 0 { "true" } else { "false" })),
            "System.SByte" => Some(u16s(&(b[off] as i8).to_string())),
            "System.Byte" => Some(u16s(&b[off].to_string())),
            "System.Int16" if has(1) => {
                Some(u16s(&i16::from_le_bytes([b[off], b[off + 1]]).to_string()))
            }
            "System.UInt16" if has(1) => {
                Some(u16s(&u16::from_le_bytes([b[off], b[off + 1]]).to_string()))
            }
            "System.Int32" if has(3) => Some(u16s(&self.i32_at(off)?.to_string())),
            "System.UInt32" if has(3) => Some(u16s(&(self.i32_at(off)? as u32).to_string())),
            "System.Int64" if has(7) => Some(u16s(&i64_at(b, off)?.to_string())),
            "System.UInt64" if has(7) => Some(u16s(&(i64_at(b, off)? as u64).to_string())),
            "System.Single" if has(3) => {
                let v = f32::from_bits(self.i32_at(off)? as u32);
                // Java's subnormal formatting (1.4E-45) differs from the
                // shortest-round-trip digits Rust produces; reject those
                // rare defaults to the Kotlin fallback.
                if v != 0.0 && v.is_subnormal() {
                    return None;
                }
                Some(u16s(&java_float(v)))
            }
            "System.Double" if has(7) => {
                let v = f64::from_bits(i64_at(b, off)? as u64);
                if v != 0.0 && v.is_subnormal() {
                    return None;
                }
                Some(u16s(&java_double(v)))
            }
            "System.Char" if has(1) => {
                // May be a lone surrogate; preserved as a code unit.
                let c = u16::from_le_bytes([b[off], b[off + 1]]);
                Some(vec![b'\'' as u16, c, b'\'' as u16].into())
            }
            "System.Object" => Some(u16s("null")),
            _ => None,
        };
        Some(value)
    }
}

fn i64_at(b: &[u8], off: usize) -> Option<i64> {
    Some(i64::from_le_bytes(b.get(off..off + 8)?.try_into().ok()?))
}

/// Java `Float.toString` / `Double.toString` formatting: shortest
/// round-trip digits (Rust's `{:e}` supplies them), then Java's layout
/// rules — plain notation for 10^-3 <= |v| < 10^7, otherwise scientific
/// `d.dddE<exp>` with no `+` and no leading zeros in the exponent.
fn java_decimal(digits_exp: &str, negative: bool) -> String {
    // digits_exp looks like "1.2345e6", "1e7", "5e-324" (Rust LowerExp).
    let (mantissa, exp_str) = digits_exp.split_once('e').unwrap_or((digits_exp, "0"));
    let exp: i32 = exp_str.parse().unwrap_or(0);
    let digits: String = mantissa.chars().filter(|c| *c != '.').collect();
    let digits = digits.trim_end_matches('0');
    let digits = if digits.is_empty() { "0" } else { digits };
    let mut out = String::new();
    if negative {
        out.push('-');
    }
    if (-3..7).contains(&exp) {
        if exp >= 0 {
            let int_len = exp as usize + 1;
            if digits.len() > int_len {
                out.push_str(&digits[..int_len]);
                out.push('.');
                out.push_str(&digits[int_len..]);
            } else {
                out.push_str(digits);
                for _ in digits.len()..int_len {
                    out.push('0');
                }
                out.push_str(".0");
            }
        } else {
            out.push_str("0.");
            for _ in 0..(-exp - 1) {
                out.push('0');
            }
            out.push_str(digits);
        }
    } else {
        out.push_str(&digits[..1]);
        out.push('.');
        if digits.len() > 1 {
            out.push_str(&digits[1..]);
        } else {
            out.push('0');
        }
        out.push('E');
        out.push_str(&exp.to_string());
    }
    out
}

fn java_float(v: f32) -> String {
    if v.is_nan() {
        return "NaN".into();
    }
    if v.is_infinite() {
        return if v > 0.0 {
            "Infinity".into()
        } else {
            "-Infinity".into()
        };
    }
    if v == 0.0 {
        return if v.is_sign_negative() {
            "-0.0".into()
        } else {
            "0.0".into()
        };
    }
    java_decimal(&format!("{:e}", v.abs()), v < 0.0)
}

fn java_double(v: f64) -> String {
    if v.is_nan() {
        return "NaN".into();
    }
    if v.is_infinite() {
        return if v > 0.0 {
            "Infinity".into()
        } else {
            "-Infinity".into()
        };
    }
    if v == 0.0 {
        return if v.is_sign_negative() {
            "-0.0".into()
        } else {
            "0.0".into()
        };
    }
    java_decimal(&format!("{:e}", v.abs()), v < 0.0)
}

struct Sections {
    string_literal: Section,
    string: Section,
    events: Section,
    properties: Section,
    methods: Section,
    parameter_defaults: Section,
    field_defaults: Section,
    default_data: Section,
    parameters: Section,
    fields: Section,
    generic_parameters: Section,
    generic_containers: Section,
    nested_types: Section,
    interfaces: Section,
    type_definitions: Section,
    images: Section,
    assemblies: Section,
}

/// Header walk mirroring Il2CppMetadataParser.parse() exactly, including
/// which (offset, size) pairs are skipped per version and which kept
/// sections are range-validated (skipped pairs are not validated; a skip
/// past EOF is caught by the next kept section's truncation check).
fn parse_header(bytes: &[u8]) -> Option<(Version, Sections)> {
    if bytes.len() < 8 {
        return None;
    }
    let word = |off: usize| -> Option<i32> {
        Some(i32::from_le_bytes(
            bytes.get(off..off + 4)?.try_into().ok()?,
        ))
    };
    if word(0)? != 0xFAB1_1BAF_u32 as i32 {
        return None;
    }
    let version_int = word(4)?;
    if !matches!(version_int, 24 | 27 | 28 | 29) {
        return None;
    }
    let mut pos = 8usize;
    let section = |pos: &mut usize| -> Option<Section> {
        if *pos > bytes.len().saturating_sub(8) {
            return None;
        }
        let s = Section {
            offset: word(*pos)?,
            size: word(*pos + 4)?,
        };
        *pos += 8;
        Some(s)
    };
    let string_literal = section(&mut pos)?;
    let string_literal_data = section(&mut pos)?;
    let string = section(&mut pos)?;
    let events = section(&mut pos)?;
    let properties = section(&mut pos)?;
    let methods = section(&mut pos)?;
    let parameter_defaults = section(&mut pos)?;
    let field_defaults = section(&mut pos)?;
    let default_data = section(&mut pos)?;
    let field_marshaled = section(&mut pos)?;
    let parameters = section(&mut pos)?;
    let fields = section(&mut pos)?;
    let generic_parameters = section(&mut pos)?;
    let generic_constraints = section(&mut pos)?;
    let generic_containers = section(&mut pos)?;
    let nested_types = section(&mut pos)?;
    let interfaces = section(&mut pos)?;
    let vtable = section(&mut pos)?;
    let interface_offsets = section(&mut pos)?;
    let type_definitions = section(&mut pos)?;
    if version_int == 24 {
        pos += 16; // rgctxEntries + rgctx (offset/count pairs)
    }
    let images = section(&mut pos)?;
    let assemblies = section(&mut pos)?;
    if version_int == 24 {
        pos += 16; // metadataUsageLists + metadataUsagePairs
    }
    let field_refs = section(&mut pos)?;
    let referenced_assemblies = section(&mut pos)?;
    if version_int == 24 || version_int == 27 {
        pos += 16; // attributesInfo + attributeTypes
    }
    if version_int == 29 {
        pos += 16; // attributeData + attributeDataRange
    }
    let unresolved_types = section(&mut pos)?;
    let unresolved_ranges = section(&mut pos)?;
    let windows_runtime_names = section(&mut pos)?;
    if version_int >= 27 {
        pos += 8; // windowsRuntimeStrings
    }
    let exported_types = section(&mut pos)?;

    // Every kept section is range-validated, even ones the dump never reads.
    for s in [
        string_literal,
        string_literal_data,
        string,
        events,
        properties,
        methods,
        parameter_defaults,
        field_defaults,
        default_data,
        field_marshaled,
        parameters,
        fields,
        generic_parameters,
        generic_constraints,
        generic_containers,
        nested_types,
        interfaces,
        vtable,
        interface_offsets,
        type_definitions,
        images,
        assemblies,
        field_refs,
        referenced_assemblies,
        unresolved_types,
        unresolved_ranges,
        windows_runtime_names,
        exported_types,
    ] {
        if s.offset < 0 || s.size < 0 || s.offset as i64 + s.size as i64 > bytes.len() as i64 {
            return None;
        }
    }
    let version = match version_int {
        24 => Version::V24,
        27 => Version::V27,
        28 => Version::V28,
        _ => Version::V29,
    };
    Some((
        version,
        Sections {
            string_literal,
            string,
            events,
            properties,
            methods,
            parameter_defaults,
            field_defaults,
            default_data,
            parameters,
            fields,
            generic_parameters,
            generic_containers,
            nested_types,
            interfaces,
            type_definitions,
            images,
            assemblies,
        },
    ))
}

fn parse(bytes: &[u8]) -> Option<Parser<'_>> {
    let (mut version, sec) = parse_header(bytes)?;
    let word = |off: usize| -> Option<i32> {
        Some(i32::from_le_bytes(
            bytes.get(off..off + 4)?.try_into().ok()?,
        ))
    };

    // v24.1 detection, exactly like Kotlin/Il2CppDumper: guess the image
    // count with the 32-byte v24 record; any token != 1 means 24.1 layout.
    if version == Version::V24 {
        let guess = (sec.images.size as usize) / 32;
        if guess > MAX_ROWS {
            return None;
        }
        for i in 0..guess {
            let token = word(sec.images.offset as usize + i * 32 + 28)?;
            if token != 1 {
                version = Version::V24_1;
                break;
            }
        }
    }

    let mut p = Parser {
        bytes,
        version,
        string_offset: sec.string.offset,
        string_size: sec.string.size,
        default_value_data_offset: sec.default_data.offset,
        images: Vec::new(),
        assemblies: Vec::new(),
        type_defs: Vec::new(),
        method_defs: Vec::new(),
        field_defs: Vec::new(),
        parameter_defs: Vec::new(),
        property_defs: Vec::new(),
        event_defs: Vec::new(),
        generic_containers: Vec::new(),
        generic_parameters: Vec::new(),
        interface_indices: Vec::new(),
        field_defaults: HashMap::new(),
        string_literal_count: 0,
        byval_to_def: HashMap::new(),
        string_cache: HashMap::new(),
        qualified_cache: HashMap::new(),
        work: 0,
    };

    // Table reads in Kotlin's order. Offsets below are the same field
    // offsets il2cpp.rs encodes; each row is inside its validated section.
    let img_stride = version.image_stride();
    let image_count = p.check_count(sec.images.size, img_stride)?;
    for i in 0..image_count {
        let q = sec.images.offset as usize + i * img_stride;
        p.images.push((
            p.i32_at(q)?,
            p.i32_at(q + 4)?,
            p.i32_at(q + 8)?,
            p.i32_at(q + 12)?,
        ));
    }
    let asm_stride = version.assembly_stride();
    let assembly_count = p.check_count(sec.assemblies.size, asm_stride)?;
    for i in 0..assembly_count {
        p.assemblies
            .push(p.i32_at(sec.assemblies.offset as usize + i * asm_stride + 16)?);
    }
    let type_stride = version.type_stride();
    let type_count = p.check_count(sec.type_definitions.size, type_stride)?;
    let custom = if version.is24() { 4 } else { 0 };
    let byref = if version.legacy() { 4 } else { 0 };
    let rgctx = if version.legacy() { 8 } else { 0 };
    let d = custom + byref;
    let t = d + rgctx;
    for i in 0..type_count {
        let q = sec.type_definitions.offset as usize + i * type_stride;
        p.type_defs.push(TypeDef {
            name_index: p.i32_at(q)?,
            namespace_index: p.i32_at(q + 4)?,
            byval_type_index: p.i32_at(q + 8 + custom)?,
            declaring_type_index: p.i32_at(q + 12 + d)?,
            parent_index: p.i32_at(q + 16 + d)?,
            element_type_index: p.i32_at(q + 20 + d)?,
            generic_container_index: p.i32_at(q + 24 + t)?,
            flags: p.i32_at(q + 28 + t)?,
            field_start: p.i32_at(q + 32 + t)?,
            method_start: p.i32_at(q + 36 + t)?,
            event_start: p.i32_at(q + 40 + t)?,
            property_start: p.i32_at(q + 44 + t)?,
            interfaces_start: p.i32_at(q + 52 + t)?,
            method_count: p.u16_at(q + 64 + t)?,
            property_count: p.u16_at(q + 66 + t)?,
            field_count: p.u16_at(q + 68 + t)?,
            event_count: p.u16_at(q + 70 + t)?,
            interfaces_count: p.u16_at(q + 76 + t)?,
            bitfield: p.i32_at(q + 80 + t)?,
        });
    }
    let method_stride = version.method_stride();
    let method_count = p.check_count(sec.methods.size, method_stride)?;
    let flags_at = match version {
        Version::V24 => 48,
        Version::V24_1 => 44,
        _ => 24,
    };
    for i in 0..method_count {
        let q = sec.methods.offset as usize + i * method_stride;
        p.method_defs.push(MethodDef {
            name_index: p.i32_at(q)?,
            return_type: p.i32_at(q + 8)?,
            parameter_start: p.i32_at(q + 12)?,
            flags: p.u16_at(q + flags_at)?,
            parameter_count: p.u16_at(q + flags_at + 6)?,
        });
    }
    let param_stride = version.parameter_stride();
    let param_count = p.check_count(sec.parameters.size, param_stride)?;
    for i in 0..param_count {
        let q = sec.parameters.offset as usize + i * param_stride;
        let type_at = if version.is24() { 12 } else { 8 };
        p.parameter_defs
            .push((p.i32_at(q)?, p.i32_at(q + type_at)?));
    }
    let field_stride = version.field_stride();
    let field_count = p.check_count(sec.fields.size, field_stride)?;
    for i in 0..field_count {
        let q = sec.fields.offset as usize + i * field_stride;
        p.field_defs.push((p.i32_at(q)?, p.i32_at(q + 4)?));
    }
    let prop_stride = version.property_stride();
    let prop_count = p.check_count(sec.properties.size, prop_stride)?;
    for i in 0..prop_count {
        let q = sec.properties.offset as usize + i * prop_stride;
        p.property_defs
            .push((p.i32_at(q)?, p.i32_at(q + 4)?, p.i32_at(q + 8)?));
    }
    let event_stride = version.event_stride();
    let event_count = p.check_count(sec.events.size, event_stride)?;
    for i in 0..event_count {
        let q = sec.events.offset as usize + i * event_stride;
        p.event_defs.push((p.i32_at(q)?, p.i32_at(q + 4)?));
    }
    let container_count = p.check_count(sec.generic_containers.size, 16)?;
    for i in 0..container_count {
        let q = sec.generic_containers.offset as usize + i * 16;
        p.generic_containers
            .push((p.i32_at(q + 4)?, p.i32_at(q + 12)?));
    }
    let gparam_count = p.check_count(sec.generic_parameters.size, 16)?;
    for i in 0..gparam_count {
        p.generic_parameters
            .push(p.i32_at(sec.generic_parameters.offset as usize + i * 16 + 4)?);
    }
    p.string_literal_count = p.check_count(sec.string_literal.size, 8)?;
    let field_default_count = p.check_count(sec.field_defaults.size, 12)?;
    for i in 0..field_default_count {
        let q = sec.field_defaults.offset as usize + i * 12;
        // associateBy: a later row for the same field overwrites.
        p.field_defaults.insert(p.i32_at(q)?, p.i32_at(q + 8)?);
    }
    // Parameter defaults are parsed by Kotlin for validation only.
    p.check_count(sec.parameter_defaults.size, 12)?;

    // Index arrays: size/4 truncation, like Kotlin readIntArray. Nested
    // types are read (and range-checked) by Kotlin but never rendered.
    for s in [sec.interfaces, sec.nested_types] {
        if (s.size as usize) / 4 > MAX_INDEX_ARRAY {
            return None;
        }
    }
    let iface_count = (sec.interfaces.size as usize) / 4;
    for i in 0..iface_count {
        p.interface_indices
            .push(p.i32_at(sec.interfaces.offset as usize + i * 4)?);
    }

    for (idx, def) in p.type_defs.iter().enumerate() {
        p.byval_to_def.entry(def.byval_type_index).or_insert(idx);
    }
    Some(p)
}

impl Parser<'_> {
    fn render_type(&mut self, type_idx: usize, out: &mut Writer) -> Option<()> {
        let (flags, bitfield, parent_index, namespace_index) = {
            let def = &self.type_defs[type_idx];
            (
                def.flags,
                def.bitfield,
                def.parent_index,
                def.namespace_index,
            )
        };
        let is_value_type = bitfield & 0x1 != 0;
        let is_enum = (bitfield >> 1) & 0x1 != 0;
        let is_interface = flags & 0x20 != 0;
        let kind = if is_enum {
            "enum"
        } else if is_interface {
            "interface"
        } else if is_value_type {
            "struct"
        } else {
            "class"
        };
        let namespace = self.string_at(namespace_index)?;
        let qualified = self.qualified_name(type_idx)?;
        // simpleName = qualifiedName.removePrefix(namespace + ".") (or "").
        let simple: U16s = if namespace.is_empty() {
            qualified.clone()
        } else {
            let mut prefix: Vec<u16> = namespace.to_vec();
            prefix.push(b'.' as u16);
            if qualified.starts_with(&prefix) {
                qualified[prefix.len()..].into()
            } else {
                qualified.clone()
            }
        };
        let parent = if parent_index >= 0 {
            Some(self.type_name(parent_index)?)
        } else {
            None
        };
        let (istart, icount) = {
            let def = &self.type_defs[type_idx];
            (def.interfaces_start, def.interfaces_count)
        };
        let iface_rows = self.member_range(istart, icount, self.interface_indices.len())?;
        let mut bases: Vec<U16s> = Vec::new();
        if let Some(parent) = parent {
            bases.push(parent);
        }
        for k in iface_rows {
            let ti = self.interface_indices[k];
            bases.push(self.type_name(ti)?);
        }

        let bases_units: usize = bases.iter().map(|b| b.len() + 2).sum();
        if bases_units + simple.len() > MAX_OUTPUT / 2 {
            return None;
        }
        let mut header: Vec<u16> = Vec::new();
        let access = Self::access_name(flags);
        if !access.is_empty() {
            header.extend(access.encode_utf16());
            header.push(b' ' as u16);
        }
        if flags & 0x80 != 0 && kind != "interface" {
            header.extend("abstract ".encode_utf16());
        }
        if flags & 0x100 != 0 && kind != "struct" {
            header.extend("sealed ".encode_utf16());
        }
        header.extend(kind.encode_utf16());
        header.push(b' ' as u16);
        header.extend_from_slice(&simple);
        if !bases.is_empty() {
            header.extend(" : ".encode_utf16());
            for (i, base) in bases.iter().enumerate() {
                if i > 0 {
                    header.extend(", ".encode_utf16());
                }
                header.extend_from_slice(base);
            }
        }
        if !out.push_str(&format!("  // Type {type_idx}")) || !out.blank() {
            return None;
        }
        if !out.push_str("  ") || !out.push(&header) || !out.push_str(" {") || !out.blank() {
            return None;
        }

        let (fstart, fcount) = (
            self.type_defs[type_idx].field_start,
            self.type_defs[type_idx].field_count,
        );
        for k in self.member_range(fstart, fcount, self.field_defs.len())? {
            let (name_index, type_index) = self.field_defs[k];
            let ty = self.type_name(type_index)?;
            let name = self.string_at(name_index)?;
            let default = self.default_value(k, type_index)?;
            if !out.push_str("    ") || !out.push(&ty) || !out.push_str(" ") || !out.push(&name) {
                return None;
            }
            if let Some(d) = default {
                if !out.push_str(" = ") || !out.push(&d) {
                    return None;
                }
            }
            if !out.push_str(";") || !out.blank() {
                return None;
            }
        }
        let (pstart, pcount) = (
            self.type_defs[type_idx].property_start,
            self.type_defs[type_idx].property_count,
        );
        for k in self.member_range(pstart, pcount, self.property_defs.len())? {
            let (name_index, get, set) = self.property_defs[k];
            let ty = if get >= 0 && (get as usize) < self.method_defs.len() {
                let rt = self.method_defs[get as usize].return_type;
                self.type_name(rt)?
            } else if set >= 0 && (set as usize) < self.method_defs.len() {
                let (pstart2, pcount2) = {
                    let m = &self.method_defs[set as usize];
                    (m.parameter_start, m.parameter_count)
                };
                if pcount2 > 0 && pstart2 >= 0 && (pstart2 as usize) < self.parameter_defs.len() {
                    let ti = self.parameter_defs[pstart2 as usize].1;
                    self.type_name(ti)?
                } else {
                    u16s("?")
                }
            } else {
                u16s("?")
            };
            let name = self.string_at(name_index)?;
            let accessors = match (
                get >= 0 && (get as usize) < self.method_defs.len(),
                set >= 0 && (set as usize) < self.method_defs.len(),
            ) {
                (true, true) => "get; set;",
                (true, false) => "get;",
                (false, true) => "set;",
                (false, false) => "",
            };
            if !out.push_str("    ")
                || !out.push(&ty)
                || !out.push_str(" ")
                || !out.push(&name)
                || !out.push_str(" { ")
                || !out.push_str(accessors)
                || !out.push_str(" }")
                || !out.blank()
            {
                return None;
            }
        }
        let (estart, ecount) = (
            self.type_defs[type_idx].event_start,
            self.type_defs[type_idx].event_count,
        );
        for k in self.member_range(estart, ecount, self.event_defs.len())? {
            let (name_index, type_index) = self.event_defs[k];
            let ty = self.type_name(type_index)?;
            let name = self.string_at(name_index)?;
            if !out.push_str("    event ")
                || !out.push(&ty)
                || !out.push_str(" ")
                || !out.push(&name)
                || !out.push_str(";")
                || !out.blank()
            {
                return None;
            }
        }
        let (mstart, mcount) = (
            self.type_defs[type_idx].method_start,
            self.type_defs[type_idx].method_count,
        );
        for k in self.member_range(mstart, mcount, self.method_defs.len())? {
            let (name_index, return_type, param_start, mflags, param_count) = {
                let m = &self.method_defs[k];
                (
                    m.name_index,
                    m.return_type,
                    m.parameter_start,
                    m.flags,
                    m.parameter_count,
                )
            };
            let mut mods = String::new();
            let maccess = Self::access_name(mflags);
            if !maccess.is_empty() {
                mods.push_str(maccess);
                mods.push(' ');
            }
            if mflags & 0x10 != 0 {
                mods.push_str("static ");
            }
            if mflags & 0x400 != 0 {
                mods.push_str("abstract ");
            } else if mflags & 0x40 != 0 {
                mods.push_str("virtual ");
            }
            let ret = self.type_name(return_type)?;
            let name = self.string_at(name_index)?;
            if !out.push_str("    ")
                || !out.push_str(&mods)
                || !out.push(&ret)
                || !out.push_str(" ")
                || !out.push(&name)
                || !out.push_str("(")
            {
                return None;
            }
            let params = self.member_range(param_start, param_count, self.parameter_defs.len())?;
            for (i, pk) in params.iter().enumerate() {
                let (pname_index, ptype_index) = self.parameter_defs[*pk];
                let pty = self.type_name(ptype_index)?;
                let pname = self.string_at(pname_index)?;
                if i > 0 && !out.push_str(", ") {
                    return None;
                }
                if !out.push(&pty) || !out.push_str(" ") || !out.push(&pname) {
                    return None;
                }
            }
            if !out.push_str(");") || !out.blank() {
                return None;
            }
        }
        if !out.push_str("  }") || !out.blank() {
            return None;
        }
        Some(())
    }

    fn render(&mut self, apk_name: &[u16]) -> Option<Vec<u16>> {
        let mut out = Writer::new((MAX_OUTPUT - 28) / 2);
        let header = format!("// IL2CPP metadata dump \u{2014} Solina Files\n// APK: ");
        if !out.push_str(&header) || !out.push(apk_name) || !out.blank() {
            return None;
        }
        let counts = format!(
            "// Metadata version: {}\n// Images: {}, Types: {}, Methods: {}, Fields: {}, String literals: {}\n// Note: type names come from global-metadata.dat only. Generic\n// instantiations and array/pointer types show as type#N; method\n// addresses and field access modifiers need libil2cpp.so.\n\n",
            self.version.label(),
            self.images.len(),
            self.type_defs.len(),
            self.method_defs.len(),
            self.field_defs.len(),
            self.string_literal_count,
        );
        if !out.push_str(&counts) {
            return None;
        }
        let total_types = self.type_defs.len() as i64;
        for image_index in 0..self.images.len() {
            let (name_index, assembly_index, type_start, type_count) = self.images[image_index];
            let name = self.string_at(name_index)?;
            let assembly =
                if assembly_index >= 0 && (assembly_index as usize) < self.assemblies.len() {
                    let ai = self.assemblies[assembly_index as usize];
                    self.string_at(ai)?
                } else {
                    u16s("")
                };
            // Kotlin range coercion: both ends clamped into [0, total].
            let lo = (type_start as i64).clamp(0, total_types);
            let hi = (type_start as i64 + type_count as i64).clamp(0, total_types);
            let shown = if hi > lo { hi - lo } else { 0 };
            if !out.push_str(&format!("// ===== Image {image_index}: "))
                || !out.push(&name)
                || !out.push_str(" (")
                || !out.push(&assembly)
                || !out.push_str(&format!(") \u{2014} {shown} types ====="))
                || !out.blank()
                || !out.blank()
            {
                return None;
            }
            // Namespace grouping state machine, quirks included: the
            // initial "" means a leading global-namespace type opens no
            // block, and a trailing <global> block is never closed.
            let mut current_namespace: U16s = u16s("");
            let mut idx = lo;
            while idx < hi {
                self.tick(1)?;
                let ns_index = self.type_defs[idx as usize].namespace_index;
                let ns = self.string_at(ns_index)?;
                if ns != current_namespace {
                    if !current_namespace.is_empty() {
                        if !out.push_str("} // namespace ")
                            || !out.push(&current_namespace)
                            || !out.blank()
                        {
                            return None;
                        }
                    }
                    if !out.blank() || !out.push_str("namespace ") {
                        return None;
                    }
                    if ns.is_empty() {
                        if !out.push_str("<global>") {
                            return None;
                        }
                    } else if !out.push(&ns) {
                        return None;
                    }
                    if !out.push_str(" {") || !out.blank() {
                        return None;
                    }
                    current_namespace = ns;
                }
                self.render_type(idx as usize, &mut out)?;
                if !out.blank() {
                    return None;
                }
                idx += 1;
            }
            if !current_namespace.is_empty() {
                if !out.push_str("} // namespace ") || !out.push(&current_namespace) || !out.blank()
                {
                    return None;
                }
            }
            if !out.blank() {
                return None;
            }
        }
        Some(out.buf)
    }
}

/// Parse `metadata` and render the dump for `apk_name` (UTF-16 code units,
/// as in a Java/Kotlin String). Returns the packet described at the top of
/// this file, or `None` to fall back to the Kotlin path.
pub fn dump(metadata: &[u8], apk_name: &[u16]) -> Option<Vec<u8>> {
    if metadata.len() > MAX_METADATA || apk_name.len() > MAX_APK_NAME {
        return None;
    }
    let mut parser = parse(metadata)?;
    let text = parser.render(apk_name)?;
    let mut packet = Vec::with_capacity(28 + text.len() * 2);
    for value in [
        parser.version.code(),
        parser.images.len() as u32,
        parser.type_defs.len() as u32,
        parser.method_defs.len() as u32,
        parser.field_defs.len() as u32,
        parser.string_literal_count as u32,
        text.len() as u32,
    ] {
        packet.extend_from_slice(&value.to_le_bytes());
    }
    for unit in &text {
        packet.extend_from_slice(&unit.to_le_bytes());
    }
    if packet.len() > MAX_OUTPUT {
        return None;
    }
    Some(packet)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::HashMap as Map;

    #[derive(Clone, Default)]
    struct TType {
        name: i32,
        ns: i32,
        byval: i32,
        declaring: i32,
        parent: i32,
        element: i32,
        container: i32,
        flags: i32,
        field_start: i32,
        method_start: i32,
        event_start: i32,
        property_start: i32,
        interfaces_start: i32,
        method_count: u16,
        property_count: u16,
        field_count: u16,
        event_count: u16,
        interfaces_count: u16,
        bitfield: i32,
    }
    #[derive(Clone, Default)]
    struct TMethod {
        name: i32,
        ret: i32,
        param_start: i32,
        flags: u16,
        param_count: u16,
    }

    struct Fx {
        code: i32, // 240, 241, 27, 28, 29
        strings: Vec<u8>,
        interned: Map<String, i32>,
        images: Vec<(i32, i32, i32, i32, i32)>, // name, assembly, start, count, token
        assemblies: Vec<i32>,
        types: Vec<TType>,
        methods: Vec<TMethod>,
        params: Vec<(i32, i32)>,
        fields: Vec<(i32, i32)>,
        props: Vec<(i32, i32, i32)>,
        events: Vec<(i32, i32)>,
        containers: Vec<(i32, i32)>,
        gparams: Vec<i32>,
        interfaces: Vec<i32>,
        nested: Vec<i32>,
        field_defaults: Vec<(i32, i32, i32)>,
        param_defaults: Vec<(i32, i32, i32)>,
        default_data: Vec<u8>,
        string_literals: usize,
    }

    impl Fx {
        fn new(code: i32) -> Self {
            Fx {
                code,
                strings: vec![0],
                interned: Map::new(),
                images: vec![],
                assemblies: vec![],
                types: vec![],
                methods: vec![],
                params: vec![],
                fields: vec![],
                props: vec![],
                events: vec![],
                containers: vec![],
                gparams: vec![],
                interfaces: vec![],
                nested: vec![],
                field_defaults: vec![],
                param_defaults: vec![],
                default_data: vec![],
                string_literals: 0,
            }
        }
        fn version(&self) -> Version {
            match self.code {
                240 => Version::V24,
                241 => Version::V24_1,
                27 => Version::V27,
                28 => Version::V28,
                _ => Version::V29,
            }
        }
        fn s(&mut self, text: &str) -> i32 {
            if let Some(&i) = self.interned.get(text) {
                return i;
            }
            let at = self.strings.len() as i32;
            self.strings.extend_from_slice(text.as_bytes());
            self.strings.push(0);
            self.interned.insert(text.to_string(), at);
            at
        }
        fn add_type(&mut self, name: &str, ns: &str) -> usize {
            let (name, ns) = (self.s(name), self.s(ns));
            let idx = self.types.len();
            self.types.push(TType {
                name,
                ns,
                byval: 1000 + idx as i32,
                declaring: -1,
                parent: -1,
                element: -1,
                container: -1,
                flags: 6,
                ..Default::default()
            });
            idx
        }
        fn byval(&self, idx: usize) -> i32 {
            self.types[idx].byval
        }
        fn add_image(&mut self, name: &str, assembly: &str, start: i32, count: i32) {
            let (name, assembly) = (self.s(name), self.s(assembly));
            self.assemblies.push(assembly);
            let token = if self.code == 241 { 0x02000001 } else { 1 };
            self.images.push((
                name,
                (self.assemblies.len() - 1) as i32,
                start,
                count,
                token,
            ));
        }
        fn default_bytes(&mut self, bytes: &[u8]) -> i32 {
            let at = self.default_data.len() as i32;
            self.default_data.extend_from_slice(bytes);
            at
        }

        fn assemble(&self) -> Vec<u8> {
            let v = self.version();
            let w = |buf: &mut Vec<u8>, at: usize, value: i32| {
                buf[at..at + 4].copy_from_slice(&value.to_le_bytes());
            };
            let h = |buf: &mut Vec<u8>, at: usize, value: u16| {
                buf[at..at + 2].copy_from_slice(&value.to_le_bytes());
            };
            // Section payloads in Kotlin header order (kept sections only).
            let mut payloads: Vec<Vec<u8>> = vec![Vec::new(); 28];
            payloads[0] = vec![0; self.string_literals * 8];
            payloads[2] = self.strings.clone();
            let mut events = vec![0; self.events.len() * v.event_stride()];
            for (i, &(name, ty)) in self.events.iter().enumerate() {
                let q = i * v.event_stride();
                w(&mut events, q, name);
                w(&mut events, q + 4, ty);
                w(&mut events, q + 8, -1);
                w(&mut events, q + 12, -1);
                w(&mut events, q + 16, -1);
            }
            payloads[3] = events;
            let mut props = vec![0; self.props.len() * v.property_stride()];
            for (i, &(name, get, set)) in self.props.iter().enumerate() {
                let q = i * v.property_stride();
                w(&mut props, q, name);
                w(&mut props, q + 4, get);
                w(&mut props, q + 8, set);
            }
            payloads[4] = props;
            let mut methods = vec![0; self.methods.len() * v.method_stride()];
            let flags_at = match v {
                Version::V24 => 48,
                Version::V24_1 => 44,
                _ => 24,
            };
            for (i, m) in self.methods.iter().enumerate() {
                let q = i * v.method_stride();
                w(&mut methods, q, m.name);
                w(&mut methods, q + 8, m.ret);
                w(&mut methods, q + 12, m.param_start);
                h(&mut methods, q + flags_at, m.flags);
                h(&mut methods, q + flags_at + 6, m.param_count);
            }
            payloads[5] = methods;
            let defaults = |rows: &[(i32, i32, i32)]| {
                let mut buf = vec![0; rows.len() * 12];
                for (i, &(a, b, c)) in rows.iter().enumerate() {
                    w(&mut buf, i * 12, a);
                    w(&mut buf, i * 12 + 4, b);
                    w(&mut buf, i * 12 + 8, c);
                }
                buf
            };
            payloads[6] = defaults(&self.param_defaults);
            payloads[7] = defaults(&self.field_defaults);
            payloads[8] = self.default_data.clone();
            let mut params = vec![0; self.params.len() * v.parameter_stride()];
            for (i, &(name, ty)) in self.params.iter().enumerate() {
                let q = i * v.parameter_stride();
                w(&mut params, q, name);
                w(&mut params, q + if v.is24() { 12 } else { 8 }, ty);
            }
            payloads[10] = params;
            let mut fields = vec![0; self.fields.len() * v.field_stride()];
            for (i, &(name, ty)) in self.fields.iter().enumerate() {
                let q = i * v.field_stride();
                w(&mut fields, q, name);
                w(&mut fields, q + 4, ty);
            }
            payloads[11] = fields;
            let mut gparams = vec![0; self.gparams.len() * 16];
            for (i, &name) in self.gparams.iter().enumerate() {
                w(&mut gparams, i * 16 + 4, name);
            }
            payloads[12] = gparams;
            let mut containers = vec![0; self.containers.len() * 16];
            for (i, &(argc, start)) in self.containers.iter().enumerate() {
                w(&mut containers, i * 16 + 4, argc);
                w(&mut containers, i * 16 + 12, start);
            }
            payloads[14] = containers;
            payloads[15] = self.nested.iter().flat_map(|n| n.to_le_bytes()).collect();
            payloads[16] = self
                .interfaces
                .iter()
                .flat_map(|n| n.to_le_bytes())
                .collect();
            let custom = if v.is24() { 4 } else { 0 };
            let d = custom + if v.legacy() { 4 } else { 0 };
            let t = d + if v.legacy() { 8 } else { 0 };
            let mut types = vec![0; self.types.len() * v.type_stride()];
            for (i, ty) in self.types.iter().enumerate() {
                let q = i * v.type_stride();
                w(&mut types, q, ty.name);
                w(&mut types, q + 4, ty.ns);
                w(&mut types, q + 8 + custom, ty.byval);
                w(&mut types, q + 12 + d, ty.declaring);
                w(&mut types, q + 16 + d, ty.parent);
                w(&mut types, q + 20 + d, ty.element);
                w(&mut types, q + 24 + t, ty.container);
                w(&mut types, q + 28 + t, ty.flags);
                w(&mut types, q + 32 + t, ty.field_start);
                w(&mut types, q + 36 + t, ty.method_start);
                w(&mut types, q + 40 + t, ty.event_start);
                w(&mut types, q + 44 + t, ty.property_start);
                w(&mut types, q + 52 + t, ty.interfaces_start);
                h(&mut types, q + 64 + t, ty.method_count);
                h(&mut types, q + 66 + t, ty.property_count);
                h(&mut types, q + 68 + t, ty.field_count);
                h(&mut types, q + 70 + t, ty.event_count);
                h(&mut types, q + 76 + t, ty.interfaces_count);
                w(&mut types, q + 80 + t, ty.bitfield);
            }
            payloads[19] = types;
            let mut images = vec![0; self.images.len() * v.image_stride()];
            for (i, &(name, assembly, start, count, token)) in self.images.iter().enumerate() {
                let q = i * v.image_stride();
                w(&mut images, q, name);
                w(&mut images, q + 4, assembly);
                w(&mut images, q + 8, start);
                w(&mut images, q + 12, count);
                w(&mut images, q + 28, token);
            }
            payloads[20] = images;
            let mut assemblies = vec![0; self.assemblies.len() * v.assembly_stride()];
            for (i, &name) in self.assemblies.iter().enumerate() {
                w(&mut assemblies, i * v.assembly_stride() + 16, name);
            }
            payloads[21] = assemblies;

            // Header pair sequence with version skips (None = skipped pair).
            let vint = if v.legacy() { 24 } else { self.code };
            let mut pairs: Vec<Option<usize>> = (0..20).map(Some).collect();
            if vint == 24 {
                pairs.extend([None, None]);
            }
            pairs.extend([Some(20), Some(21)]);
            if vint == 24 {
                pairs.extend([None, None]);
            }
            pairs.extend([Some(22), Some(23)]);
            if vint == 24 || vint == 27 {
                pairs.extend([None, None]);
            }
            if vint == 29 {
                pairs.extend([None, None]);
            }
            pairs.extend([Some(24), Some(25), Some(26)]);
            if vint >= 27 {
                pairs.push(None);
            }
            pairs.push(Some(27));

            let header_len = 8 + pairs.len() * 8;
            let mut offsets = vec![0usize; 28];
            let mut cursor = header_len;
            for (i, payload) in payloads.iter().enumerate() {
                offsets[i] = cursor;
                cursor += payload.len();
            }
            let mut out = vec![0u8; cursor];
            out[0..4].copy_from_slice(&0xFAB11BAFu32.to_le_bytes());
            out[4..8].copy_from_slice(&vint.to_le_bytes());
            for (i, pair) in pairs.iter().enumerate() {
                if let Some(sec) = pair {
                    let at = 8 + i * 8;
                    out[at..at + 4].copy_from_slice(&(offsets[*sec] as i32).to_le_bytes());
                    out[at + 4..at + 8]
                        .copy_from_slice(&(payloads[*sec].len() as i32).to_le_bytes());
                }
            }
            for (i, payload) in payloads.iter().enumerate() {
                out[offsets[i]..offsets[i] + payload.len()].copy_from_slice(payload);
            }
            out
        }
    }

    fn packet_units(packet: &[u8]) -> Vec<u16> {
        packet[28..]
            .chunks_exact(2)
            .map(|c| u16::from_le_bytes([c[0], c[1]]))
            .collect()
    }
    fn packet_text(packet: &[u8]) -> String {
        String::from_utf16_lossy(&packet_units(packet))
    }
    fn packet_counts(packet: &[u8]) -> Vec<u32> {
        packet[..28]
            .chunks_exact(4)
            .map(|c| u32::from_le_bytes(c.try_into().unwrap()))
            .collect()
    }
    fn run(fx: &Fx) -> String {
        let packet = dump(
            &fx.assemble(),
            &"game.apk".encode_utf16().collect::<Vec<_>>(),
        )
        .expect("dump should succeed");
        packet_text(&packet)
    }

    /// System primitives + a generic Foo.Bar with members and defaults.
    fn standard(code: i32) -> Fx {
        let mut fx = Fx::new(code);
        let int32 = fx.add_type("Int32", "System");
        let single = fx.add_type("Single", "System");
        let boolean = fx.add_type("Boolean", "System");
        let chr = fx.add_type("Char", "System");
        let object = fx.add_type("Object", "System");
        let bar = fx.add_type("Bar", "Foo");
        let baz = fx.add_type("Baz", "Foo");
        fx.types[baz].bitfield = 0b11; // enum + value type
        fx.types[baz].element = fx.byval(int32);
        let (t, u) = (fx.s("T"), fx.s("U"));
        fx.gparams = vec![t, u];
        fx.containers = vec![(2, 0)];
        fx.types[bar].container = 0;
        fx.types[bar].parent = fx.byval(object);
        fx.interfaces = vec![fx.byval(single)];
        fx.types[bar].interfaces_start = 0;
        fx.types[bar].interfaces_count = 1;
        // Fields of Bar.
        let (x, f, flag, c, color, anything) = (
            fx.s("x"),
            fx.s("f"),
            fx.s("flag"),
            fx.s("c"),
            fx.s("color"),
            fx.s("anything"),
        );
        fx.fields = vec![
            (x, fx.byval(int32)),
            (f, fx.byval(single)),
            (flag, fx.byval(boolean)),
            (c, fx.byval(chr)),
            (color, fx.byval(baz)),
            (anything, fx.byval(object)),
        ];
        fx.types[bar].field_start = 0;
        fx.types[bar].field_count = 6;
        let d0 = fx.default_bytes(&42i32.to_le_bytes());
        let d1 = fx.default_bytes(&1.5f32.to_le_bytes());
        let d2 = fx.default_bytes(&[1]);
        let d3 = fx.default_bytes(&('A' as u16).to_le_bytes());
        let d4 = fx.default_bytes(&3i32.to_le_bytes());
        let d5 = fx.default_bytes(&[0]);
        fx.field_defaults = vec![
            (0, 0, d0),
            (1, 0, d1),
            (2, 0, d2),
            (3, 0, d3),
            (4, 0, d4),
            (5, 0, d5),
        ];
        // Methods / properties / event of Bar.
        let (a, b) = (fx.s("a"), fx.s("b"));
        fx.params = vec![(a, fx.byval(int32)), (b, 9999)];
        let (do_, get_p, set_q) = (fx.s("Do"), fx.s("get_P"), fx.s("set_Q"));
        fx.methods = vec![
            TMethod {
                name: do_,
                ret: fx.byval(int32),
                param_start: 0,
                flags: 6 | 0x10 | 0x40,
                param_count: 2,
            },
            TMethod {
                name: get_p,
                ret: fx.byval(single),
                param_start: 0,
                flags: 6,
                param_count: 0,
            },
            TMethod {
                name: set_q,
                ret: -1,
                param_start: 0,
                flags: 6,
                param_count: 1,
            },
        ];
        fx.types[bar].method_start = 0;
        fx.types[bar].method_count = 3;
        let (p, q, r) = (fx.s("P"), fx.s("Q"), fx.s("R"));
        fx.props = vec![(p, 1, -1), (q, -1, 2), (r, -1, -1)];
        fx.types[bar].property_start = 0;
        fx.types[bar].property_count = 3;
        let e = fx.s("Changed");
        fx.events = vec![(e, fx.byval(int32))];
        fx.types[bar].event_start = 0;
        fx.types[bar].event_count = 1;
        fx.string_literals = 7;
        fx.add_image("Assembly-CSharp.dll", "Assembly-CSharp", 0, 7);
        fx
    }

    #[test]
    fn all_versions_render_same_content() {
        for code in [240, 241, 27, 28, 29] {
            let fx = standard(code);
            let packet = dump(
                &fx.assemble(),
                &"game.apk".encode_utf16().collect::<Vec<_>>(),
            )
            .unwrap_or_else(|| panic!("version {code} failed"));
            let counts = packet_counts(&packet);
            assert_eq!(counts[0], code as u32, "version code {code}");
            assert_eq!(&counts[1..6], &[1, 7, 3, 6, 7], "counts {code}");
            assert_eq!(packet.len(), 28 + 2 * counts[6] as usize);
            let text = packet_text(&packet);
            let label = match code {
                240 => "24",
                241 => "24.1",
                _ => "",
            };
            if !label.is_empty() {
                assert!(
                    text.contains(&format!("// Metadata version: {label}\n")),
                    "{text}"
                );
            }
            assert!(
                text.contains("public class Bar<T, U> : System.Object, System.Single {"),
                "{text}"
            );
            assert!(text.contains("    System.Int32 x = 42;"), "{text}");
            assert!(text.contains("    System.Single f = 1.5;"), "{text}");
            assert!(text.contains("    System.Boolean flag = true;"), "{text}");
            assert!(text.contains("    System.Char c = 'A';"), "{text}");
            assert!(text.contains("    Foo.Baz color = 3;"), "{text}");
            assert!(
                text.contains("    System.Object anything = null;"),
                "{text}"
            );
            assert!(text.contains("    System.Single P { get; }"), "{text}");
            assert!(text.contains("    System.Int32 Q { set; }"), "{text}");
            assert!(text.contains("    ? R {  }"), "{text}");
            assert!(text.contains("    event System.Int32 Changed;"), "{text}");
            assert!(
                text.contains(
                    "    public static virtual System.Int32 Do(System.Int32 a, type#9999 b);"
                ),
                "{text}"
            );
            assert!(text.contains("public enum Baz {"), "{text}");
            assert!(text.contains("// ===== Image 0: Assembly-CSharp.dll (Assembly-CSharp) \u{2014} 7 types ====="), "{text}");
            assert!(text.contains("namespace System {"), "{text}");
            assert!(text.contains("} // namespace System\n"), "{text}");
            assert!(text.ends_with("} // namespace Foo\n\n"), "{text:?}");
        }
    }

    #[test]
    fn exact_small_render() {
        let mut fx = Fx::new(29);
        fx.add_type("Solo", "");
        fx.add_image("a.dll", "a", 0, 1);
        let text = run(&fx);
        let expected = "// IL2CPP metadata dump \u{2014} Solina Files\n\
            // APK: game.apk\n\
            // Metadata version: 29\n\
            // Images: 1, Types: 1, Methods: 0, Fields: 0, String literals: 0\n\
            // Note: type names come from global-metadata.dat only. Generic\n\
            // instantiations and array/pointer types show as type#N; method\n\
            // addresses and field access modifiers need libil2cpp.so.\n\
            \n\
            // ===== Image 0: a.dll (a) \u{2014} 1 types =====\n\
            \n\
            \x20\x20// Type 0\n\
            \x20\x20public class Solo {\n\
            \x20\x20}\n\
            \n\
            \n";
        assert_eq!(text, expected);
    }

    #[test]
    fn namespace_grouping_quirks() {
        // Global -> Foo -> global: first global opens no block, the second
        // opens <global> which is then never closed (Kotlin state machine).
        let mut fx = Fx::new(28);
        fx.add_type("A", "");
        fx.add_type("B", "Foo");
        fx.add_type("C", "");
        fx.add_type("D", "");
        fx.add_image("a.dll", "a", 0, 4);
        let text = run(&fx);
        assert!(
            !text.contains("namespace <global> {\n  // Type 0"),
            "{text}"
        );
        assert!(text.contains("namespace Foo {"), "{text}");
        assert!(
            text.contains("} // namespace Foo\n\nnamespace <global> {"),
            "{text}"
        );
        assert!(!text.contains("} // namespace \n"), "{text}");
        assert!(text.ends_with("\n\n"), "{text:?}");
        assert_eq!(text.matches("namespace <global>").count(), 1);
    }

    #[test]
    fn declaring_chain_and_cycles() {
        let mut fx = Fx::new(27);
        let outer = fx.add_type("Outer", "Foo");
        let inner = fx.add_type("Inner", "Foo");
        let user = fx.add_type("User", "Foo");
        fx.types[inner].declaring = outer as i32;
        // Field typed as Inner shows the full chain; header strips namespace.
        let fld = fx.s("v");
        fx.fields = vec![(fld, fx.byval(inner))];
        fx.types[user].field_count = 1;
        // Self-cycle and two-cycle declaring types terminate.
        let selfish = fx.add_type("Selfish", "Foo");
        fx.types[selfish].declaring = selfish as i32;
        let ping = fx.add_type("Ping", "Foo");
        let pong = fx.add_type("Pong", "Foo");
        fx.types[ping].declaring = pong as i32;
        fx.types[pong].declaring = ping as i32;
        fx.add_image("a.dll", "a", 0, 6);
        let text = run(&fx);
        assert!(text.contains("public class Outer.Inner {"), "{text}");
        assert!(text.contains("    Foo.Outer.Inner v;"), "{text}");
        assert!(text.contains("public class Selfish {"), "{text}");
        assert!(text.contains("public class Pong.Ping {"), "{text}");
        assert!(text.contains("public class Ping.Pong {"), "{text}");
    }

    #[test]
    fn byval_first_wins_and_unknown_types() {
        let mut fx = Fx::new(29);
        let first = fx.add_type("First", "Foo");
        let second = fx.add_type("Second", "Foo");
        fx.types[second].byval = fx.types[first].byval;
        let user = fx.add_type("User", "Foo");
        let (a, b, c) = (fx.s("a"), fx.s("b"), fx.s("c"));
        fx.fields = vec![(a, fx.byval(first)), (b, 4242), (c, -5)];
        fx.types[user].field_count = 3;
        fx.add_image("a.dll", "a", 0, 3);
        let text = run(&fx);
        assert!(text.contains("    Foo.First a;"), "{text}");
        assert!(text.contains("    type#4242 b;"), "{text}");
        assert!(text.contains("    ? c;"), "{text}");
    }

    #[test]
    fn generic_suffix_coercions() {
        let mut fx = Fx::new(29);
        let a = fx.add_type("A", "Foo");
        let b = fx.add_type("B", "Foo");
        let c = fx.add_type("C", "Foo");
        let d = fx.add_type("D", "Foo");
        let (t, u) = (fx.s("T"), fx.s("U"));
        fx.gparams = vec![t, u];
        // Negative start: first clamps to 0, end from unclamped start.
        fx.containers = vec![(3, -1), (0, 0), (5, 1), (-2, 0)];
        fx.types[a].container = 0;
        fx.types[b].container = 1;
        fx.types[c].container = 2;
        fx.types[d].container = 3;
        fx.add_image("a.dll", "a", 0, 4);
        let text = run(&fx);
        assert!(text.contains("public class A<T, U> {"), "{text}");
        assert!(text.contains("public class B {"), "{text}");
        assert!(text.contains("public class C<U> {"), "{text}");
        assert!(text.contains("public class D {"), "{text}");
    }

    #[test]
    fn access_and_kind_matrix() {
        let mut fx = Fx::new(29);
        let names = [
            "",
            "private",
            "private protected",
            "internal",
            "protected",
            "protected internal",
            "public",
            "",
        ];
        for (i, _) in names.iter().enumerate() {
            let idx = fx.add_type(&format!("T{i}"), "Foo");
            fx.types[idx].flags = i as i32;
        }
        let iface = fx.add_type("Iface", "Foo");
        fx.types[iface].flags = 6 | 0x20 | 0x80; // interface + abstract: no "abstract"
        let structure = fx.add_type("Struct", "Foo");
        fx.types[structure].flags = 6 | 0x100; // sealed struct: no "sealed"
        fx.types[structure].bitfield = 0x1;
        let abs = fx.add_type("Abs", "Foo");
        fx.types[abs].flags = 6 | 0x80 | 0x100;
        fx.add_image("a.dll", "a", 0, 11);
        let text = run(&fx);
        assert!(text.contains("  class T0 {"), "{text}");
        assert!(text.contains("  private class T1 {"), "{text}");
        assert!(text.contains("  private protected class T2 {"), "{text}");
        assert!(text.contains("  internal class T3 {"), "{text}");
        assert!(text.contains("  protected internal class T5 {"), "{text}");
        assert!(text.contains("  class T7 {"), "{text}");
        assert!(text.contains("  public interface Iface {"), "{text}");
        assert!(text.contains("  public struct Struct {"), "{text}");
        assert!(
            text.contains("  public abstract sealed class Abs {"),
            "{text}"
        );
    }

    #[test]
    fn member_range_overflow_and_negative_start() {
        let mut fx = Fx::new(29);
        let int32 = fx.add_type("Int32", "System");
        let user = fx.add_type("User", "Foo");
        let (a, b) = (fx.s("a"), fx.s("b"));
        fx.fields = vec![(a, fx.byval(int32)), (b, fx.byval(int32))];
        // start=-1, count=3 -> indices -1,0,1 -> both fields.
        fx.types[user].field_start = -1;
        fx.types[user].field_count = 3;
        // method_start near i32::MAX wraps the end negative -> no methods.
        fx.types[user].method_start = i32::MAX;
        fx.types[user].method_count = 2;
        let m = fx.s("M");
        fx.methods = vec![TMethod {
            name: m,
            ret: fx.byval(int32),
            param_start: 0,
            flags: 6,
            param_count: 0,
        }];
        fx.add_image("a.dll", "a", 0, 2);
        let text = run(&fx);
        assert!(text.contains("    System.Int32 a;"), "{text}");
        assert!(text.contains("    System.Int32 b;"), "{text}");
        assert!(!text.contains(" M("), "{text}");
    }

    #[test]
    fn image_range_coercion() {
        let mut fx = Fx::new(29);
        fx.add_type("A", "Foo");
        fx.add_type("B", "Foo");
        fx.add_image("a.dll", "a", -1, 2); // lo=0, hi=1 -> only A
        fx.add_image("b.dll", "b", 5, -3); // lo=2, hi=2 -> none
        fx.add_image("c.dll", "c", 1, i32::MAX); // hi clamps to 2 -> B
        let text = run(&fx);
        assert!(
            text.contains("Image 0: a.dll (a) \u{2014} 1 types"),
            "{text}"
        );
        assert!(
            text.contains("Image 1: b.dll (b) \u{2014} 0 types"),
            "{text}"
        );
        assert!(
            text.contains("Image 2: c.dll (c) \u{2014} 1 types"),
            "{text}"
        );
        assert_eq!(text.matches("// Type ").count(), 2, "{text}");
    }

    #[test]
    fn default_value_matrix() {
        let mut fx = Fx::new(29);
        let kinds = [
            "SByte", "Byte", "Int16", "UInt16", "Int32", "UInt32", "Int64", "UInt64", "Single",
            "Double", "Boolean", "Char", "String",
        ];
        let mut type_ids = vec![];
        for k in kinds {
            type_ids.push(fx.add_type(k, "System"));
        }
        let user = fx.add_type("User", "Foo");
        let values: Vec<Vec<u8>> = vec![
            (-5i8).to_le_bytes().to_vec(),
            vec![250],
            (-1234i16).to_le_bytes().to_vec(),
            65000u16.to_le_bytes().to_vec(),
            (-42i32).to_le_bytes().to_vec(),
            4000000000u32.to_le_bytes().to_vec(),
            (-9i64).to_le_bytes().to_vec(),
            18000000000000000000u64.to_le_bytes().to_vec(),
            0.1f32.to_le_bytes().to_vec(),
            0.1f64.to_le_bytes().to_vec(),
            vec![0],
            0xD800u16.to_le_bytes().to_vec(),
            vec![1, 2, 3],
        ];
        for (i, (&tid, bytes)) in type_ids.iter().zip(values.iter()).enumerate() {
            let name = fx.s(&format!("f{i}"));
            fx.fields.push((name, fx.byval(tid)));
            let at = fx.default_bytes(bytes);
            fx.field_defaults.push((i as i32, 0, at));
        }
        fx.types[user].field_count = kinds.len() as u16;
        fx.add_image("a.dll", "a", 0, (kinds.len() + 1) as i32);
        let packet = dump(&fx.assemble(), &[]).unwrap();
        let text = packet_text(&packet);
        for expected in [
            "System.SByte f0 = -5;",
            "System.Byte f1 = 250;",
            "System.Int16 f2 = -1234;",
            "System.UInt16 f3 = 65000;",
            "System.Int32 f4 = -42;",
            "System.UInt32 f5 = 4000000000;",
            "System.Int64 f6 = -9;",
            "System.UInt64 f7 = 18000000000000000000;",
            "System.Single f8 = 0.1;",
            "System.Double f9 = 0.1;",
            "System.Boolean f10 = false;",
            "System.String f12;",
        ] {
            assert!(text.contains(expected), "missing {expected}\n{text}");
        }
        assert!(!text.contains("f12 ="), "{text}");
        // Lone-surrogate char default survives as a code unit.
        let units = packet_units(&packet);
        let pos = units
            .windows(3)
            .position(|w| w == [b'\'' as u16, 0xD800, b'\'' as u16]);
        assert!(pos.is_some(), "lone surrogate char missing");
    }

    #[test]
    fn default_value_edges() {
        let mut fx = Fx::new(29);
        let int32 = fx.add_type("Int32", "System");
        let user = fx.add_type("User", "Foo");
        let (a, b, c) = (fx.s("a"), fx.s("b"), fx.s("c"));
        fx.fields = vec![
            (a, fx.byval(int32)),
            (b, fx.byval(int32)),
            (c, fx.byval(int32)),
        ];
        fx.types[user].field_count = 3;
        let at = fx.default_bytes(&7i32.to_le_bytes());
        // Duplicate target: last row wins. b: data index out of file.
        // c: data index wraps the offset negative.
        fx.field_defaults = vec![(0, 0, 9999), (0, 0, at), (1, 0, 9999), (2, 0, i32::MAX)];
        fx.add_image("a.dll", "a", 0, 2);
        let text = run(&fx);
        assert!(text.contains("System.Int32 a = 7;"), "{text}");
        assert!(text.contains("System.Int32 b;"), "{text}");
        assert!(text.contains("System.Int32 c;"), "{text}");
    }

    #[test]
    fn java_float_double_formatting() {
        let floats: [(f32, &str); 14] = [
            (0.0, "0.0"),
            (-0.0, "-0.0"),
            (1.0, "1.0"),
            (0.1, "0.1"),
            (1234567.0, "1234567.0"),
            (12345678.0, "1.2345678E7"),
            (0.001, "0.001"),
            (0.0001, "1.0E-4"),
            (9999999.0, "9999999.0"),
            (1.0e7, "1.0E7"),
            (-2.5, "-2.5"),
            (3.4028235e38, "3.4028235E38"),
            (f32::INFINITY, "Infinity"),
            (f32::NAN, "NaN"),
        ];
        for (v, expected) in floats {
            assert_eq!(java_float(v), expected, "float {v}");
        }
        let doubles: [(f64, &str); 12] = [
            (0.0, "0.0"),
            (-0.0, "-0.0"),
            (0.1, "0.1"),
            (1.0 / 3.0, "0.3333333333333333"),
            (123456789.0, "1.23456789E8"),
            (0.001, "0.001"),
            (0.0001, "1.0E-4"),
            (1.0e21, "1.0E21"),
            (1.7976931348623157e308, "1.7976931348623157E308"),
            (2.2250738585072014e-308, "2.2250738585072014E-308"),
            (f64::NEG_INFINITY, "-Infinity"),
            (f64::NAN, "NaN"),
        ];
        for (v, expected) in doubles {
            assert_eq!(java_double(v), expected, "double {v}");
        }
    }

    #[test]
    fn subnormal_default_rejects_to_fallback() {
        let mut fx = Fx::new(29);
        let single = fx.add_type("Single", "System");
        let user = fx.add_type("User", "Foo");
        let name = fx.s("f");
        fx.fields = vec![(name, fx.byval(single))];
        fx.types[user].field_count = 1;
        let at = fx.default_bytes(&1u32.to_le_bytes()); // min subnormal
        fx.field_defaults = vec![(0, 0, at)];
        fx.add_image("a.dll", "a", 0, 2);
        assert!(dump(&fx.assemble(), &[]).is_none());
    }

    #[test]
    fn string_at_edges() {
        let mut fx = Fx::new(29);
        let a = fx.add_type("Alpha", "Foo");
        // Name index into the middle of "Alpha" -> "pha"; namespace OOB -> "".
        fx.types[a].name += 2;
        fx.types[a].ns = 99999;
        let b = fx.add_type("Beta", "Foo");
        fx.types[b].name = -1;
        fx.add_image("a.dll", "a", 0, 2);
        let text = run(&fx);
        assert!(text.contains("public class pha {"), "{text}");
        assert!(text.contains("public class  {"), "{text}");
    }

    #[test]
    fn invalid_utf8_name_rejects_to_fallback() {
        let mut fx = Fx::new(29);
        fx.add_type("Alpha", "Foo");
        fx.add_image("a.dll", "a", 0, 1);
        let mut bytes = fx.assemble();
        // Corrupt the 'A' of Alpha (first occurrence after the header).
        let pos = bytes.windows(5).position(|w| w == b"Alpha").unwrap();
        bytes[pos] = 0xFF;
        assert!(dump(&bytes, &[]).is_none());
    }

    #[test]
    fn malformed_inputs_reject() {
        let fx = standard(29);
        let good = fx.assemble();
        assert!(dump(&good, &[]).is_some());
        assert!(dump(&[], &[]).is_none());
        assert!(dump(&good[..7], &[]).is_none());
        let mut bad_magic = good.clone();
        bad_magic[0] ^= 0xFF;
        assert!(dump(&bad_magic, &[]).is_none());
        for version in [23i32, 26, 30, 31, 39, -1] {
            let mut b = good.clone();
            b[4..8].copy_from_slice(&version.to_le_bytes());
            assert!(dump(&b, &[]).is_none(), "version {version}");
        }
        // Truncated header: keep magic/version, cut inside the pairs.
        assert!(dump(&good[..40], &[]).is_none());
        // First section (string literals) pointed outside the file.
        let mut oob = good.clone();
        oob[8..12].copy_from_slice(&i32::MAX.to_le_bytes());
        assert!(dump(&oob, &[]).is_none());
        // Negative section size.
        let mut neg = good.clone();
        neg[12..16].copy_from_slice(&(-8i32).to_le_bytes());
        assert!(dump(&neg, &[]).is_none());
        // String-literal section size not a multiple of 8.
        let mut odd = good.clone();
        let size = i32::from_le_bytes(odd[12..16].try_into().unwrap());
        odd[12..16].copy_from_slice(&(size + 1).to_le_bytes());
        assert!(dump(&odd, &[]).is_none());
    }

    #[test]
    fn v24_token_one_stays_v24_and_bad_stride_rejects() {
        let mut fx = standard(240);
        assert!(run(&fx).contains("// Metadata version: 24\n"));
        // Flip the image token: now detected as 24.1, but the tables use
        // v24 strides, so a count check must reject rather than mis-parse.
        fx.images[0].4 = 7;
        assert!(dump(&fx.assemble(), &[]).is_none());
    }

    #[test]
    fn caps_reject() {
        let fx = standard(29);
        let good = fx.assemble();
        let huge = vec![0u8; MAX_METADATA + 1];
        assert!(dump(&huge, &[]).is_none());
        assert!(dump(&good, &vec![b'a' as u16; MAX_APK_NAME + 1]).is_none());
        // Writer cap.
        let mut writer = Writer::new(4);
        assert!(writer.push_str("abcd"));
        assert!(!writer.push_str("e"));
        assert_eq!(writer.buf.len(), 4);
    }

    #[test]
    fn row_cap_rejects() {
        let mut fx = Fx::new(29);
        fx.add_type("A", "Foo");
        fx.add_image("a.dll", "a", 0, 1);
        fx.string_literals = MAX_ROWS + 1;
        assert!(dump(&fx.assemble(), &[]).is_none());
    }

    #[test]
    fn apk_name_lone_surrogate_preserved() {
        let fx = standard(29);
        let name: Vec<u16> = vec![b'a' as u16, 0xD83D, b'.' as u16];
        let packet = dump(&fx.assemble(), &name).unwrap();
        let units = packet_units(&packet);
        assert!(units.windows(3).any(|w| w == name.as_slice()));
    }

    #[test]
    fn empty_metadata_tables() {
        let fx = Fx::new(27);
        let packet = dump(&fx.assemble(), &[]).unwrap();
        assert_eq!(&packet_counts(&packet)[1..6], &[0, 0, 0, 0, 0]);
        let text = packet_text(&packet);
        assert!(
            text.contains("// Images: 0, Types: 0, Methods: 0, Fields: 0, String literals: 0\n"),
            "{text}"
        );
        assert!(text.ends_with("need libil2cpp.so.\n\n"), "{text:?}");
    }
}
