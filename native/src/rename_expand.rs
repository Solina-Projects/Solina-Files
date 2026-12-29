//! Batch rename name generation (tool op 98) for `core/rename/BatchRename.kt`.
//!
//! Two subcommands, selected by the first packet byte. All integers are
//! big-endian; every string is a u32 UTF-16 code-unit count followed by
//! UTF-16BE units, exactly like the op-89 preview packet, so lone surrogates
//! and Persian names survive byte-for-byte. Returning `None` always means
//! "run the existing Kotlin path", including for inputs the Kotlin path would
//! reject or throw on.
//!
//! Subcommand 0 — generate the whole batch in one call:
//!   u8 0, u8 mode, u8 flags, u32 item count, string template,
//!   string find (mode 1 only), then per item:
//!     string name, u8 isDirectory,
//!     string formatted-date T   (only if flags & 1),
//!     string formatted-date E   (only if flags & 2),
//!     string AN, string AP, string AV, string AC (only if flags & 4)
//!   Kotlin precomputes the fields that need Android/JVM (SimpleDateFormat
//!   output for {T}/{E}, PackageManager apk strings) and only for tokens the
//!   template actually contains, preserving the lazy exif/apk reads.
//!   Modes mirror `BatchRename.newName`:
//!     0 = find is empty: result is the expanded template.
//!     1 = plain literal find/replace of the expanded template in the name.
//!     2 = regex find: result is the expanded template with token values
//!         quote-escaped (Matcher.quoteReplacement); Kotlin still runs the
//!         Java regex replacement itself, so $1-style group references in the
//!         template literal keep their Java meaning.
//!   Output: u32 count, then one string per item.
//!
//! Subcommand 1 — `BatchRename.ordered` permutation:
//!   u8 1, u8 order (0 current, 1 name, 2 date, 3 size), u8 descending,
//!   u32 item count, then per item a key: string lowercase name (order 1,
//!   supplied by Kotlin so its Unicode tables stay authoritative), i64
//!   lastModified/size (orders 2/3), or nothing (order 0).
//!   Output: item count u32 original indices. Sorting is stable and
//!   descending flips only the key comparison, matching
//!   `sortedWith(comparator.reversed())`; current+descending is a full
//!   reversal, matching `items.reversed()`.
//!
//! Template tokens replicate the Kotlin regex
//! `\{(P|S|T|E|AN|AP|AV|AC|(z?)(\d{1,18}))\}` with ASCII case-insensitivity
//! (Java Pattern.CASE_INSENSITIVE without UNICODE_CASE): {P} prefix,
//! {S} suffix (dot included), {T}/{E} dates, {AN}/{AP}/{AV}/{AC} apk fields,
//! {digits} sequence from that start, {z digits} zero-padded to the wider of
//! the written digit count and the largest value in the batch. Token values
//! have '/' and NUL replaced by '_' before any quote escaping; template
//! literal text is copied verbatim. Anything that is not a token (unknown
//! letters, 19+ digits, missing brace) stays literal, as with Regex.replace.

const MAX_INPUT: usize = 32 * 1024 * 1024;
const MAX_OUTPUT: usize = 32 * 1024 * 1024;
const MAX_ITEMS: usize = 250_000;
const MAX_STRING: usize = 65_535;
/// One expanded template / generated name. The Kotlin path has no cap, so
/// exceeding this returns None and the JVM path reproduces its own result
/// (usually an INVALID preview) instead of allocating without bound here.
const MAX_EXPANDED: usize = 4_194_304;
const MAX_NAME_OUT: usize = 8_388_608;

struct Reader<'a> {
    data: &'a [u8],
}

impl<'a> Reader<'a> {
    fn take(&mut self, n: usize) -> Option<&'a [u8]> {
        let part = self.data.get(..n)?;
        self.data = &self.data[n..];
        Some(part)
    }
    fn u8(&mut self) -> Option<u8> {
        Some(self.take(1)?[0])
    }
    fn u32(&mut self) -> Option<u32> {
        Some(u32::from_be_bytes(self.take(4)?.try_into().ok()?))
    }
    fn i64(&mut self) -> Option<i64> {
        Some(i64::from_be_bytes(self.take(8)?.try_into().ok()?))
    }
    fn count(&mut self, max: usize) -> Option<usize> {
        let n = self.u32()? as usize;
        (n <= max).then_some(n)
    }
    /// Raw UTF-16BE bytes of one string, for order keys compared as bytes:
    /// big-endian unit order is exactly Java String.compareTo order.
    fn string_bytes(&mut self) -> Option<&'a [u8]> {
        let n = self.count(MAX_STRING)?;
        self.take(n * 2)
    }
    fn string(&mut self) -> Option<Vec<u16>> {
        let bytes = self.string_bytes()?;
        Some(
            bytes
                .chunks_exact(2)
                .map(|c| u16::from_be_bytes([c[0], c[1]]))
                .collect(),
        )
    }
    fn done(&self) -> bool {
        self.data.is_empty()
    }
}

fn write_string(out: &mut Vec<u8>, units: &[u16]) -> Option<()> {
    if out.len() + 4 + units.len() * 2 > MAX_OUTPUT {
        return None;
    }
    out.extend_from_slice(&(units.len() as u32).to_be_bytes());
    for unit in units {
        out.extend_from_slice(&unit.to_be_bytes());
    }
    Some(())
}

#[derive(Clone, Copy, PartialEq)]
enum Token {
    Prefix,
    Suffix,
    Time,
    Exif,
    ApkName,
    ApkPackage,
    ApkVersion,
    ApkCode,
    Number {
        start: u64,
        digits: usize,
        padded: bool,
    },
}

enum Segment {
    Literal(Vec<u16>),
    Token(Token),
}

fn upper(unit: u16) -> u16 {
    if (b'a' as u16..=b'z' as u16).contains(&unit) {
        unit - 32
    } else {
        unit
    }
}

/// Match one token at `units[at] == '{'`, returning it and its unit length.
/// The alternatives cannot overlap (single letter, A-letter, or number), so
/// this direct parse is the regex's leftmost match; failure means the '{'
/// is literal and scanning resumes one unit later, as Regex.replace does.
fn token_at(units: &[u16], at: usize) -> Option<(Token, usize)> {
    let first = upper(*units.get(at + 1)?);
    let single = match first {
        c if c == 'P' as u16 => Some(Token::Prefix),
        c if c == 'S' as u16 => Some(Token::Suffix),
        c if c == 'T' as u16 => Some(Token::Time),
        c if c == 'E' as u16 => Some(Token::Exif),
        _ => None,
    };
    if let Some(token) = single {
        return (*units.get(at + 2)? == '}' as u16).then_some((token, 3));
    }
    if first == 'A' as u16 {
        let token = match upper(*units.get(at + 2)?) {
            c if c == 'N' as u16 => Token::ApkName,
            c if c == 'P' as u16 => Token::ApkPackage,
            c if c == 'V' as u16 => Token::ApkVersion,
            c if c == 'C' as u16 => Token::ApkCode,
            _ => return None,
        };
        return (*units.get(at + 3)? == '}' as u16).then_some((token, 4));
    }
    let mut pos = at + 1;
    let padded = first == 'Z' as u16;
    if padded {
        pos += 1;
    }
    let digits_start = pos;
    let mut start: u64 = 0;
    while pos < units.len() && (b'0' as u16..=b'9' as u16).contains(&units[pos]) {
        // At most 18 digits are accepted below, so this cannot overflow u64;
        // longer runs are still scanned to reject the whole token.
        if pos - digits_start < 18 {
            start = start * 10 + (units[pos] - '0' as u16) as u64;
        }
        pos += 1;
    }
    let digits = pos - digits_start;
    if !(1..=18).contains(&digits) || units.get(pos) != Some(&('}' as u16)) {
        return None;
    }
    Some((
        Token::Number {
            start,
            digits,
            padded,
        },
        pos - at + 1,
    ))
}

struct Template {
    segments: Vec<Segment>,
    needs_time: bool,
    needs_exif: bool,
    needs_apk: bool,
}

fn parse_template(units: &[u16]) -> Template {
    let mut template = Template {
        segments: Vec::new(),
        needs_time: false,
        needs_exif: false,
        needs_apk: false,
    };
    let mut literal: Vec<u16> = Vec::new();
    let mut at = 0;
    while at < units.len() {
        if units[at] == '{' as u16 {
            if let Some((token, len)) = token_at(units, at) {
                if !literal.is_empty() {
                    template
                        .segments
                        .push(Segment::Literal(std::mem::take(&mut literal)));
                }
                match token {
                    Token::Time => template.needs_time = true,
                    Token::Exif => template.needs_exif = true,
                    Token::ApkName | Token::ApkPackage | Token::ApkVersion | Token::ApkCode => {
                        template.needs_apk = true
                    }
                    _ => {}
                }
                template.segments.push(Segment::Token(token));
                at += len;
                continue;
            }
        }
        literal.push(units[at]);
        at += 1;
    }
    if !literal.is_empty() {
        template.segments.push(Segment::Literal(literal));
    }
    template
}

/// Kotlin `split`: last dot, only for files and only when not leading.
fn split_name(name: &[u16], is_directory: bool) -> (&[u16], &[u16]) {
    if !is_directory {
        if let Some(dot) = name.iter().rposition(|&u| u == '.' as u16) {
            if dot > 0 {
                return (&name[..dot], &name[dot..]);
            }
        }
    }
    (name, &[])
}

/// Kotlin `number`: start+index, optionally zero-padded to the wider of the
/// written digit count and the largest value reached in this batch.
fn number(start: u64, digits: usize, padded: bool, index: u64, count: u64) -> Vec<u16> {
    let value = start + index;
    let text = value.to_string();
    if !padded {
        return text.encode_utf16().collect();
    }
    let largest = start + count.saturating_sub(1);
    let width = digits.max(largest.to_string().len());
    let mut out = vec!['0' as u16; width.saturating_sub(text.len())];
    out.extend(text.encode_utf16());
    out
}

struct Item {
    name: Vec<u16>,
    is_directory: bool,
    time: Option<Vec<u16>>,
    exif: Option<Vec<u16>>,
    apk: Option<[Vec<u16>; 4]>,
}

fn push_capped(out: &mut Vec<u16>, units: &[u16], cap: usize) -> Option<()> {
    if out.len() + units.len() > cap {
        return None;
    }
    out.extend_from_slice(units);
    Some(())
}

/// Expand the template for one item. Token values are sanitised ('/' and
/// NUL become '_') and, in regex mode, quote-escaped exactly like
/// Matcher.quoteReplacement (backslash before '\' and '$'); literal text
/// is never touched.
fn expand(
    template: &Template,
    item: &Item,
    index: u64,
    count: u64,
    quote: bool,
) -> Option<Vec<u16>> {
    let (prefix, suffix) = split_name(&item.name, item.is_directory);
    let mut out: Vec<u16> = Vec::new();
    for segment in &template.segments {
        match segment {
            Segment::Literal(units) => push_capped(&mut out, units, MAX_EXPANDED)?,
            Segment::Token(token) => {
                let owned;
                let value: &[u16] = match token {
                    Token::Prefix => prefix,
                    Token::Suffix => suffix,
                    Token::Time => item.time.as_deref()?,
                    Token::Exif => item.exif.as_deref()?,
                    Token::ApkName => &item.apk.as_ref()?[0],
                    Token::ApkPackage => &item.apk.as_ref()?[1],
                    Token::ApkVersion => &item.apk.as_ref()?[2],
                    Token::ApkCode => &item.apk.as_ref()?[3],
                    Token::Number {
                        start,
                        digits,
                        padded,
                    } => {
                        owned = number(*start, *digits, *padded, index, count);
                        &owned
                    }
                };
                for &unit in value {
                    let unit = if unit == '/' as u16 || unit == 0 {
                        '_' as u16
                    } else {
                        unit
                    };
                    if quote && (unit == '\\' as u16 || unit == '$' as u16) {
                        push_capped(&mut out, &['\\' as u16], MAX_EXPANDED)?;
                    }
                    push_capped(&mut out, &[unit], MAX_EXPANDED)?;
                }
            }
        }
    }
    Some(out)
}

/// Kotlin String.replace(old, new): literal, left-to-right, non-overlapping,
/// inserted text is not rescanned. KMP keeps a long find over a long name
/// linear where the naive scan would be quadratic.
fn replace_literal(name: &[u16], find: &[u16], replacement: &[u16]) -> Option<Vec<u16>> {
    if find.is_empty() || find.len() > name.len() {
        return Some(name.to_vec());
    }
    let mut border = vec![0usize; find.len()];
    let mut len = 0;
    for i in 1..find.len() {
        while len > 0 && find[i] != find[len] {
            len = border[len - 1];
        }
        if find[i] == find[len] {
            len += 1;
        }
        border[i] = len;
    }
    let mut out: Vec<u16> = Vec::new();
    let mut matched = 0usize; // length of current partial match ending at i-1
    let mut copied = 0usize; // name[..copied] is already in out
    for i in 0..name.len() {
        while matched > 0 && name[i] != find[matched] {
            matched = border[matched - 1];
        }
        if name[i] == find[matched] {
            matched += 1;
        }
        if matched == find.len() {
            let start = i + 1 - find.len();
            push_capped(&mut out, &name[copied..start], MAX_NAME_OUT)?;
            push_capped(&mut out, replacement, MAX_NAME_OUT)?;
            copied = i + 1;
            matched = 0; // non-overlapping: restart after the match
        }
    }
    push_capped(&mut out, &name[copied..], MAX_NAME_OUT)?;
    Some(out)
}

fn batch(reader: &mut Reader) -> Option<Vec<u8>> {
    let mode = reader.u8()?;
    if mode > 2 {
        return None;
    }
    let flags = reader.u8()?;
    if flags & !0b111 != 0 {
        return None;
    }
    let n = reader.count(MAX_ITEMS)?;
    let template = parse_template(&reader.string()?);
    // A token whose precomputed field was not supplied is a packet/Kotlin
    // mismatch: fall back instead of silently expanding to empty.
    if (template.needs_time && flags & 1 == 0)
        || (template.needs_exif && flags & 2 == 0)
        || (template.needs_apk && flags & 4 == 0)
    {
        return None;
    }
    let find = if mode == 1 {
        reader.string()?
    } else {
        Vec::new()
    };
    if mode == 1 && find.is_empty() {
        return None; // Kotlin routes empty find to mode 0
    }
    let mut out = Vec::new();
    out.extend_from_slice(&(n as u32).to_be_bytes());
    for index in 0..n {
        let name = reader.string()?;
        let is_directory = match reader.u8()? {
            0 => false,
            1 => true,
            _ => return None,
        };
        let time = if flags & 1 != 0 {
            Some(reader.string()?)
        } else {
            None
        };
        let exif = if flags & 2 != 0 {
            Some(reader.string()?)
        } else {
            None
        };
        let apk = if flags & 4 != 0 {
            Some([
                reader.string()?,
                reader.string()?,
                reader.string()?,
                reader.string()?,
            ])
        } else {
            None
        };
        let item = Item {
            name,
            is_directory,
            time,
            exif,
            apk,
        };
        let expanded = expand(&template, &item, index as u64, n as u64, mode == 2)?;
        let result = if mode == 1 {
            replace_literal(&item.name, &find, &expanded)?
        } else {
            expanded
        };
        write_string(&mut out, &result)?;
    }
    reader.done().then_some(out)
}

fn ordered(reader: &mut Reader) -> Option<Vec<u8>> {
    let order = reader.u8()?;
    if order > 3 {
        return None;
    }
    let descending = match reader.u8()? {
        0 => false,
        1 => true,
        _ => return None,
    };
    let n = reader.count(MAX_ITEMS)?;
    let mut indices: Vec<u32> = (0..n as u32).collect();
    match order {
        0 => {
            if descending {
                indices.reverse();
            }
        }
        1 => {
            let mut keys = Vec::with_capacity(n);
            for _ in 0..n {
                keys.push(reader.string_bytes()?);
            }
            indices.sort_unstable_by(|&a, &b| {
                let cmp = keys[a as usize].cmp(keys[b as usize]);
                // Stable: equal keys keep input order even when descending,
                // because Kotlin reverses the comparator, not the list.
                if descending { cmp.reverse() } else { cmp }.then(a.cmp(&b))
            });
        }
        _ => {
            let mut keys = Vec::with_capacity(n);
            for _ in 0..n {
                keys.push(reader.i64()?);
            }
            indices.sort_unstable_by(|&a, &b| {
                let cmp = keys[a as usize].cmp(&keys[b as usize]);
                if descending { cmp.reverse() } else { cmp }.then(a.cmp(&b))
            });
        }
    }
    if !reader.done() {
        return None;
    }
    let mut out = Vec::with_capacity(n * 4);
    for index in indices {
        out.extend_from_slice(&index.to_be_bytes());
    }
    Some(out)
}

pub fn process(data: &[u8]) -> Option<Vec<u8>> {
    if data.len() > MAX_INPUT {
        return None;
    }
    let mut reader = Reader { data };
    match reader.u8()? {
        0 => batch(&mut reader),
        1 => ordered(&mut reader),
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn put_string(data: &mut Vec<u8>, units: &[u16]) {
        data.extend_from_slice(&(units.len() as u32).to_be_bytes());
        for unit in units {
            data.extend_from_slice(&unit.to_be_bytes());
        }
    }
    fn put_str(data: &mut Vec<u8>, s: &str) {
        put_string(data, &s.encode_utf16().collect::<Vec<_>>());
    }

    struct Row {
        name: Vec<u16>,
        dir: bool,
        time: &'static str,
        exif: &'static str,
        apk: [&'static str; 4],
    }
    fn row(name: &str) -> Row {
        Row {
            name: name.encode_utf16().collect(),
            dir: false,
            time: "",
            exif: "",
            apk: ["", "", "", ""],
        }
    }

    fn batch_packet(mode: u8, flags: u8, template: &str, find: &str, rows: &[Row]) -> Vec<u8> {
        let mut data = vec![0, mode, flags];
        data.extend_from_slice(&(rows.len() as u32).to_be_bytes());
        put_str(&mut data, template);
        if mode == 1 {
            put_str(&mut data, find);
        }
        for row in rows {
            put_string(&mut data, &row.name);
            data.push(row.dir as u8);
            if flags & 1 != 0 {
                put_str(&mut data, row.time);
            }
            if flags & 2 != 0 {
                put_str(&mut data, row.exif);
            }
            if flags & 4 != 0 {
                for field in row.apk {
                    put_str(&mut data, field);
                }
            }
        }
        data
    }

    fn names(out: &[u8]) -> Vec<String> {
        let mut reader = Reader { data: out };
        let n = reader.u32().unwrap() as usize;
        let result: Vec<String> = (0..n)
            .map(|_| String::from_utf16(&reader.string().unwrap()).unwrap())
            .collect();
        assert!(reader.done());
        result
    }
    fn expand(mode: u8, flags: u8, template: &str, find: &str, rows: &[Row]) -> Vec<String> {
        names(&process(&batch_packet(mode, flags, template, find, rows)).unwrap())
    }

    #[test]
    fn persian_prefix_suffix_and_split_edges() {
        let rows = [
            row("عکس تابستان.jpg"),
            row("گزارش.نهایی.pdf"),
            row(".پنهان"),
            row("بدون پسوند"),
            row("نقطه."),
            Row {
                dir: true,
                ..row("پوشه.من")
            },
        ];
        assert_eq!(
            expand(0, 0, "{P}-{z01}{S}", "", &rows),
            [
                "عکس تابستان-01.jpg",
                "گزارش.نهایی-02.pdf",
                ".پنهان-03",
                "بدون پسوند-04",
                "نقطه-05.",
                "پوشه.من-06",
            ]
        );
    }

    #[test]
    fn tokens_are_ascii_case_insensitive() {
        let mut r = row("a.txt");
        r.time = "20261229";
        r.exif = "20250101";
        r.apk = ["برنامه", "ir.example", "1.2", "42"];
        assert_eq!(
            expand(0, 7, "{p}{s}|{t}|{e}|{an}|{Ap}|{aV}|{ac}|{Z05}", "", &[r]),
            ["a.txt|20261229|20250101|برنامه|ir.example|1.2|42|05"]
        );
    }

    #[test]
    fn non_tokens_stay_literal_and_scanning_resumes() {
        let rows = [row("x.png")];
        for template in [
            "{X}",
            "{}",
            "{z}",
            "{Z}",
            "{1234567890123456789}",
            "{ANX}",
            "{A}",
            "{ P}",
            "{P }",
            "{P",
            "{z5x}",
            "{-1}",
            "{{",
            "}",
        ] {
            assert_eq!(expand(0, 0, template, "", &rows), [template], "{template}");
        }
        // The inner token of a failed outer brace still expands.
        assert_eq!(expand(0, 0, "{A{P}}", "", &rows), ["{Ax}"]);
        assert_eq!(expand(0, 0, "{{P}}", "", &rows), ["{x}"]);
        assert_eq!(expand(0, 0, "{P}{P}", "", &rows), ["xx"]);
    }

    #[test]
    fn number_padding_and_width_growth() {
        let five: Vec<Row> = (0..5).map(|_| row("a")).collect();
        assert_eq!(
            expand(0, 0, "{z98}", "", &five),
            ["098", "099", "100", "101", "102"]
        );
        assert_eq!(
            expand(0, 0, "{98}", "", &five),
            ["98", "99", "100", "101", "102"]
        );
        assert_eq!(
            expand(0, 0, "{z001}", "", &five),
            ["001", "002", "003", "004", "005"]
        );
        assert_eq!(
            expand(0, 0, "{0007}", "", &five),
            ["7", "8", "9", "10", "11"]
        );
        assert_eq!(expand(0, 0, "{z0}", "", &five), ["0", "1", "2", "3", "4"]);
        let three: Vec<Row> = (0..3).map(|_| row("a")).collect();
        assert_eq!(expand(0, 0, "{z9}", "", &three), ["09", "10", "11"]);
        // 18 digits is the regex maximum and fits a Java long with headroom.
        assert_eq!(
            expand(0, 0, "{999999999999999999}", "", &three),
            [
                "999999999999999999",
                "1000000000000000000",
                "1000000000000000001"
            ]
        );
        assert_eq!(
            expand(0, 0, "{z000000000000000001}", "", &three),
            [
                "000000000000000001",
                "000000000000000002",
                "000000000000000003"
            ]
        );
        // Two counters in one template advance together.
        assert_eq!(
            expand(0, 0, "{1}-{z10}", "", &three),
            ["1-10", "2-11", "3-12"]
        );
    }

    #[test]
    fn slash_and_nul_sanitised_only_inside_values() {
        let mut r = row("a/b.txt");
        r.apk = ["x/y\u{0}z", "", "", ""];
        assert_eq!(expand(0, 4, "../{P}|{AN}", "", &[r]), ["../a_b|x_y_z"]);
        // Literal template slash/NUL are the caller's responsibility.
        assert_eq!(expand(0, 0, "a/b\u{0}{P}", "", &[row("n")]), ["a/b\u{0}n"]);
    }

    #[test]
    fn plain_find_replace_is_literal_non_overlapping() {
        let rows = [row("aaaa.txt"), row("aaa"), row("سلام سلام"), row("abc")];
        assert_eq!(
            expand(1, 0, "X{1}", "aa", &rows),
            ["X1X1.txt", "X2a", "سلام سلام", "abc"]
        );
        assert_eq!(expand(1, 0, "{P}", "سلام", &rows)[2], "سلام سلام سلام سلام");
        // Replacement containing the find text is not rescanned.
        assert_eq!(expand(1, 0, "aa", "a", &[row("aa")]), ["aaaa"]);
        // Find longer than the name, and find with regex metacharacters.
        assert_eq!(expand(1, 0, "y", "abcdef", &[row("abc")]), ["abc"]);
        assert_eq!(expand(1, 0, "y", ".", &[row("a.b.c")]), ["aybyc"]);
        assert_eq!(expand(1, 0, "", "a", &[row("banana")]), ["bnn"]);
    }

    #[test]
    fn regex_mode_quotes_values_but_not_template_literal() {
        let mut r = row("a$b\\c.txt");
        r.apk = ["قیمت $5 \\ مسیر", "", "", ""];
        assert_eq!(
            expand(2, 4, "$1-{P}-{AN}-$\\", "", &[r]),
            ["$1-a\\$b\\\\c-قیمت \\$5 \\\\ مسیر-$\\"]
        );
    }

    #[test]
    fn missing_precomputed_fields_fall_back() {
        let rows = [row("a.txt")];
        assert!(process(&batch_packet(0, 0, "{T}", "", &rows)).is_none());
        assert!(process(&batch_packet(0, 1, "{E}", "", &rows)).is_none());
        assert!(process(&batch_packet(0, 3, "{AC}", "", &rows)).is_none());
        // Extra supplied fields are consumed and ignored.
        assert_eq!(expand(0, 7, "{P}", "", &rows), ["a"]);
        // Empty apk (Kotlin sends four empty strings) expands to empty.
        assert_eq!(expand(0, 4, "[{AN}{AP}{AV}{AC}]", "", &rows), ["[]"]);
    }

    #[test]
    fn utf16_units_preserved_including_lone_surrogates() {
        let mut r = row("😀.png");
        r.name = vec![0xD83D, 0xDE00, 0xD800, '.' as u16, 'p' as u16];
        let out = process(&batch_packet(0, 0, "{P}{S}", "", &[r])).unwrap();
        let mut reader = Reader { data: &out };
        assert_eq!(reader.u32(), Some(1));
        assert_eq!(
            reader.string().unwrap(),
            [0xD83D, 0xDE00, 0xD800, '.' as u16, 'p' as u16]
        );
    }

    #[test]
    fn large_batch_numbering() {
        let rows: Vec<Row> = (0..128).map(|i| row(&format!("عکس{i}.jpg"))).collect();
        let got = expand(0, 0, "IMG_{z001}{S}", "", &rows);
        assert_eq!(got[0], "IMG_001.jpg");
        assert_eq!(got[127], "IMG_128.jpg");
    }

    #[test]
    fn expansion_cap_falls_back_instead_of_allocating() {
        let template = "{P}".repeat(3000);
        let rows = [row(&"x".repeat(2000))];
        assert!(process(&batch_packet(0, 0, &template, "", &rows)).is_none());
    }

    fn order_packet(order: u8, descending: bool, keys: &[&str], values: &[i64]) -> Vec<u8> {
        let n = if order == 1 { keys.len() } else { values.len() };
        let mut data = vec![1, order, descending as u8];
        data.extend_from_slice(&(n as u32).to_be_bytes());
        if order == 1 {
            for key in keys {
                put_str(&mut data, key);
            }
        } else if order > 1 {
            for value in values {
                data.extend_from_slice(&value.to_be_bytes());
            }
        }
        data
    }
    fn indices(out: &[u8]) -> Vec<u32> {
        out.chunks_exact(4)
            .map(|c| u32::from_be_bytes(c.try_into().unwrap()))
            .collect()
    }

    #[test]
    fn ordering_stable_in_both_directions() {
        // Lowercase keys as Kotlin supplies them; equal keys keep input
        // order ascending AND descending (reversed comparator, stable sort).
        let keys = ["b", "a", "b", "a", "سلام", ""];
        assert_eq!(
            indices(&process(&order_packet(1, false, &keys, &[])).unwrap()),
            [5, 1, 3, 0, 2, 4]
        );
        assert_eq!(
            indices(&process(&order_packet(1, true, &keys, &[])).unwrap()),
            [4, 0, 2, 1, 3, 5]
        );
        let values = [10i64, -5, 10, 0, -5];
        assert_eq!(
            indices(&process(&order_packet(2, false, &[], &values)).unwrap()),
            [1, 4, 3, 0, 2]
        );
        assert_eq!(
            indices(&process(&order_packet(3, true, &[], &values)).unwrap()),
            [0, 2, 3, 1, 4]
        );
        // Current descending is a full reversal, equals included.
        assert_eq!(
            indices(&process(&order_packet(0, false, &[], &[0, 0, 0])).unwrap()),
            [0, 1, 2]
        );
        assert_eq!(
            indices(&process(&order_packet(0, true, &[], &[0, 0, 0])).unwrap()),
            [2, 1, 0]
        );
        assert_eq!(
            process(&order_packet(1, false, &[], &[])).unwrap(),
            Vec::<u8>::new()
        );
    }

    #[test]
    fn malformed_packets_never_return_partial_results() {
        let packet = batch_packet(1, 7, "{P}{T}", "a", &[row("سلام.txt")]);
        for end in 0..packet.len() {
            assert!(process(&packet[..end]).is_none(), "prefix {end}");
        }
        let mut trailing = packet.clone();
        trailing.push(0);
        assert!(process(&trailing).is_none());
        for (at, bad) in [(0, 2u8), (1, 3), (2, 8)] {
            let mut mutated = packet.clone();
            mutated[at] = bad;
            assert!(process(&mutated).is_none(), "byte {at}");
        }
        // isDirectory must be 0/1: it sits after header+template+find+name.
        let mut bad_dir = batch_packet(0, 0, "{P}", "", &[row("a")]);
        *bad_dir.last_mut().unwrap() = 2;
        assert!(process(&bad_dir).is_none());
        // Empty find in plain mode, oversized counts, bad order fields.
        assert!(process(&batch_packet(1, 0, "{P}", "", &[row("a")])).is_none());
        assert!(process(&[0, 0, 0, 255, 255, 255, 255]).is_none());
        assert!(process(&[1, 4, 0, 0, 0, 0, 0]).is_none());
        assert!(process(&[1, 1, 2, 0, 0, 0, 0]).is_none());
        assert!(process(&[]).is_none());
    }
}
