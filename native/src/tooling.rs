//! Bounded, read-only processing of editor and specialist-tool data.
//! The JNI packet contains only fixed-width little-endian records and source
//! ranges. No file is opened or changed here; Android retains permissions/I/O.

const MAX_INPUT: usize = 32 * 1024 * 1024;
const MAX_OUTPUT: usize = 64 * 1024 * 1024;
const MAX_ELF_ROWS: usize = 200_000;

fn u32out(out: &mut Vec<u8>, n: u32) {
    out.extend_from_slice(&n.to_le_bytes());
}
fn u64out(out: &mut Vec<u8>, n: u64) {
    out.extend_from_slice(&n.to_le_bytes());
}
fn hex_digit(c: u8) -> Option<u8> {
    match c {
        b'0'..=b'9' => Some(c - b'0'),
        b'a'..=b'f' => Some(c - b'a' + 10),
        b'A'..=b'F' => Some(c - b'A' + 10),
        _ => None,
    }
}

pub fn bytes(op: i32, data: &[u8], a: i32, b: i32) -> Option<Vec<u8>> {
    if data.len() > MAX_INPUT {
        return None;
    }
    match op {
        1 => Some(vec![u8::from(match std::str::from_utf8(data) {
            Ok(_) => true,
            Err(e) => {
                if a != 0
                    && e.error_len().is_some()
                    && data.len().saturating_sub(e.valid_up_to()) < 4
                {
                    return None; // defer Java's malformed incomplete-tail policy
                }
                a != 0 && e.error_len().is_none()
            }
        })]),
        2 => format_hex(data, a != 0),
        3 => parse_hex(data),
        4 => printable_ranges(data, usize::try_from(a).ok()?, usize::try_from(b).ok()?),
        5 => elf(data),
        6 => png_metadata(data),
        7 => pdf_hex(data),
        8 => pdf_ascii85(data),
        9 => predictor(
            data,
            usize::try_from(a).ok()?,
            usize::try_from(b).ok()?,
            false,
        ),
        10 => predictor(
            data,
            usize::try_from(a).ok()?,
            usize::try_from(b).ok()?,
            true,
        ),
        11 => font(data),
        12 => page_chunk(data, a),
        13 => axml_pool(data, usize::try_from(a).ok()?, usize::try_from(b).ok()?),
        14 => boot_header(data),
        15 => pdf_inflate(data, a != 0),
        16 => crate::arm64::batch(data),
        17 => crate::pdf_lexer::scan(data, a != 0),
        18 => crate::il2cpp::rows(data, a, b),
        19 => legacy_boot_header(data),
        20 => crate::payload::manifest(data),
        21 => crate::pdf_lexer::parse_object(data, a != 0),
        22 => crate::pdf_lexer::render_object(data),
        23 => crate::pdf_xref::stream(data),
        24 => crate::pdf_xref::repair(data, usize::try_from(a).ok()?),
        25 => crate::pdf_xref::classic(data),
        26 => crate::office::extract(data, a),
        27 => crate::svg_path::parse(data),
        28 => crate::text_codec::decode(data, a),
        29 => crate::text_codec::encode(data, a),
        30 => crate::text_codec::literal(data, a),
        31 => crate::pdf_bidi::reorder(data, a != 0),
        32 => crate::json_tool::process(data, a),
        33 => crate::boot_image::info(data),
        34 => crate::axml::scan(data),
        35 => crate::text_diff::diff(data),
        36 => crate::smali_flow::scan(data),
        37 => crate::pdf_layout::layout(data),
        38 => crate::pdf_pages::plan(data),
        39 => crate::pdf_lexer::references(data),
        40 => crate::pdf_lexer::remap(data),
        41 => crate::hex_edit::matches(data, a, b),
        42 => crate::hex_edit::runs(data),
        43 => crate::hex_edit::delta(data),
        44 => crate::markdown_links::packet(data, a),
        45 => crate::queue_record::transcode(data, a),
        46 => Some(crate::download_record::transcode(data, a == 0)),
        47 => Some(crate::download_record::response(data)),
        48 => Some(crate::webdav_listing::listing(data, a != 0)),
        49 => crate::archive_tree::tree(data),
        50 => crate::archive_tree::selection(data),
        51 => crate::arsc_index::inventory(data),
        52 => Some(crate::remote_inventory::process(data, a)),
        53 => crate::archive_volumes::plan(data),
        54 => crate::apk_bundle::select(data),
        55 => crate::smali_members::reference_packet(data),
        56 => crate::smali_members::outline_packet(data),
        57 => crate::axml_text::packet(data),
        58 => crate::jks_records::packet(data),
        59 => crate::arsc_translation::plan(data),
        60 => crate::dex_tree::plan(data),
        61 => crate::panel_rows::plan(data),
        62 => crate::apk_diff::diff(data, a),
        63 => crate::drop_target::pick(data),
        64 => crate::drop_target::verdict(data),
        65 => crate::docx::write(data),
        66 => crate::pdf_fold::fold(data, a, b),
        67 => crate::pdf_fold::search(data, a, b),
        68 => crate::pdf_highlight::rectangles(data, a, b),
        69 => crate::pdf_compression::run_length(data),
        70 => crate::pdf_compression::lzw(data, a),
        71 => crate::pdf_compression::tiff(data, a, b),
        72 => crate::pdf_xref::table_rows(data, a),
        73 => crate::pdf_xref::object_pairs(data, a, b),
        74 => crate::pdf_xref::start_offset(data),
        75 => crate::pdf_compression::pipeline(data, a),
        76 => crate::source_text::readable_spans(data),
        77 => crate::pdf_reader::document(data),
        78 => crate::pdf_reader::prepare(data, a, b),
        79 => crate::queue_record::identities(data),
        80 => crate::android_xml::render(data),
        81 => crate::source_search::smali(data,a,b),
        82 => crate::source_search::classes(data,a,b),
        83 => crate::source_search::resources(data,a!=0),
        84 => crate::path_sets::select(data,a),
        85 => crate::path_sets::locate(data),
        86 => Some(crate::remote_inventory::destination(data,a,b)),
        87 => crate::archive_tree::order(data),
        88 => crate::dex_order::order(data),
        89 => crate::rename_plan::analyze(data),
        90 => crate::group_index::groups(data),
        91 => crate::archive_tree::network_order(data, a),
        92 => crate::storage_report::report(data),
        93 => crate::storage_report::subtree_sizes(data),
        94 => crate::text_diff::raw_diff(data,a),
        96 => crate::bookmarks::process(data, a, b),
        97 => crate::mounts::process(data, a, b),
        98 => crate::rename_expand::process(data),
        99 => crate::action_layout::process(data),
        100 => crate::hex_formats::process(data, a, b),
        101 => crate::smali_patch::process(data, a, b),
        102 => crate::explorer_logic::process(data, a, b),
        103 => crate::sync_archive_logic::process(data, a, b),
        104 => crate::pdf_doc_logic::process(data, a, b),
        105 => crate::editor_logic::process(data, a, b),
        106 => crate::dex_logic::process(data, a, b),
        107 => crate::vault_logic::process(data, a, b),
        108 => crate::settings_remote_logic::process(data, a, b),
        _ => None,
    }
}

pub fn text(op: i32, data: &[u16], ending: i32) -> Option<Vec<u16>> {
    if data.len() > 8_000_000 {
        return None;
    }
    match op {
        3 => return crate::source_text::escape_attribute(data, ending == 39),
        4 => return crate::source_text::decode_attribute(data),
        5 => return crate::source_text::unescape_smali(data),
        _ => {}
    }
    let mut counts = [0usize; 3]; // LF, CRLF, CR
    let mut out = Vec::new();
    if op == 2 {
        if !(0..=2).contains(&ending) {
            return None;
        }
        out.reserve(data.len());
    } else if op != 1 {
        return None;
    }
    let mut i = 0;
    while i < data.len() {
        let c = data[i];
        i += 1;
        let kind = if c == 13 {
            if data.get(i) == Some(&10) {
                i += 1;
                Some(1)
            } else {
                Some(2)
            }
        } else if c == 10 {
            Some(0)
        } else {
            None
        };
        if let Some(k) = kind {
            counts[k] += 1;
            if op == 2 {
                match ending {
                    0 => out.push(10),
                    1 => out.extend_from_slice(&[13, 10]),
                    _ => out.push(13),
                }
            }
        } else if op == 2 {
            out.push(c);
        }
    }
    if op == 1 {
        let [lf, crlf, cr] = counts;
        return Some(vec![if crlf >= lf && crlf >= cr && crlf > 0 {
            1
        } else if cr > lf {
            2
        } else {
            0
        }]);
    }
    Some(out)
}

fn format_hex(data: &[u8], spaces: bool) -> Option<Vec<u8>> {
    let len = data.len().checked_mul(if spaces { 3 } else { 2 })?;
    if len > MAX_OUTPUT {
        return None;
    }
    let mut out = Vec::with_capacity(len);
    const HEX: &[u8] = b"0123456789ABCDEF";
    for (i, &v) in data.iter().enumerate() {
        if i > 0 && spaces {
            out.push(b' ');
        }
        out.push(HEX[(v >> 4) as usize]);
        out.push(HEX[(v & 15) as usize]);
    }
    Some(out)
}

fn parse_hex(data: &[u8]) -> Option<Vec<u8>> {
    if !data.is_ascii() {
        return None;
    }
    // Java Regex [\s,;:-] includes all six ASCII whitespace characters.
    let delimiter = |c: &u8| matches!(c, b' ' | 9..=13 | b',' | b';' | b':' | b'-');
    let mut out = Vec::with_capacity(data.len() / 2);
    let mut high = None;
    for token in data.split(delimiter) {
        let token = if token.starts_with(b"0x") || token.starts_with(b"0X") {
            &token[2..]
        } else {
            token
        };
        for &c in token {
            let digit = hex_digit(c)?;
            if let Some(h) = high.take() {
                out.push(h * 16 + digit);
            } else {
                high = Some(digit);
            }
        }
    }
    if high.is_some() {
        None
    } else {
        Some(out)
    }
}

fn printable_ranges(data: &[u8], min: usize, limit: usize) -> Option<Vec<u8>> {
    if min == 0 || limit == 0 || limit > 100_000 {
        return None;
    }
    let mut out = Vec::new();
    let mut i = 0;
    while i < data.len() {
        if !(32..=126).contains(&data[i]) {
            i += 1;
            continue;
        }
        let start = i;
        while i < data.len() && (32..=126).contains(&data[i]) {
            i += 1;
        }
        if i - start >= min {
            u32out(&mut out, start as u32);
            u32out(&mut out, (i - start) as u32);
            if out.len() / 8 == limit {
                break;
            }
        }
    }
    Some(out)
}

struct Reader<'a> {
    data: &'a [u8],
    le: bool,
}
impl Reader<'_> {
    fn at(&self, offset: usize, len: usize) -> Option<&[u8]> {
        self.data.get(offset..offset.checked_add(len)?)
    }
    fn u16(&self, offset: usize) -> Option<u16> {
        let v = self.at(offset, 2)?.try_into().ok()?;
        Some(if self.le {
            u16::from_le_bytes(v)
        } else {
            u16::from_be_bytes(v)
        })
    }
    fn u32(&self, offset: usize) -> Option<u32> {
        let v = self.at(offset, 4)?.try_into().ok()?;
        Some(if self.le {
            u32::from_le_bytes(v)
        } else {
            u32::from_be_bytes(v)
        })
    }
    fn u64(&self, offset: usize) -> Option<u64> {
        let v = self.at(offset, 8)?.try_into().ok()?;
        Some(if self.le {
            u64::from_le_bytes(v)
        } else {
            u64::from_be_bytes(v)
        })
    }
}

#[derive(Clone, Copy)]
struct Section {
    name: u32,
    kind: u32,
    address: u64,
    offset: u64,
    size: u64,
    link: u32,
    entsize: u64,
}

fn c_range(data: &[u8], table: Section, name: u32) -> Option<(u32, u32)> {
    if name == 0 {
        return Some((0, 0));
    }
    if u64::from(name) >= table.size {
        return None;
    }
    let start = usize::try_from(table.offset.checked_add(u64::from(name))?).ok()?;
    let end = usize::try_from(table.offset.checked_add(table.size)?).ok()?;
    let slice = data.get(start..end)?;
    let len = slice.iter().position(|&x| x == 0).unwrap_or(slice.len());
    Some((start as u32, len as u32))
}

fn elf(data: &[u8]) -> Option<Vec<u8>> {
    if data.get(..4)? != b"\x7fELF" {
        return None;
    }
    let is64 = match *data.get(4)? {
        1 => false,
        2 => true,
        _ => return None,
    };
    let le = match *data.get(5)? {
        1 => true,
        2 => false,
        _ => return None,
    };
    if data.len() < if is64 { 64 } else { 52 } {
        return None;
    }
    let r = Reader { data, le };
    if !matches!(r.u16(16)?, 1..=3) {
        return None;
    }
    let wide = |at| {
        if is64 {
            r.u64(at)
        } else {
            r.u32(at).map(u64::from)
        }
    };
    let (entry, shoff, shent, shnum, shstr) = if is64 {
        (wide(24)?, wide(40)?, r.u16(58)?, r.u16(60)?, r.u16(62)?)
    } else {
        (wide(24)?, wide(32)?, r.u16(46)?, r.u16(48)?, r.u16(50)?)
    };
    let min_section = if is64 { 64 } else { 40 };
    let mut sections = Vec::new();
    if shoff != 0 && shnum != 0 {
        if usize::from(shent) < min_section {
            return None;
        }
        let off = usize::try_from(shoff).ok()?;
        r.at(off, usize::from(shnum).checked_mul(usize::from(shent))?)?;
        for i in 0..usize::from(shnum) {
            let p = off + i * usize::from(shent);
            sections.push(Section {
                name: r.u32(p)?,
                kind: r.u32(p + 4)?,
                address: wide(p + if is64 { 16 } else { 12 })?,
                offset: wide(p + if is64 { 24 } else { 16 })?,
                size: wide(p + if is64 { 32 } else { 20 })?,
                link: r.u32(p + if is64 { 40 } else { 24 })?,
                entsize: wide(p + if is64 { 56 } else { 36 })?,
            });
        }
    }
    let mut out = Vec::new();
    u32out(&mut out, u32::from(is64));
    u32out(&mut out, u32::from(le));
    u32out(&mut out, u32::from(r.u16(18)?));
    u64out(&mut out, entry);
    u32out(&mut out, sections.len() as u32);
    for s in &sections {
        let (start, len) = if let Some(table) = sections.get(usize::from(shstr)) {
            c_range(data, *table, s.name)?
        } else {
            (0, 0)
        };
        u32out(&mut out, start);
        u32out(&mut out, len);
        u32out(&mut out, s.kind);
        u64out(&mut out, s.address);
        u64out(&mut out, s.offset);
        u64out(&mut out, s.size);
        u32out(&mut out, s.link);
        u64out(&mut out, s.entsize);
    }
    let count_at = out.len();
    u32out(&mut out, 0);
    let mut count = 0;
    for s in sections.iter().filter(|s| matches!(s.kind, 2 | 11)) {
        let Some(table) = sections.get(s.link as usize) else {
            continue;
        };
        if table.kind != 3 {
            continue;
        }
        let min = if is64 { 24 } else { 16 };
        let ent = if s.entsize == 0 {
            min
        } else {
            usize::try_from(s.entsize).ok()?
        };
        if ent < min {
            return None;
        }
        let off = usize::try_from(s.offset).ok()?;
        let n = usize::try_from(s.size / ent as u64).ok()?.min(100_000);
        if count + n > MAX_ELF_ROWS {
            return None;
        }
        r.at(off, n.checked_mul(ent)?)?;
        for i in 0..n {
            let p = off + i * ent;
            let name = r.u32(p)?;
            let info = *data.get(p + if is64 { 4 } else { 12 })?;
            let shndx = r.u16(p + if is64 { 6 } else { 14 })?;
            let value = wide(p + if is64 { 8 } else { 4 })?;
            let size = wide(p + if is64 { 16 } else { 8 })?;
            let (start, len) = c_range(data, *table, name)?;
            u32out(&mut out, start);
            u32out(&mut out, len);
            u64out(&mut out, value);
            u64out(&mut out, size);
            u32out(&mut out, u32::from(info >> 4));
            u32out(&mut out, u32::from(info & 15));
            u32out(&mut out, u32::from(shndx));
            count += 1;
        }
    }
    out[count_at..count_at + 4].copy_from_slice(&(count as u32).to_le_bytes());
    Some(out)
}

fn png_metadata(data: &[u8]) -> Option<Vec<u8>> {
    if data.len() > 24 * 1024 * 1024 || data.get(..8)? != b"\x89PNG\r\n\x1a\n" {
        return None;
    }
    let r = Reader { data, le: false };
    let mut p = 8;
    let mut idat = false;
    let mut seen = [false; 2];
    let mut out = Vec::new();
    for count in 0..100_000 {
        let len = r.u32(p)? as usize;
        let kind = r.at(p + 4, 4)?;
        let end = p.checked_add(8)?.checked_add(len)?;
        let crc = r.u32(end)?;
        if crc32fast::hash(r.at(p + 4, 4 + len)?) != crc {
            return None;
        }
        if count == 0 {
            if kind != b"IHDR" || len != 13 {
                return None;
            }
            let w = r.u32(p + 8)?;
            let h = r.u32(p + 12)?;
            if w == 0 || h == 0 || w > 4098 || h > 4098 || u64::from(w) * u64::from(h) > 4_202_500 {
                return None;
            }
            u32out(&mut out, w);
            u32out(&mut out, h);
        } else if kind == b"IHDR" {
            return None;
        }
        match kind {
            b"npTc" | b"npLb" => {
                let idx = usize::from(kind == b"npLb");
                if len > 64 * 1024 || seen[idx] {
                    return None;
                }
                seen[idx] = true;
                out.extend_from_slice(kind);
                u32out(&mut out, (p + 8) as u32);
                u32out(&mut out, len as u32);
            }
            b"IDAT" => idat = true,
            b"IEND" => {
                return if idat && len == 0 && end + 4 == data.len() {
                    Some(out)
                } else {
                    None
                }
            }
            _ => {}
        }
        p = end + 4;
    }
    None
}

pub(crate) fn pdf_hex(data: &[u8]) -> Option<Vec<u8>> {
    let mut out = Vec::with_capacity(data.len() / 2);
    let mut high = None;
    for &c in data {
        if c == b'>' {
            break;
        }
        if let Some(d) = hex_digit(c) {
            if let Some(h) = high.take() {
                out.push(h * 16 + d);
            } else {
                high = Some(d);
            }
        }
    }
    if let Some(h) = high {
        out.push(h * 16);
    }
    Some(out)
}

pub(crate) fn pdf_ascii85(data: &[u8]) -> Option<Vec<u8>> {
    let mut out = Vec::with_capacity(data.len());
    let data = data.strip_prefix(b"<~").unwrap_or(data);
    let mut group = [0u64; 5];
    let mut n = 0;
    for &c in data {
        if c == b'~' {
            break;
        }
        if c == b'z' && n == 0 {
            out.extend_from_slice(&[0; 4]);
        } else if (b'!'..=b'u').contains(&c) {
            group[n] = u64::from(c - b'!');
            n += 1;
            if n == 5 {
                let v = group.iter().fold(0u64, |acc, &d| acc * 85 + d) as u32;
                out.extend_from_slice(&v.to_be_bytes());
                n = 0;
            }
        }
        if out.len() > MAX_OUTPUT {
            return None;
        }
    }
    if n > 1 {
        group[n..].fill(84);
        if n - 1 > MAX_OUTPUT - out.len() {
            return None;
        }
        let v = group.iter().fold(0u64, |acc, &d| acc * 85 + d) as u32;
        out.extend_from_slice(&v.to_be_bytes()[..n - 1]);
    }
    Some(out)
}

// A complete stream only. Partial/malformed streams keep the previous JVM
// recovery policy. Both engines have the same maximum decoded byte budget.
pub(crate) fn pdf_inflate(data: &[u8], zlib: bool) -> Option<Vec<u8>> {
    use flate2::{Decompress, FlushDecompress, Status};
    let mut dec = Decompress::new(zlib);
    let mut out = Vec::new();
    let mut block = [0u8; 32 * 1024];
    loop {
        let input = usize::try_from(dec.total_in()).ok()?;
        let old = dec.total_out();
        let status = dec
            .decompress(data.get(input..)?, &mut block, FlushDecompress::None)
            .ok()?;
        let n = usize::try_from(dec.total_out().checked_sub(old)?).ok()?;
        if n > block.len() || n > MAX_OUTPUT - out.len() {
            return None;
        }
        out.extend_from_slice(&block[..n]);
        if status == Status::StreamEnd {
            return Some(out);
        }
        if n == 0 && dec.total_in() == input as u64 {
            return None;
        }
    }
}

fn paeth(a: u8, b: u8, c: u8) -> u8 {
    let p = i32::from(a) + i32::from(b) - i32::from(c);
    let (pa, pb, pc) = (
        (p - i32::from(a)).abs(),
        (p - i32::from(b)).abs(),
        (p - i32::from(c)).abs(),
    );
    if pa <= pb && pa <= pc {
        a
    } else if pb <= pc {
        b
    } else {
        c
    }
}
pub(crate) fn predictor(data: &[u8], row: usize, bpp: usize, png: bool) -> Option<Vec<u8>> {
    if row == 0 || row > MAX_INPUT || bpp == 0 || bpp > row {
        return None;
    }
    predict_owned(data.to_vec(), row, bpp, png)
}

/// Compact PNG rows into the decoded buffer. The write cursor never passes
/// the unread input, and previous rows already contain reconstructed bytes.
/// This avoids allocating both a row-sized buffer and one Vec per scanline.
pub(crate) fn predict_owned(
    mut data: Vec<u8>,
    row: usize,
    bpp: usize,
    png: bool,
) -> Option<Vec<u8>> {
    if row == 0 || row > MAX_INPUT || bpp == 0 || bpp > row || data.len() > MAX_OUTPUT {
        return None;
    }
    if !png {
        for r in data.chunks_mut(row) {
            for i in bpp..r.len() {
                r[i] = r[i].wrapping_add(r[i - bpp]);
            }
        }
        return Some(data);
    }
    let mut read = 0;
    let mut write = 0;
    while read < data.len() {
        let kind = data[read];
        read += 1;
        let n = row.min(data.len() - read);
        if kind == 0 || kind > 4 {
            data.copy_within(read..read + n, write);
        } else {
            for i in 0..n {
                let at = write + i;
                let left = if i >= bpp { data[at - bpp] } else { 0 };
                let up = if write >= row { data[at - row] } else { 0 };
                let add = match kind {
                    1 => left,
                    2 => up,
                    3 => ((u16::from(left) + u16::from(up)) / 2) as u8,
                    _ => {
                        let ul = if write >= row && i >= bpp {
                            data[at - row - bpp]
                        } else {
                            0
                        };
                        paeth(left, up, ul)
                    }
                };
                data[at] = data[read + i].wrapping_add(add);
            }
        }
        read += n;
        write += n;
    }
    data.truncate(write);
    Some(data)
}

// Font directory and name-record ranking. Decode source ranges in JVM so the
// existing Java charset replacement/trim semantics remain identical.
fn font(data: &[u8]) -> Option<Vec<u8>> {
    let r = Reader { data, le: false };
    let tag = r.u32(0)?;
    let (mut format, offset, count) = match tag {
        0x74746366 => (2, r.u32(12)? as usize, r.u32(8)?.max(1)),
        0x4f54544f => (1, 0, 1),
        0x00010000 | 0x74727565 => (0, 0, 1),
        _ => return None,
    };
    r.at(offset, 12)?;
    if format == 2 && r.u32(offset)? == 0x4f54544f {
        format = 3;
    }
    let n = usize::from(r.u16(offset + 4)?);
    let mut name = None;
    let mut maxp = None;
    for i in 0..n {
        let p = offset.checked_add(12 + i * 16)?;
        if r.at(p, 16).is_none() {
            break;
        }
        let (kind, start, len) = (r.u32(p)?, r.u32(p + 8)? as usize, r.u32(p + 12)? as usize);
        if r.at(start, len).is_none() {
            continue;
        }
        match kind {
            0x6e616d65 => name = Some((start, len)),
            0x6d617870 => maxp = Some((start, len)),
            _ => {}
        }
    }
    let glyphs = match maxp {
        Some((start, len)) if len >= 6 => u32::from(r.u16(start + 4)?),
        _ => 0,
    };
    let mut best = [None; 18]; // (score, charset, offset, length)
    if let Some((start, len)) = name {
        if len >= 6 {
            let n = usize::from(r.u16(start + 2)?);
            let storage = start.checked_add(usize::from(r.u16(start + 4)?))?;
            for i in 0..n {
                let p = start + 6 + i * 12;
                if p + 12 > start + len {
                    break;
                }
                let (platform, enc, lang, id, sz, off) = (
                    r.u16(p)?,
                    r.u16(p + 2)?,
                    r.u16(p + 4)?,
                    r.u16(p + 6)? as usize,
                    r.u16(p + 8)? as usize,
                    r.u16(p + 10)? as usize,
                );
                if id >= best.len() {
                    continue;
                }
                let at = storage.checked_add(off)?;
                if r.at(at, sz).is_none() {
                    continue;
                }
                let (score, charset) = match platform {
                    3 if enc == 1 || enc == 10 => (if lang == 0x409 { 3 } else { 2 }, 0),
                    0 => (2, 0),
                    1 if enc == 0 => (if lang == 0 { 1 } else { 0 }, 1),
                    _ => continue,
                };
                if best[id].is_none_or(|(s, _, _, _)| score > s) {
                    best[id] = Some((score, charset, at, sz));
                }
            }
        }
    }
    let mut out = Vec::new();
    u32out(&mut out, format);
    u32out(&mut out, count);
    u32out(&mut out, glyphs);
    for id in [0, 1, 2, 4, 5, 6, 9, 16, 17] {
        if let Some((_, charset, at, sz)) = best[id] {
            u32out(&mut out, id as u32);
            u32out(&mut out, charset);
            u32out(&mut out, at as u32);
            u32out(&mut out, sz as u32);
        }
    }
    Some(out)
}

// Streaming text page index: all offsets and line counts are 64-bit. Kotlin
// owns the channel, feeds at most 64 KiB, and can restart a read-only scan.
fn page_chunk(data: &[u8], mode: i32) -> Option<Vec<u8>> {
    if !(0..=4).contains(&mode) || !(44..=44 + 65536).contains(&data.len()) {
        return None;
    }
    let r = Reader { data, le: true };
    let (target, hard) = (u64::from(r.u32(0)?), u64::from(r.u32(4)?));
    if target == 0 || hard == 0 {
        return None;
    }
    let (mut pos, mut start, mut first, mut lines) =
        (r.u64(8)?, r.u64(16)?, r.u64(24)?, r.u64(32)?);
    let mut carry = r.u32(40)? as i32;
    if start > pos
        || pos > i64::MAX as u64 - 65536
        || first > i64::MAX as u64
        || lines > i64::MAX as u64
        || !(-1..=255).contains(&carry)
        || (carry >= 0 && pos == 0)
    {
        return None;
    }
    let mut out = vec![0; 36]; // new state followed by completed records
    for &b in &data[44..] {
        let here = pos;
        pos += 1;
        let cut = if mode == 2 || mode == 3 {
            if carry < 0 {
                carry = i32::from(b);
                continue;
            }
            let unit = if mode == 2 {
                (u16::from(b) << 8) | carry as u16
            } else {
                ((carry as u16) << 8) | u16::from(b)
            };
            carry = -1;
            let at = pos - 2;
            if unit == 10 {
                lines = lines.checked_add(1)?;
                if pos - start >= target {
                    Some(pos)
                } else {
                    None
                }
            } else if at.checked_sub(start)? >= hard && !(0xdc00..=0xdfff).contains(&unit) {
                Some(at)
            } else {
                None
            }
        } else if b == 10 {
            lines = lines.checked_add(1)?;
            if pos - start >= target {
                Some(pos)
            } else {
                None
            }
        } else if here - start >= hard
            && (mode == 0 || mode == 1 && b & 0xc0 != 0x80 || here - start >= hard * 4)
        {
            Some(here)
        } else {
            None
        };
        if let Some(end) = cut {
            for x in [start, end, first, lines] {
                u64out(&mut out, x);
            }
            first = first.checked_add(lines)?;
            lines = 0;
            start = end;
        }
    }
    if first > i64::MAX as u64 || lines > i64::MAX as u64 {
        return None;
    }
    for (i, x) in [pos, start, first, lines].into_iter().enumerate() {
        out[i * 8..i * 8 + 8].copy_from_slice(&x.to_le_bytes());
    }
    out[32..36].copy_from_slice(&carry.to_le_bytes());
    Some(out)
}

// Android binary XML string pool: parse length prefixes and bounds, returning
// original byte ranges instead of transcoding malformed Unicode differently.
pub(crate) fn axml_pool(data: &[u8], start: usize, size: usize) -> Option<Vec<u8>> {
    let r = Reader { data, le: true };
    let pool = r.at(start, size)?;
    let q = Reader {
        data: pool,
        le: true,
    };
    if q.u16(0)? != 1 || q.u16(2)? != 28 || q.u32(4)? as usize != size {
        return None;
    }
    let n = q.u32(8)? as usize;
    if n > 200_000 {
        return None;
    }
    let style_count = q.u32(12)? as usize;
    if style_count > 200_000 {
        return None;
    }
    let utf8 = q.u32(16)? & 0x100 != 0;
    let base = q.u32(20)? as usize;
    let styles = q.u32(24)? as usize;
    let limit = if styles > 0 { styles } else { size };
    if base < 28 + n.checked_add(style_count)?.checked_mul(4)? || base > limit || limit > size {
        return None;
    }
    let mut out = Vec::with_capacity(4 + n * 8);
    u32out(&mut out, u32::from(utf8));
    let len8 = |at: usize| -> Option<(usize, usize)> {
        let a = *pool.get(at)? as usize;
        if a & 0x80 != 0 {
            Some((((a & 0x7f) << 8) | *pool.get(at + 1)? as usize, at + 2))
        } else {
            Some((a, at + 1))
        }
    };
    let mut total = 0usize;
    for i in 0..n {
        let pos = base.checked_add(q.u32(28 + i * 4)? as usize)?;
        if pos >= limit {
            return None;
        }
        let (len, at) = if utf8 {
            let (_, p) = len8(pos)?;
            len8(p)?
        } else {
            let a = q.u16(pos)? as usize;
            if a & 0x8000 != 0 {
                (
                    (((a & 0x7fff) << 16) | q.u16(pos + 2)? as usize).checked_mul(2)?,
                    pos + 4,
                )
            } else {
                (a.checked_mul(2)?, pos + 2)
            }
        };
        total = total.checked_add(len)?;
        if total > 32 * 1024 * 1024 {
            return None;
        }
        let end = at.checked_add(len)?;
        let terminator = if utf8 { 1 } else { 2 };
        if end.checked_add(terminator)? > limit || !q.at(end, terminator)?.iter().all(|&b| b == 0) {
            return None;
        }
        u32out(&mut out, (start + at) as u32);
        u32out(&mut out, len as u32);
    }
    Some(out)
}

// Header versions 3 and 4: keep native read-only and preserve the existing
// public BootImageInfo fields. Legacy variants are deliberately left to Kotlin.
fn boot_header(data: &[u8]) -> Option<Vec<u8>> {
    if data.get(..8)? != b"ANDROID!" {
        return None;
    }
    let r = Reader { data, le: true };
    let version = r.u32(40)?;
    let size = match version {
        3 => 1580,
        4 => 1584,
        _ => return None,
    };
    if data.len() < size || r.u32(20)? as usize != size {
        return None;
    }
    let mut out = Vec::new();
    for x in [
        version,
        4096,
        r.u32(8)?,
        r.u32(12)?,
        if version == 4 { r.u32(1580)? } else { 0 },
        r.u32(16)?,
    ] {
        u32out(&mut out, x);
    }
    Some(out)
}

// Legacy v0/v1/v2 header interpretation matches BootImage's existing
// version detection; no file changes or assumptions about recovery_dtbo.
fn legacy_boot_header(data: &[u8]) -> Option<Vec<u8>> {
    if data.len() < 1660 || data.get(..8)? != b"ANDROID!" {
        return None;
    }
    let r = Reader { data, le: true };
    let field = r.u32(40)?;
    let version = match field {
        3 | 4 => return None,
        1 if r.u32(1644)? == 1648 => 1,
        2 if r.u32(1644)? == 1660 => 2,
        _ => 0,
    };
    let page = r.u32(36)?;
    if page == 0 || page > i32::MAX as u32 || page % 512 != 0 {
        return None;
    }
    let dtb = match version {
        0 => field,
        2 => r.u32(1648)?,
        _ => 0,
    };
    let mut out = Vec::with_capacity(36);
    for value in [
        version,
        page,
        r.u32(8)?,
        r.u32(16)?,
        r.u32(24)?,
        dtb,
        r.u32(44)?,
        r.u32(12)?,
        r.u32(20)?,
    ] {
        u32out(&mut out, value);
    }
    Some(out)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn bounded_malformed_packets_do_not_panic() {
        let mut state = 0x12345678u32;
        for len in 0..400 {
            let mut data = vec![0u8; len];
            for v in &mut data {
                state ^= state << 13;
                state ^= state >> 17;
                state ^= state << 5;
                *v = state as u8;
            }
            for op in [5, 6, 11, 12, 13, 14, 15] {
                let _ = bytes(op, &data, 0, data.len() as i32);
            }
            if len >= 64 {
                data[..6].copy_from_slice(b"\x7fELF\x02\x01");
                data[16..18].copy_from_slice(&3u16.to_le_bytes());
                let _ = elf(&data);
            }
        }
        let mut page = vec![0u8; 45];
        page[0] = 4;
        page[4] = 4;
        page[40] = 1; // hostile carry with pos=0
        assert!(bytes(12, &page, 2, 0).is_none());
    }
    #[test]
    fn encoding_hex_text() {
        assert_eq!(bytes(1, b"\xf0\x9f", 1, 0), Some(vec![1]));
        assert_eq!(bytes(1, b"\xf0\x9f", 0, 0), Some(vec![0]));
        assert_eq!(bytes(1, b"\xed\xa0\x80", 1, 0), None);
        assert_eq!(format_hex(&[0, 255, 16], true).unwrap(), b"00 FF 10");
        assert_eq!(parse_hex(b"0xa, 0xB:C-d").unwrap(), [0xab, 0xcd]);
        assert!(parse_hex(b"x1").is_none());
        let utf16 = [0xd800, 13, 10, 0xdc00, 10, 13];
        assert_eq!(text(1, &utf16, 0), Some(vec![1]));
        assert_eq!(text(2, &utf16, 0), Some(vec![0xd800, 10, 0xdc00, 10, 10]));
    }
    #[test]
    fn ranges_and_pdf() {
        let ranges = printable_ranges(b"\0hello\xffworld\0last", 4, 2).unwrap();
        assert_eq!(ranges, [1, 0, 0, 0, 5, 0, 0, 0, 7, 0, 0, 0, 5, 0, 0, 0]);
        assert_eq!(pdf_hex(b"3a F>ff").unwrap(), [0x3a, 0xf0]);
        assert_eq!(pdf_ascii85(b"<~z~>").unwrap(), [0; 4]);
        assert_eq!(
            pdf_ascii85(b"<~87cURD]j7BEbo80~>").unwrap(),
            b"Hello world!"
        );
        assert_eq!(
            predictor(&[1, 2, 3, 4], 4, 1, false).unwrap(),
            [1, 3, 6, 10]
        );
        assert_eq!(
            predictor(&[1, 1, 2, 3, 2, 1, 1, 1], 3, 1, true).unwrap(),
            [1, 3, 6, 2, 4, 7]
        );
        assert!(predictor(&[], usize::MAX, 1, true).is_none());
        use std::io::Write;
        let mut z = flate2::write::ZlibEncoder::new(Vec::new(), flate2::Compression::default());
        z.write_all(b"PDF native filter").unwrap();
        let z = z.finish().unwrap();
        assert_eq!(pdf_inflate(&z, true).unwrap(), b"PDF native filter");
        assert!(pdf_inflate(&z[..z.len() - 2], true).is_none());
    }
    #[test]
    fn elf_minimal_and_truncated() {
        let mut b = vec![0; 64];
        b[..6].copy_from_slice(b"\x7fELF\x02\x01");
        b[16] = 3;
        b[18] = 183;
        let a = elf(&b).unwrap();
        assert_eq!(&a[..12], &[1, 0, 0, 0, 1, 0, 0, 0, 183, 0, 0, 0]);
        b[40..48].copy_from_slice(&u64::MAX.to_le_bytes());
        b[58] = 64;
        b[60] = 1;
        assert!(elf(&b).is_none());
    }
    #[test]
    fn streamed_pages_axml_and_boot() {
        let mut h = Vec::new();
        u32out(&mut h, 3);
        u32out(&mut h, 4);
        for x in [0, 0, 0, 0] {
            u64out(&mut h, x);
        }
        u32out(&mut h, u32::MAX);
        h.extend_from_slice(b"ab\ncd\n");
        let p = page_chunk(&h, 1).unwrap();
        assert_eq!(p.len(), 36 + 64);
        assert_eq!(u64::from_le_bytes(p[44..52].try_into().unwrap()), 3);
        let mut pool = vec![0; 36];
        pool[..2].copy_from_slice(&1u16.to_le_bytes());
        pool[2..4].copy_from_slice(&28u16.to_le_bytes());
        pool[4..8].copy_from_slice(&36u32.to_le_bytes());
        pool[8] = 1;
        pool[17] = 1;
        pool[20] = 32;
        pool[32..36].copy_from_slice(&[1, 1, b'A', 0]);
        let result = axml_pool(&pool, 0, 36).unwrap();
        assert_eq!(result, [1, 0, 0, 0, 34, 0, 0, 0, 1, 0, 0, 0]);
        pool[35] = 1;
        assert!(axml_pool(&pool, 0, 36).is_none());
        let mut b = vec![0; 1584];
        b[..8].copy_from_slice(b"ANDROID!");
        b[40] = 4;
        b[20..24].copy_from_slice(&1584u32.to_le_bytes());
        b[8] = 17;
        b[1580] = 32;
        let v = boot_header(&b).unwrap();
        assert_eq!(v.len(), 24);
        assert_eq!(v[8], 17);
        assert_eq!(v[16], 32);
        assert!(boot_header(&b[..1580]).is_none());
    }
    #[test]
    fn bounded_png_and_font() {
        fn chunk(out: &mut Vec<u8>, kind: &[u8; 4], d: &[u8]) {
            out.extend_from_slice(&(d.len() as u32).to_be_bytes());
            let p = out.len();
            out.extend_from_slice(kind);
            out.extend_from_slice(d);
            out.extend_from_slice(&crc32fast::hash(&out[p..]).to_be_bytes());
        }
        let mut png = b"\x89PNG\r\n\x1a\n".to_vec();
        let mut ihdr = [0; 13];
        ihdr[3] = 1;
        ihdr[7] = 1;
        chunk(&mut png, b"IHDR", &ihdr);
        chunk(&mut png, b"npTc", b"data");
        chunk(&mut png, b"IDAT", &[]);
        chunk(&mut png, b"IEND", &[]);
        let meta = png_metadata(&png).unwrap();
        assert_eq!(&meta[..12], b"\x01\0\0\0\x01\0\0\0npTc");
        png[20] ^= 1;
        assert!(png_metadata(&png).is_none());
        let mut f = vec![0; 12];
        f[1] = 1;
        assert_eq!(font(&f), Some(vec![0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0]));
        assert!(font(b"ttcf").is_none());
    }
}

/// Compute the exact NinePatch color classification for disjoint rectangular
/// regions. Transparent colors compare by alpha, matching the existing editor.
pub fn nine_colors(
    pixels: &[i32],
    width: usize,
    height: usize,
    xs: &[i32],
    ys: &[i32],
) -> Option<Vec<i32>> {
    fn segments(d: &[i32], size: usize) -> Option<Vec<(usize, usize)>> {
        if d.len() > 4096 || d.len() % 2 != 0 || size == 0 {
            return None;
        }
        let mut cuts = Vec::with_capacity(d.len() + 2);
        cuts.push(0);
        let mut last = 0;
        for pair in d.chunks_exact(2) {
            let a = usize::try_from(pair[0]).ok()?;
            let b = usize::try_from(pair[1]).ok()?;
            if a < last || a >= b || b > size {
                return None;
            }
            cuts.push(a);
            cuts.push(b);
            last = b;
        }
        cuts.push(size);
        cuts.dedup();
        Some(cuts.windows(2).map(|p| (p[0], p[1])).collect())
    }
    if width.checked_mul(height)? != pixels.len() || pixels.len() > 4_202_500 {
        return None;
    }
    let xs = segments(xs, width)?;
    let ys = segments(ys, height)?;
    let count = xs.len().checked_mul(ys.len())?;
    if count > 65_536 {
        return None;
    }
    let mut out = Vec::with_capacity(count);
    for &(y0, y1) in &ys {
        for &(x0, x1) in &xs {
            let color = pixels[y0 * width + x0];
            let transparent = (color as u32) >> 24 == 0;
            let uniform = (y0..y1).all(|y| {
                pixels[y * width + x0..y * width + x1]
                    .iter()
                    .all(|&p| p == color || transparent && (p as u32) >> 24 == 0)
            });
            out.push(if !uniform {
                1
            } else if transparent {
                0
            } else {
                color
            });
        }
    }
    Some(out)
}

#[cfg(test)]
mod color_and_search_tests {
    use super::*;
    #[test]
    fn region_colors_and_transparent_rgb() {
        let pixels = [
            0x00112233,
            0x00445566,
            0xff556677u32 as i32,
            0xff556677u32 as i32,
        ];
        assert_eq!(
            nine_colors(&pixels, 2, 2, &[], &[0, 1]),
            Some(vec![0, 0xff556677u32 as i32])
        );
        assert_eq!(nine_colors(&pixels, 2, 2, &[], &[]), Some(vec![1]));
        assert!(nine_colors(&pixels, 2, 2, &[1, 3], &[]).is_none());
    }
}
