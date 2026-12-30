//! Op 108: bounded pure logic for settings and remote connections.
//!
//! Sources mirrored: `SettingsRepository.kt` (scalar defaults/validation in
//! `read*`, PRIVATE/HISTORY key sets, explorer-tab codec), `SettingsBackup.kt`
//! (export/import record classification), `RemoteModel.kt` (`RemotePaths`,
//! protocol defaults, display address of the *saved* values), `RemoteUri.kt`,
//! and the connection-editor save decisions in `RemoteScreen.kt`.
//! Already-native work is not duplicated: listing validation/sorting and
//! destination naming (`remote_inventory`), WebDAV listing parsing
//! (`webdav_listing`) and stream counting (`remote_stream`) stay there.
//! DataStore, JSON text, Android APIs and all UI stay in Kotlin.
//! No password, token or host-key value ever enters this packet: the
//! connection plan only returns whether the existing host key may be kept.
//!
//! Packet: little-endian i32/i64 fields; strings are i32 unit count followed
//! by UTF-16 code units, so Persian text and lone surrogates survive exactly.
//! `process(data, a, b)`: `a` is the mode, `b` is a sub-op for mode 8 only
//! and must be 0 otherwise. `None` always means "run the Kotlin original".
//!
//! Modes:
//! 0 backup export plan, 1 backup import plan, 2 settings-reset removal plan,
//! 3 effective scalar settings (defaults + validation + complex-string
//!   pass-through + action-layout source selection), 4 explorer-tabs decode,
//! 5 explorer-tabs encode, 6 remote path/URI batch, 7 connection save plan,
//! 8 protocol-switch port text (b=0) / port-field digit filter (b=1).
//!
//! Record modes (0, 1, 3) share one record shape:
//! name:string, kind:i32, flags:i32, i:i64, fbits:i64, s:string.
//! Kinds: 0 bool (i=0/1), 1 i32 (i), 2 i64 (i), 3 f32 (fbits low 32),
//! 4 f64 (fbits), 5 string (s), 6 other/unsupported. Flags bit 0 means
//! "JSON string" in mode 1 and "present" for complex strings in mode 3
//! output; every other flag bit is rejected.

type Units = Vec<u16>;

const MAX_INPUT: usize = 8 * 1024 * 1024;
const MAX_OUTPUT: usize = 16 * 1024 * 1024;
const MAX_RECORDS: usize = 100_000;
const MAX_UNITS: usize = 4_000_000;
const MAX_STRING: usize = 2_000_000;
const MAX_TABS_TEXT: usize = 1_000_000;
const MAX_PATH_OPS: usize = 50_000;
const MAX_SEGMENTS: usize = 65_536;
const MAX_CRUMBS: usize = 4_096;

fn u(s: &str) -> Units {
    s.encode_utf16().collect()
}

struct Reader<'a> {
    data: &'a [u8],
    at: usize,
    units: usize,
}

impl<'a> Reader<'a> {
    fn new(data: &'a [u8]) -> Self {
        Self { data, at: 0, units: 0 }
    }
    fn take(&mut self, n: usize) -> Option<&'a [u8]> {
        let end = self.at.checked_add(n)?;
        let slice = self.data.get(self.at..end)?;
        self.at = end;
        Some(slice)
    }
    fn i32(&mut self) -> Option<i32> {
        Some(i32::from_le_bytes(self.take(4)?.try_into().ok()?))
    }
    fn i64(&mut self) -> Option<i64> {
        Some(i64::from_le_bytes(self.take(8)?.try_into().ok()?))
    }
    fn string(&mut self) -> Option<Units> {
        let n = usize::try_from(self.i32()?).ok()?;
        if n > MAX_STRING {
            return None;
        }
        self.units = self.units.checked_add(n)?;
        if self.units > MAX_UNITS {
            return None;
        }
        let bytes = self.take(n.checked_mul(2)?)?;
        Some(
            bytes
                .chunks_exact(2)
                .map(|c| u16::from_le_bytes([c[0], c[1]]))
                .collect(),
        )
    }
    fn done(&self) -> bool {
        self.at == self.data.len()
    }
}

struct Writer {
    out: Vec<u8>,
}

impl Writer {
    fn new() -> Self {
        Self { out: Vec::new() }
    }
    fn i32(&mut self, v: i32) {
        self.out.extend_from_slice(&v.to_le_bytes());
    }
    fn i64(&mut self, v: i64) {
        self.out.extend_from_slice(&v.to_le_bytes());
    }
    fn string(&mut self, s: &[u16]) {
        self.i32(s.len() as i32);
        for unit in s {
            self.out.extend_from_slice(&unit.to_le_bytes());
        }
    }
    fn finish(self) -> Option<Vec<u8>> {
        (self.out.len() <= MAX_OUTPUT).then_some(self.out)
    }
}

#[derive(Clone, Debug, PartialEq)]
struct Record {
    name: Units,
    kind: i32,
    flags: i32,
    i: i64,
    fbits: i64,
    s: Units,
}

impl Record {
    fn new(name: &[u16], kind: i32) -> Self {
        Self { name: name.to_vec(), kind, flags: 0, i: 0, fbits: 0, s: Vec::new() }
    }
    fn bool(name: &str, v: bool) -> Self {
        let mut r = Self::new(&u(name), 0);
        r.i = i64::from(v);
        r
    }
    fn int(name: &str, v: i32) -> Self {
        let mut r = Self::new(&u(name), 1);
        r.i = i64::from(v);
        r
    }
    fn float(name: &str, v: f32) -> Self {
        let mut r = Self::new(&u(name), 3);
        r.fbits = i64::from(v.to_bits() as i32);
        r
    }
    fn text(name: &str, v: &[u16]) -> Self {
        let mut r = Self::new(&u(name), 5);
        r.s = v.to_vec();
        r
    }
}

fn read_records(r: &mut Reader) -> Option<Vec<Record>> {
    let count = usize::try_from(r.i32()?).ok()?;
    if count > MAX_RECORDS {
        return None;
    }
    let mut rows = Vec::with_capacity(count.min(4096));
    for _ in 0..count {
        let name = r.string()?;
        let kind = r.i32()?;
        let flags = r.i32()?;
        let i = r.i64()?;
        let fbits = r.i64()?;
        let s = r.string()?;
        if !(0..=6).contains(&kind) || flags & !1 != 0 {
            return None;
        }
        if kind == 0 && i != 0 && i != 1 {
            return None;
        }
        if kind == 1 && i32::try_from(i).is_err() {
            return None;
        }
        rows.push(Record { name, kind, flags, i, fbits, s });
    }
    Some(rows)
}

fn write_records(rows: &[Record]) -> Option<Vec<u8>> {
    let mut w = Writer::new();
    w.i32(i32::try_from(rows.len()).ok()?);
    for row in rows {
        w.string(&row.name);
        w.i32(row.kind);
        w.i32(row.flags);
        w.i64(row.i);
        w.i64(row.fbits);
        w.string(&row.s);
    }
    w.finish()
}

/// Map semantics of the Kotlin callers: a repeated name keeps its last value.
fn dedup_last(rows: Vec<Record>) -> Vec<Record> {
    let mut out: Vec<Record> = Vec::with_capacity(rows.len());
    for row in rows {
        if let Some(slot) = out.iter_mut().find(|r| r.name == row.name) {
            *slot = row;
        } else {
            out.push(row);
        }
    }
    out
}

fn find<'a>(rows: &'a [Record], name: &str) -> Option<&'a Record> {
    let key = u(name);
    rows.iter().rev().find(|r| r.name == key)
}

// Key tables, copied from SettingsRepository.Keys. Order inside each list is
// the Kotlin declaration order; membership is what matters here.
const BOOL_KEYS: &[&str] = &[
    "sort_desc", "dirs_first", "show_hidden", "dynamic_color", "pure_black",
    "colorful_icons", "haptics", "ui_sounds", "ui_sounds_in_silent",
    "thumbnails", "apk_icons", "show_date", "show_size", "use_24h",
    "wrap_names", "show_extensions", "double_back_exit", "icon_tap_selects",
    "keep_screen_on_tasks", "keep_modified_time", "secure_screen", "dual_pane",
    "trash_by_default", "root_access", "shizuku_access", "dhizuku_access",
    "verify_before_install", "install_with_root", "editor_wrap",
    "editor_line_numbers", "editor_whitespace", "editor_symbol_bar",
    "editor_auto_indent", "editor_auto_pairs", "editor_highlight_line",
    "editor_highlight_brackets", "editor_pinch_zoom", "editor_sticky_scroll",
    "editor_indent_guides", "editor_pin_line_numbers",
    "editor_cursor_animation", "editor_keep_screen_on", "reader_keep_screen_on",
    "app_lock", "persian_calendar",
];
const INT_KEYS: &[&str] = &["seed_color", "trash_auto_clean_days", "editor_tab_width", "explorer_tabs_active"];
const FLOAT_KEYS: &[&str] = &["text_scale", "editor_text_size"];
const STRING_KEYS: &[&str] = &[
    "sort_by", "folder_sorts", "theme_mode", "theme_style", "contrast",
    "corner_style", "icon_shape", "motion", "view_mode", "date_style",
    "size_units", "start_folder", "start_path", "conflict_choice",
    "ui_density", "open_defaults", "editor_theme", "apk_extract_dir",
    "apk_name_pattern", "rename_history", "recent_colors", "plugin_pins",
    "last_left", "last_right", "explorer_tabs", "run_commands",
    "reader_theme", "reader_spots", "reader_marks", "action_layout",
    "action_layout_single", "action_layout_dual", "lock_delay",
    "vault_lock_delay",
];
/// Never leaves the device in a backup (Keys.PRIVATE).
const PRIVATE_KEYS: &[&str] = &[
    "plugin_pins", "last_left", "last_right", "explorer_tabs",
    "explorer_tabs_active", "reader_spots", "app_lock", "lock_delay",
    "vault_lock_delay",
];
/// Kept across a settings reset (Keys.HISTORY).
const HISTORY_KEYS: &[&str] = &[
    "rename_history", "recent_colors", "plugin_pins", "last_left",
    "last_right", "explorer_tabs", "explorer_tabs_active", "reader_spots",
    "reader_marks", "app_lock", "lock_delay", "vault_lock_delay",
];

fn in_table(table: &[&str], name: &[u16]) -> bool {
    table.iter().any(|k| u(k) == name)
}

/// Mode 0: `exportBackup` + `SettingsBackup.encode` record plan.
/// Private keys are dropped, unsupported value kinds are dropped, unknown
/// keys are kept (the Kotlin encoder does not check known-ness on export),
/// and the result is sorted by name in UTF-16 unit order, which is Kotlin's
/// `toSortedMap` natural String order. Non-finite floats return `None` so
/// the Kotlin encoder keeps its exact failure behaviour.
fn backup_export(rows: Vec<Record>) -> Option<Vec<u8>> {
    let mut kept: Vec<Record> = Vec::new();
    for row in dedup_last(rows) {
        if in_table(PRIVATE_KEYS, &row.name) || row.kind == 6 || row.flags != 0 {
            if row.flags != 0 {
                return None;
            }
            continue;
        }
        match row.kind {
            3 if !f32::from_bits(row.fbits as u32).is_finite() => return None,
            4 if !f64::from_bits(row.fbits as u64).is_finite() => return None,
            _ => {}
        }
        kept.push(row);
    }
    kept.sort_by(|a, b| a.name.cmp(&b.name));
    write_records(&kept)
}

/// Mode 1: `importBackup` + `SettingsBackup.put` record plan.
/// Kotlin classifies each JSON primitive first: kind 0 = boolean value,
/// 2 = `longOrNull` value, 4 = `doubleOrNull` value, 5 = string content,
/// 6 = anything else; flags bit 0 = `isString`. This function then applies
/// the exact `put` rules: private and unknown names are skipped, a boolean
/// key needs a non-string boolean, an int key needs a non-string integral
/// value inside the i32 range, a float key needs a non-string finite number
/// (converted with the same narrowing `Double.toFloat` uses, so a huge
/// finite double becomes infinite exactly as in Kotlin), and a string key
/// needs a JSON string. Output records carry the target kind
/// (0 bool, 1 int, 3 float, 5 string), sorted by name; applying them in any
/// order yields the same DataStore state because names are unique.
fn backup_import(rows: Vec<Record>) -> Option<Vec<u8>> {
    let mut kept: Vec<Record> = Vec::new();
    for row in dedup_last(rows) {
        if in_table(PRIVATE_KEYS, &row.name) {
            continue;
        }
        let is_string = row.flags & 1 != 0;
        let mut out = Record::new(&row.name, 6);
        if in_table(BOOL_KEYS, &row.name) {
            if is_string || row.kind != 0 {
                continue;
            }
            out.kind = 0;
            out.i = row.i;
        } else if in_table(INT_KEYS, &row.name) {
            if is_string || row.kind != 2 || i32::try_from(row.i).is_err() {
                continue;
            }
            out.kind = 1;
            out.i = row.i;
        } else if in_table(FLOAT_KEYS, &row.name) {
            if is_string {
                continue;
            }
            let value = match row.kind {
                2 => row.i as f64,
                4 => f64::from_bits(row.fbits as u64),
                _ => continue,
            };
            if !(value as f32).is_finite() {
                continue;
            }
            out.kind = 3;
            out.fbits = i64::from((value as f32).to_bits() as i32);
        } else if in_table(STRING_KEYS, &row.name) {
            if !is_string || row.kind != 5 {
                continue;
            }
            out.kind = 5;
            out.s = row.s;
        } else {
            continue;
        }
        kept.push(out);
    }
    kept.sort_by(|a, b| a.name.cmp(&b.name));
    write_records(&kept)
}

/// Mode 2: `resetToDefaults` plan. Input is a count and that many key names
/// currently present; output is the indices to remove (everything that is
/// not history/private state). Indices, not names, so Kotlin removes the
/// exact `Preferences.Key` objects it already holds.
fn reset_plan(r: &mut Reader) -> Option<Vec<u8>> {
    let count = usize::try_from(r.i32()?).ok()?;
    if count > MAX_RECORDS {
        return None;
    }
    let mut remove: Vec<i32> = Vec::new();
    for index in 0..count {
        let name = r.string()?;
        if !in_table(HISTORY_KEYS, &name) {
            remove.push(i32::try_from(index).ok()?);
        }
    }
    if !r.done() {
        return None;
    }
    let mut w = Writer::new();
    w.i32(i32::try_from(remove.len()).ok()?);
    for index in remove {
        w.i32(index);
    }
    w.finish()
}

//
// Every default below is the fallback in SettingsRepository.read* (which, as
// the Kotlin comment notes, is what a fresh install actually gets), not the
// data-class default. A present value of the wrong kind returns None: the
// typed DataStore key would fail in Kotlin too, so the original path keeps
// that behaviour instead of silently substituting a default here.

enum Spec {
    Bool(&'static str, bool),
    Int(&'static str, i32),
    Float(&'static str, f32),
    Text(&'static str, &'static str),
    Enum(&'static str, &'static [&'static str], &'static str),
    /// AppearancePrefs.textScale: clamp 0.85..=1.3, snap to 0.05 steps.
    TextScale,
    /// EditorPrefs tab width: only 2, 4 or 8 survive, else 4.
    TabWidth,
    /// String-encoded maps decoded elsewhere in Kotlin; passed through with
    /// a present flag so the caller can rebuild the whole settings object
    /// from this one packet.
    Complex(&'static str),
}

const SORT_BY: &[&str] = &["NAME", "SIZE", "DATE", "TYPE"];
const THEME_MODE: &[&str] = &["SYSTEM", "LIGHT", "DARK"];
const THEME_STYLE: &[&str] = &[
    "TONAL_SPOT", "VIBRANT", "EXPRESSIVE", "RAINBOW", "FRUIT_SALAD",
    "CONTENT", "FIDELITY", "NEUTRAL", "MONOCHROME",
];
const CONTRAST: &[&str] = &["STANDARD", "MEDIUM", "HIGH"];
const CORNERS: &[&str] = &["SQUARE", "SOFT", "ROUND", "EXTRA"];
const ICON_SHAPE: &[&str] = &[
    "ROUNDED", "CIRCLE", "COOKIE", "CLOVER", "SUNNY", "GEM", "PUFFY", "ARCH",
];
const MOTION: &[&str] = &["EXPRESSIVE", "STANDARD", "REDUCED"];
const VIEW_MODE: &[&str] = &["LIST", "GRID"];
const DATE_STYLE: &[&str] = &["COMPACT", "ISO", "LONG", "RELATIVE"];
const SIZE_UNITS: &[&str] = &["BINARY", "DECIMAL"];
const START_FOLDER: &[&str] = &["HOME", "LAST", "CUSTOM"];
const CONFLICT: &[&str] = &["ASK", "KEEP_BOTH", "OVERWRITE", "SKIP"];
const LOCK_DELAY: &[&str] = &[
    "IMMEDIATELY", "SECONDS_30", "MINUTE_1", "MINUTES_5", "MINUTES_15",
];
const READER_THEME: &[&str] = &["PAPER", "SEPIA", "NIGHT"];
const UI_DENSITY: &[&str] = &["COMPACT", "COMFORTABLE", "LARGE"];

const SPECS: &[Spec] = &[
    Spec::Enum("sort_by", SORT_BY, "NAME"), Spec::Bool("sort_desc", false), Spec::Bool("dirs_first", true),
    Spec::Complex("folder_sorts"), Spec::Bool("show_hidden", false), Spec::Enum("theme_mode", THEME_MODE, "SYSTEM"),
    Spec::Bool("dynamic_color", false), Spec::Int("seed_color", 0xFF67_50A4u32 as i32), Spec::Enum("theme_style", THEME_STYLE, "TONAL_SPOT"), Spec::Enum("contrast", CONTRAST, "MEDIUM"),
    Spec::Bool("pure_black", false), Spec::TextScale, Spec::Enum("corner_style", CORNERS, "ROUND"),
    Spec::Enum("icon_shape", ICON_SHAPE, "ROUNDED"), Spec::Bool("colorful_icons", true), Spec::Enum("motion", MOTION, "EXPRESSIVE"),
    Spec::Bool("haptics", true), Spec::Bool("ui_sounds", false), Spec::Bool("ui_sounds_in_silent", true),
    Spec::Enum("view_mode", VIEW_MODE, "LIST"), Spec::Bool("thumbnails", true), Spec::Bool("apk_icons", true),
    Spec::Bool("show_date", true), Spec::Bool("show_size", true), Spec::Enum("date_style", DATE_STYLE, "COMPACT"),
    Spec::Bool("use_24h", true), Spec::Enum("size_units", SIZE_UNITS, "BINARY"), Spec::Bool("wrap_names", false),
    Spec::Bool("show_extensions", true), Spec::Bool("persian_calendar", true), Spec::Enum("start_folder", START_FOLDER, "HOME"),
    Spec::Text("start_path", ""), Spec::Bool("double_back_exit", true), Spec::Bool("icon_tap_selects", true),
    Spec::Bool("keep_screen_on_tasks", false), Spec::Enum("conflict_choice", CONFLICT, "ASK"), Spec::Bool("keep_modified_time", true),
    Spec::Bool("secure_screen", false), Spec::Bool("app_lock", false), Spec::Enum("lock_delay", LOCK_DELAY, "IMMEDIATELY"),
    Spec::Enum("vault_lock_delay", LOCK_DELAY, "MINUTE_1"), Spec::Bool("dual_pane", false), Spec::Bool("trash_by_default", true),
    Spec::Int("trash_auto_clean_days", 0), Spec::Bool("root_access", false), Spec::Bool("shizuku_access", false),
    Spec::Bool("dhizuku_access", false), Spec::Enum("ui_density", UI_DENSITY, "COMPACT"), Spec::Complex("open_defaults"), Spec::Bool("verify_before_install", true),
    Spec::Bool("install_with_root", true), Spec::Text("editor_theme", "auto"), Spec::Bool("editor_wrap", false),
    Spec::Bool("editor_line_numbers", true), Spec::Bool("editor_whitespace", false), Spec::Bool("editor_symbol_bar", true),
    Spec::Float("editor_text_size", 14.0), Spec::TabWidth, Spec::Bool("editor_auto_indent", true),
    Spec::Bool("editor_auto_pairs", true), Spec::Bool("editor_highlight_line", true), Spec::Bool("editor_highlight_brackets", true),
    Spec::Bool("editor_pinch_zoom", true), Spec::Bool("editor_sticky_scroll", false), Spec::Bool("editor_indent_guides", true),
    Spec::Bool("editor_pin_line_numbers", false), Spec::Bool("editor_cursor_animation", true), Spec::Bool("editor_keep_screen_on", false),
    Spec::Text("apk_extract_dir", ""), Spec::Text("apk_name_pattern", "{A}_{V}"), Spec::Complex("run_commands"),
    Spec::Enum("reader_theme", READER_THEME, "PAPER"), Spec::Bool("reader_keep_screen_on", true),
];

fn present<'a>(rows: &'a [Record], name: &str, kind: i32) -> Option<Option<&'a Record>> {
    match find(rows, name) {
        None => Some(None),
        Some(row) if row.kind == kind && row.flags == 0 => Some(Some(row)),
        Some(_) => None,
    }
}

/// Kotlin `Float.coerceIn(0.85f, 1.3f)`, then `round(v * 20) / 20` where
/// kotlin.math.round breaks ties to even. NaN propagates, as in Kotlin.
fn text_scale(value: f32) -> f32 {
    let clamped = if value < 0.85 {
        0.85
    } else if value > 1.3 {
        1.3
    } else {
        value
    };
    (clamped * 20.0).round_ties_even() / 20.0
}

fn effective_settings(rows: Vec<Record>) -> Option<Vec<u8>> {
    let rows = dedup_last(rows);
    let mut out: Vec<Record> = Vec::with_capacity(SPECS.len() + 1);
    for spec in SPECS {
        let record = match spec {
            Spec::Bool(name, default) => {
                let v = present(&rows, name, 0)?.map_or(*default, |r| r.i != 0);
                Record::bool(name, v)
            }
            Spec::Int(name, default) => {
                let v = present(&rows, name, 1)?.map_or(*default, |r| r.i as i32);
                Record::int(name, v)
            }
            Spec::Float(name, default) => {
                let v = present(&rows, name, 3)?
                    .map_or(*default, |r| f32::from_bits(r.fbits as u32));
                Record::float(name, v)
            }
            Spec::Text(name, default) => {
                let v = present(&rows, name, 5)?.map_or_else(|| u(default), |r| r.s.clone());
                Record::text(name, &v)
            }
            Spec::Enum(name, allowed, default) => {
                let raw = present(&rows, name, 5)?;
                let chosen = raw
                    .and_then(|r| allowed.iter().find(|a| u(a) == r.s).copied())
                    .unwrap_or(default);
                Record::text(name, &u(chosen))
            }
            Spec::TextScale => {
                let raw = present(&rows, "text_scale", 3)?
                    .map_or(1.0, |r| f32::from_bits(r.fbits as u32));
                Record::float("text_scale", text_scale(raw))
            }
            Spec::TabWidth => {
                let raw = present(&rows, "editor_tab_width", 1)?.map_or(4, |r| r.i as i32);
                Record::int("editor_tab_width", if [2, 4, 8].contains(&raw) { raw } else { 4 })
            }
            Spec::Complex(name) => {
                let raw = present(&rows, name, 5)?;
                let mut record = Record::text(name, raw.map_or(&[][..], |r| &r.s[..]));
                record.flags = i32::from(raw.is_some());
                record
            }
        };
        out.push(record);
    }
    // Action-layout source selection from read(): the pane-specific layout
    // wins, the legacy single key is the fallback. Note read() defaults
    // dual_pane to false here even though editActions defaults it to true;
    // that inconsistency is preserved, not "fixed".
    let dual = present(&rows, "dual_pane", 0)?.is_some_and(|r| r.i != 0);
    let specific = if dual { "action_layout_dual" } else { "action_layout_single" };
    let chosen = match present(&rows, specific, 5)? {
        Some(row) => Some(row),
        None => present(&rows, "action_layout", 5)?,
    };
    let mut action = Record::text("action_layout", chosen.map_or(&[][..], |r| &r.s[..]));
    action.flags = i32::from(chosen.is_some());
    out.push(action);
    write_records(&out)
}

//
// Whitespace and digit classes follow Kotlin Char.isWhitespace /
// Char.isDigit (the JVM definitions) for every unit that can plausibly
// appear in these fields. Units where the JVM and Rust definitions disagree
// are treated as "exotic": callers return None and Kotlin decides, rather
// than this module guessing.

fn is_kotlin_whitespace(unit: u16) -> bool {
    matches!(unit,
        0x0009..=0x000D | 0x0020 | 0x1680 | 0x2000..=0x2006 | 0x2008..=0x200A
        | 0x2028 | 0x2029 | 0x205F | 0x3000)
}

fn is_exotic_whitespace(unit: u16) -> bool {
    // JVM-whitespace but not Rust-whitespace (0x1C..0x1F) and the reverse
    // (0x85, 0xA0, 0x2007, 0x202F are Rust whitespace, JVM non-breaking).
    matches!(unit, 0x001C..=0x001F | 0x0085 | 0x00A0 | 0x2007 | 0x202F)
}

/// Kotlin String.trim(). None when an edge unit is exotic whitespace.
fn trim_units(s: &[u16]) -> Option<&[u16]> {
    let mut start = 0;
    let mut end = s.len();
    while start < end && is_kotlin_whitespace(s[start]) {
        start += 1;
    }
    while end > start && is_kotlin_whitespace(s[end - 1]) {
        end -= 1;
    }
    if (start < end && is_exotic_whitespace(s[start]))
        || (end > start && is_exotic_whitespace(s[end - 1]))
    {
        return None;
    }
    Some(&s[start..end])
}

/// Kotlin String.isBlank(). None when blankness hinges on exotic whitespace.
fn is_blank(s: &[u16]) -> Option<bool> {
    let mut exotic = false;
    for &unit in s {
        if is_exotic_whitespace(unit) {
            exotic = true;
        } else if !is_kotlin_whitespace(unit) {
            return Some(false);
        }
    }
    if exotic {
        None
    } else {
        Some(true)
    }
}

/// Decimal digit value for the BMP Nd blocks Char.isDigit accepts.
/// Supplementary-plane digits arrive as surrogate pairs; callers that meet
/// a surrogate return None and let Kotlin handle the field.
fn digit_value(unit: u16) -> Option<u32> {
    const BLOCKS: &[u16] = &[
        0x0030, 0x0660, 0x06F0, 0x07C0, 0x0966, 0x09E6, 0x0A66, 0x0AE6,
        0x0B66, 0x0BE6, 0x0C66, 0x0CE6, 0x0D66, 0x0DE6, 0x0E50, 0x0ED0,
        0x0F20, 0x1040, 0x1090, 0x17E0, 0x1810, 0x1946, 0x19D0, 0x1A80,
        0x1A90, 0x1B50, 0x1BB0, 0x1C40, 0x1C50, 0xA620, 0xA8D0, 0xA900,
        0xA9D0, 0xA9F0, 0xAA50, 0xABF0, 0xFF10,
    ];
    BLOCKS
        .iter()
        .find(|&&base| (base..base + 10).contains(&unit))
        .map(|&base| u32::from(unit - base))
}

/// Kotlin String.toLongOrNull()/toIntOrNull() shape: optional sign, then
/// one or more decimal digits (Unicode digits included, as on the JVM),
/// no surrounding whitespace, overflow is failure. The outer Option is
/// "cannot decide here" (surrogate present); the inner is parse success.
fn parse_long(s: &[u16]) -> Option<Option<i64>> {
    if s.iter().any(|&c| (0xD800..0xE000).contains(&c)) {
        return None;
    }
    let (negative, digits) = match s.first() {
        Some(0x2B) => (false, &s[1..]), // '+'
        Some(0x2D) => (true, &s[1..]),  // '-'
        _ => (false, s),
    };
    if digits.is_empty() {
        return Some(None);
    }
    let mut value: i64 = 0;
    for &unit in digits {
        let Some(digit) = digit_value(unit) else { return Some(None) };
        let digit = i64::from(digit);
        value = match value
            .checked_mul(10)
            .and_then(|v| if negative { v.checked_sub(digit) } else { v.checked_add(digit) })
        {
            Some(v) => v,
            None => return Some(None),
        };
    }
    Some(Some(value))
}

//
// Persisted form (SettingsRepository.encodeTabs/decodeTabs): one line per
// tab, fields joined by U+001F: id, URL-encoded left path, URL-encoded
// right path, active pane name. Decode keeps at most 32 lines and silently
// skips malformed ones; encode has no cap in Kotlin.

/// java.net.URLEncoder.encode(s, "UTF-8"): alphanumerics and ".-_*" pass,
/// space becomes '+', everything else is %XX of its UTF-8 bytes. A lone
/// surrogate becomes '?' first, matching Java's UTF-8 charset encoder.
fn url_encode(s: &[u16]) -> Units {
    const HEX: &[u8; 16] = b"0123456789ABCDEF";
    let mut bytes: Vec<u8> = Vec::with_capacity(s.len());
    let mut index = 0;
    while index < s.len() {
        let unit = s[index];
        let scalar: u32 = if (0xD800..0xDC00).contains(&unit) {
            match s.get(index + 1) {
                Some(&low) if (0xDC00..0xE000).contains(&low) => {
                    index += 1;
                    0x1_0000 + ((u32::from(unit) - 0xD800) << 10) + (u32::from(low) - 0xDC00)
                }
                _ => u32::from(b'?'),
            }
        } else if (0xDC00..0xE000).contains(&unit) {
            u32::from(b'?')
        } else {
            u32::from(unit)
        };
        index += 1;
        let mut buf = [0u8; 4];
        let ch = char::from_u32(scalar).unwrap_or('?');
        bytes.extend_from_slice(ch.encode_utf8(&mut buf).as_bytes());
    }
    let mut out: Units = Vec::with_capacity(bytes.len());
    for byte in bytes {
        match byte {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'.' | b'-' | b'_' | b'*' => {
                out.push(u16::from(byte));
            }
            b' ' => out.push(u16::from(b'+')),
            _ => {
                out.push(u16::from(b'%'));
                out.push(u16::from(HEX[usize::from(byte >> 4)]));
                out.push(u16::from(HEX[usize::from(byte & 0xF)]));
            }
        }
    }
    out
}

/// java.net.URLDecoder.decode(s, "UTF-8") for the strings encodeTabs can
/// produce. Anything outside that shape (raw non-ASCII, malformed percent
/// escape, malformed UTF-8) returns None so the Kotlin decoder, with its
/// per-line runCatching, keeps the exact final say.
fn url_decode(s: &[u16]) -> Option<Units> {
    fn hex(unit: u16) -> Option<u8> {
        match unit {
            0x30..=0x39 => Some((unit - 0x30) as u8),
            0x41..=0x46 => Some((unit - 0x41 + 10) as u8),
            0x61..=0x66 => Some((unit - 0x61 + 10) as u8),
            _ => None,
        }
    }
    let mut bytes: Vec<u8> = Vec::with_capacity(s.len());
    let mut index = 0;
    while index < s.len() {
        match s[index] {
            0x2B => bytes.push(b' '), // '+'
            0x25 => {
                // '%'
                let hi = hex(*s.get(index + 1)?)?;
                let lo = hex(*s.get(index + 2)?)?;
                bytes.push((hi << 4) | lo);
                index += 2;
            }
            unit if unit < 0x80 => bytes.push(unit as u8),
            _ => return None,
        }
        index += 1;
    }
    let text = std::str::from_utf8(&bytes).ok()?;
    Some(text.encode_utf16().collect())
}

struct Tab {
    id: i64,
    left: Units,
    right: Units,
    active: Units,
}

/// Mode 4 input: one string (the persisted explorer_tabs value).
/// Output: count, then per tab id:i64, left, right, active strings.
fn tabs_decode(r: &mut Reader) -> Option<Vec<u8>> {
    let text = r.string()?;
    if !r.done() || text.len() > MAX_TABS_TEXT {
        return None;
    }
    let mut tabs: Vec<Tab> = Vec::new();
    if !is_blank(&text)? {
        for line in text.split(|&c| c == 0x000A).take(32) {
            let parts: Vec<&[u16]> = line.split(|&c| c == 0x001F).collect();
            if parts.len() != 4 {
                continue;
            }
            let Some(id) = parse_long(parts[0])? else { continue };
            let (Some(left), Some(right)) = (url_decode(parts[1]), url_decode(parts[2]))
            else {
                // A malformed escape is skipped per-line in Kotlin, but a
                // raw non-ASCII field would be mangled by URLDecoder in
                // ways not mirrored here; defer the whole value instead.
                if parts[1].iter().chain(parts[2]).any(|&c| c >= 0x80) {
                    return None;
                }
                continue;
            };
            tabs.push(Tab { id, left, right, active: parts[3].to_vec() });
        }
    }
    let mut w = Writer::new();
    w.i32(i32::try_from(tabs.len()).ok()?);
    for tab in &tabs {
        w.i64(tab.id);
        w.string(&tab.left);
        w.string(&tab.right);
        w.string(&tab.active);
    }
    w.finish()
}

/// Mode 5 input: count, then per tab id:i64, left, right, active strings.
/// Output: one string, the persisted form.
fn tabs_encode(r: &mut Reader) -> Option<Vec<u8>> {
    let count = usize::try_from(r.i32()?).ok()?;
    if count > MAX_RECORDS {
        return None;
    }
    let mut lines: Vec<Units> = Vec::with_capacity(count.min(4096));
    for _ in 0..count {
        let id = r.i64()?;
        let left = r.string()?;
        let right = r.string()?;
        let active = r.string()?;
        let mut line = u(&id.to_string());
        line.push(0x001F);
        line.extend(url_encode(&left));
        line.push(0x001F);
        line.extend(url_encode(&right));
        line.push(0x001F);
        line.extend(active);
        lines.push(line);
    }
    if !r.done() {
        return None;
    }
    let mut joined: Units = Vec::new();
    for (index, line) in lines.iter().enumerate() {
        if index > 0 {
            joined.push(0x000A);
        }
        joined.extend(line);
        if joined.len() > MAX_TABS_TEXT {
            return None;
        }
    }
    let mut w = Writer::new();
    w.string(&joined);
    w.finish()
}

//
// RemotePaths and RemoteUri, batched so one call can plan a whole breadcrumb
// row, a pending-upload name list, or a set of navigation targets. Listing
// validation and display sorting are already native (remote_inventory) and
// are not repeated here.
//
// Input: count, then per item op:i32, flags:i32, s1:string, s2:string.
// Flags bit 0 = s2 is present (only meaningful for op 13).
// Output: count, then per item status:i32 (0 ok, 1 invalid/null),
// value:i32 (boolean payload for ops 5 and 14, else 0), string count, then
// that many strings.
// Ops: 0 normalize, 1 name, 2 parent, 3 join, 4 breadcrumbs, 5 validChild,
// 6 commandPath, 7 checkedChild, 8 uriParse, 9 uriOf, 10 uriParent,
// 11 uriChild, 12 uriName, 13 uriDisplay, 14 isRemote.

fn normalize(path: &[u16]) -> Option<Units> {
    let mut stack: Vec<&[u16]> = Vec::new();
    for part in path.split(|&c| c == 0x2F || c == 0x5C) {
        // '/' and '\\' are both separators; empty and "." parts drop out.
        if part.is_empty() || part == [0x2E] {
            continue;
        }
        if part == [0x2E, 0x2E] {
            stack.pop();
        } else {
            if stack.len() >= MAX_SEGMENTS {
                return None;
            }
            stack.push(part);
        }
    }
    let mut out: Units = vec![0x2F];
    for (index, part) in stack.iter().enumerate() {
        if index > 0 {
            out.push(0x2F);
        }
        out.extend_from_slice(part);
    }
    Some(out)
}

fn path_name(path: &[u16]) -> Option<Units> {
    let normalized = normalize(path)?;
    let at = normalized.iter().rposition(|&c| c == 0x2F).unwrap_or(0);
    Some(normalized[at + 1..].to_vec())
}

fn path_parent(path: &[u16]) -> Option<Units> {
    let normalized = normalize(path)?;
    if normalized == [0x2F] {
        return Some(normalized);
    }
    let at = normalized.iter().rposition(|&c| c == 0x2F).unwrap_or(0);
    if at == 0 {
        Some(vec![0x2F])
    } else {
        Some(normalized[..at].to_vec())
    }
}

fn path_join(dir: &[u16], child: &[u16]) -> Option<Units> {
    let base = normalize(dir)?;
    let mut combined = base.clone();
    if base != [0x2F] {
        combined.push(0x2F);
    }
    combined.extend_from_slice(child);
    normalize(&combined)
}

fn breadcrumbs(path: &[u16]) -> Option<Vec<Units>> {
    let normalized = normalize(path)?;
    let mut out: Vec<Units> = vec![vec![0x2F]];
    if normalized == [0x2F] {
        return Some(out);
    }
    let mut current: Units = Vec::new();
    let mut total = 1usize;
    for segment in normalized[1..].split(|&c| c == 0x2F) {
        if out.len() > MAX_CRUMBS {
            return None;
        }
        current.push(0x2F);
        current.extend_from_slice(segment);
        total = total.checked_add(current.len())?;
        if total > MAX_UNITS {
            return None;
        }
        out.push(current.clone());
    }
    Some(out)
}

fn valid_child(name: &[u16]) -> bool {
    !name.is_empty()
        && name.len() <= 4096
        && name != [0x2E]
        && name != [0x2E, 0x2E]
        && !name.iter().any(|&c| matches!(c, 0x2F | 0x5C | 0x0000 | 0x000D | 0x000A))
}

fn command_path(path: &[u16]) -> Option<Option<Units>> {
    if path.iter().any(|&c| matches!(c, 0x0000 | 0x000D | 0x000A)) {
        return Some(None);
    }
    normalize(path).map(Some)
}

const REMOTE_SCHEME: &[u16] = &[0x72, 0x65, 0x6D, 0x6F, 0x74, 0x65, 0x3A, 0x2F, 0x2F];

fn uri_parse(uri: &[u16]) -> Option<Option<(Units, Units)>> {
    if !uri.starts_with(REMOTE_SCHEME) {
        return Some(None);
    }
    let rest = &uri[REMOTE_SCHEME.len()..];
    let slash = rest.iter().position(|&c| c == 0x2F);
    let id = match slash {
        Some(at) => &rest[..at],
        None => rest,
    };
    if id.is_empty() {
        return Some(None);
    }
    let raw_path: &[u16] = match slash {
        Some(at) => &rest[at..],
        None => &[0x2F],
    };
    Some(Some((id.to_vec(), normalize(raw_path)?)))
}

fn uri_of(id: &[u16], path: &[u16]) -> Option<Option<Units>> {
    if id.is_empty() || id.contains(&0x2F) {
        return Some(None);
    }
    let mut out: Units = REMOTE_SCHEME.to_vec();
    out.extend_from_slice(id);
    out.extend(normalize(path)?);
    Some(Some(out))
}

struct PathResult {
    status: i32,
    value: i32,
    strings: Vec<Units>,
}

impl PathResult {
    fn ok(strings: Vec<Units>) -> Self {
        Self { status: 0, value: 0, strings }
    }
    fn invalid() -> Self {
        Self { status: 1, value: 0, strings: Vec::new() }
    }
    fn boolean(v: bool) -> Self {
        Self { status: 0, value: i32::from(v), strings: Vec::new() }
    }
}

fn path_op(op: i32, flags: i32, s1: &[u16], s2: &[u16]) -> Option<PathResult> {
    let result = match op {
        0 => PathResult::ok(vec![normalize(s1)?]),
        1 => PathResult::ok(vec![path_name(s1)?]),
        2 => PathResult::ok(vec![path_parent(s1)?]),
        3 => PathResult::ok(vec![path_join(s1, s2)?]),
        4 => PathResult::ok(breadcrumbs(s1)?),
        5 => PathResult::boolean(valid_child(s1)),
        6 => match command_path(s1)? {
            Some(path) => PathResult::ok(vec![path]),
            None => PathResult::invalid(),
        },
        7 => {
            if valid_child(s2) {
                PathResult::ok(vec![path_join(s1, s2)?])
            } else {
                PathResult::invalid()
            }
        }
        8 => match uri_parse(s1)? {
            Some((id, path)) => PathResult::ok(vec![id, path]),
            None => PathResult::invalid(),
        },
        9 => match uri_of(s1, s2)? {
            Some(uri) => PathResult::ok(vec![uri]),
            None => PathResult::invalid(),
        },
        10 => match uri_parse(s1)? {
            Some((id, path)) if path != [0x2F] => match uri_of(&id, &path_parent(&path)?)? {
                Some(uri) => PathResult::ok(vec![uri]),
                None => PathResult::invalid(),
            },
            _ => PathResult::invalid(),
        },
        11 => match uri_parse(s1)? {
            Some((id, path)) => match uri_of(&id, &path_join(&path, s2)?)? {
                Some(uri) => PathResult::ok(vec![uri]),
                None => PathResult::invalid(),
            },
            None => PathResult::invalid(),
        },
        12 => match uri_parse(s1)? {
            Some((_, path)) => PathResult::ok(vec![path_name(&path)?]),
            None => PathResult::invalid(),
        },
        13 => match uri_parse(s1)? {
            Some((id, path)) => {
                let label: &[u16] = if flags & 1 != 0 {
                    s2
                } else {
                    &id[..id.len().min(8)]
                };
                let mut display = label.to_vec();
                display.push(0x3A); // ':'
                display.extend(path);
                PathResult::ok(vec![display])
            }
            // RemoteUri.display returns the input unchanged when unparsable.
            None => PathResult::ok(vec![s1.to_vec()]),
        },
        14 => PathResult::boolean(s1.starts_with(REMOTE_SCHEME)),
        _ => return None,
    };
    Some(result)
}

fn remote_paths(r: &mut Reader) -> Option<Vec<u8>> {
    let count = usize::try_from(r.i32()?).ok()?;
    if count > MAX_PATH_OPS {
        return None;
    }
    let mut results: Vec<PathResult> = Vec::with_capacity(count.min(4096));
    for _ in 0..count {
        let op = r.i32()?;
        let flags = r.i32()?;
        if flags & !1 != 0 {
            return None;
        }
        let s1 = r.string()?;
        let s2 = r.string()?;
        results.push(path_op(op, flags, &s1, &s2)?);
    }
    if !r.done() {
        return None;
    }
    let mut w = Writer::new();
    w.i32(i32::try_from(results.len()).ok()?);
    for result in &results {
        w.i32(result.status);
        w.i32(result.value);
        w.i32(i32::try_from(result.strings.len()).ok()?);
        for s in &result.strings {
            w.string(s);
        }
    }
    w.finish()
}

//
// RemoteProtocol order: FTP, FTPS, SFTP, SMB, WEBDAV, WEBDAVS, SAF, VAULT.
// The editor only offers the first six; SAF/VAULT still appear in stored
// connections, so the plan accepts them and flags what it cannot render
// (the SAF display address needs java.net.URI and stays in Kotlin).

const PROTOCOL_NAMES: &[&str] = &[
    "FTP", "FTPS", "SFTP", "SMB", "WEBDAV", "WEBDAVS", "SAF", "VAULT",
];
const PROTOCOL_PORTS: &[i32] = &[21, 21, 22, 445, 80, 443, 0, 0];

fn protocol_label(protocol: usize) -> Units {
    // The chip label special-cases the two WebDAV spellings.
    match protocol {
        4 => u("WebDAV"),
        5 => u("WebDAVS"),
        _ => u(PROTOCOL_NAMES[protocol]),
    }
}

/// Mode 7 input: protocol, anonymous, hasExisting, existingProtocol,
/// existingPort (all i32), then strings name, host, portText, folder,
/// username, existingHost. The password is never sent; Kotlin keeps it and
/// merges it into the saved connection itself.
/// Output: enabled, keepHostKey, displayValid, unencrypted, ssh,
/// effectivePort (all i32), then strings name, host, username, initialPath,
/// displayAddress, label. Values are the ones the editor's save handler
/// would store, including its quirks: a blank name falls back to the raw
/// (untrimmed) host text, the folder is not trimmed here because the text
/// field already trims on every edit, and the host key survives only when
/// host, port and protocol are all unchanged.
fn connection_plan(r: &mut Reader) -> Option<Vec<u8>> {
    let protocol = usize::try_from(r.i32()?).ok()?;
    let anonymous = r.i32()?;
    let has_existing = r.i32()?;
    let existing_protocol = r.i32()?;
    let existing_port = r.i32()?;
    if protocol >= PROTOCOL_NAMES.len() || !(0..=1).contains(&anonymous) || !(0..=1).contains(&has_existing) {
        return None;
    }
    let name = r.string()?;
    let host = r.string()?;
    let port_text = r.string()?;
    let folder = r.string()?;
    let username = r.string()?;
    let existing_host = r.string()?;
    if !r.done() {
        return None;
    }
    let default_port = PROTOCOL_PORTS[protocol];
    let effective_port = match parse_long(&port_text)? {
        Some(v) => i32::try_from(v).unwrap_or(default_port),
        None => default_port,
    };
    let host_trimmed = trim_units(&host)?.to_vec();
    let username_trimmed = trim_units(&username)?.to_vec();
    let saved_name = if is_blank(&name)? { host.clone() } else { name };
    let initial_raw: &[u16] = if is_blank(&folder)? { &[0x2F] } else { &folder };
    let initial_path = normalize(initial_raw)?;
    let keep_host_key = has_existing == 1
        && existing_host == host_trimmed
        && existing_port == effective_port
        && existing_protocol == protocol as i32;
    // displayAddress of the saved values; SAF needs URI parsing in Kotlin.
    let display_valid = protocol != 6;
    let mut display: Units = Vec::new();
    if display_valid {
        display.extend(u(&PROTOCOL_NAMES[protocol].to_lowercase()));
        display.extend(u("://"));
        if anonymous == 0 && !is_blank(&username_trimmed)? {
            display.extend(&username_trimmed);
            display.push(0x40); // '@'
        }
        display.extend(&host_trimmed);
        if effective_port != default_port {
            display.push(0x3A); // ':'
            display.extend(u(&effective_port.to_string()));
        }
    }
    let mut w = Writer::new();
    w.i32(i32::from(!is_blank(&host)?));
    w.i32(i32::from(keep_host_key));
    w.i32(i32::from(display_valid));
    w.i32(i32::from(matches!(protocol, 0 | 4))); // FTP / WEBDAV warning
    w.i32(i32::from(protocol == 2)); // SFTP offers the SSH terminal
    w.i32(effective_port);
    w.string(&saved_name);
    w.string(&host_trimmed);
    w.string(&username_trimmed);
    w.string(&initial_path);
    w.string(&display);
    w.string(&protocol_label(protocol));
    w.finish()
}

/// Mode 8, b=0: protocol chip switch. Input oldProtocol, newProtocol,
/// portText string; output one string, the new port text. The port only
/// follows the protocol when it still shows the old protocol's default.
/// Mode 8, b=1: port text-field filter, `port.filter(Char::isDigit).take(5)`.
/// Input one string, output one string.
fn port_text(r: &mut Reader, sub_op: i32) -> Option<Vec<u8>> {
    let mut w = Writer::new();
    match sub_op {
        0 => {
            let old = usize::try_from(r.i32()?).ok()?;
            let new = usize::try_from(r.i32()?).ok()?;
            if old >= PROTOCOL_NAMES.len() || new >= PROTOCOL_NAMES.len() {
                return None;
            }
            let current = r.string()?;
            if !r.done() {
                return None;
            }
            let next = if current == u(&PROTOCOL_PORTS[old].to_string()) {
                u(&PROTOCOL_PORTS[new].to_string())
            } else {
                current
            };
            w.string(&next);
        }
        1 => {
            let typed = r.string()?;
            if !r.done() || typed.iter().any(|&c| (0xD800..0xE000).contains(&c)) {
                return None;
            }
            let filtered: Units = typed
                .into_iter()
                .filter(|&c| digit_value(c).is_some())
                .take(5)
                .collect();
            w.string(&filtered);
        }
        _ => return None,
    }
    w.finish()
}

pub fn process(data: &[u8], a: i32, b: i32) -> Option<Vec<u8>> {
    if data.len() > MAX_INPUT || (a != 8 && b != 0) {
        return None;
    }
    let mut r = Reader::new(data);
    match a {
        0 => {
            let rows = read_records(&mut r)?;
            if !r.done() {
                return None;
            }
            backup_export(rows)
        }
        1 => {
            let rows = read_records(&mut r)?;
            if !r.done() {
                return None;
            }
            backup_import(rows)
        }
        2 => reset_plan(&mut r),
        3 => {
            let rows = read_records(&mut r)?;
            if !r.done() {
                return None;
            }
            effective_settings(rows)
        }
        4 => tabs_decode(&mut r),
        5 => tabs_encode(&mut r),
        6 => remote_paths(&mut r),
        7 => connection_plan(&mut r),
        8 => port_text(&mut r, b),
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn pack_records(rows: &[Record]) -> Vec<u8> {
        write_records(rows).unwrap()
    }

    fn unpack_records(bytes: &[u8]) -> Vec<Record> {
        let mut r = Reader::new(bytes);
        let rows = read_records(&mut r).unwrap();
        assert!(r.done());
        rows
    }

    fn rec(name: &str, kind: i32) -> Record {
        Record::new(&u(name), kind)
    }

    fn text_rec(name: &str, value: &str) -> Record {
        Record::text(name, &u(value))
    }

    fn find_rec<'a>(rows: &'a [Record], name: &str) -> &'a Record {
        rows.iter().find(|r| r.name == u(name)).unwrap()
    }

    #[test]
    fn export_sorts_drops_private_and_other_keeps_unknown_and_persian() {
        let mut unknown = text_rec("آینده_کلید", "مقدار فارسی");
        unknown.flags = 0;
        let rows = vec![
            text_rec("theme_mode", "DARK"),
            Record::bool("app_lock", true),        // private
            text_rec("last_left", "/storage"),     // private
            rec("mystery_blob", 6),                // unsupported kind
            Record::int("seed_color", -12345),
            unknown,
            Record::bool("show_hidden", true),
            text_rec("theme_mode", "LIGHT"),       // duplicate: last wins
        ];
        let out = unpack_records(&process(&pack_records(&rows), 0, 0).unwrap());
        let names: Vec<Units> = out.iter().map(|r| r.name.clone()).collect();
        assert_eq!(
            names,
            vec![u("seed_color"), u("show_hidden"), u("theme_mode"), u("آینده_کلید")]
        );
        assert_eq!(find_rec(&out, "theme_mode").s, u("LIGHT"));
        assert_eq!(find_rec(&out, "آینده_کلید").s, u("مقدار فارسی"));
        assert_eq!(find_rec(&out, "seed_color").i, -12345);
    }

    #[test]
    fn export_rejects_non_finite_floats_to_fallback() {
        let mut nan = rec("text_scale", 3);
        nan.fbits = i64::from(f32::NAN.to_bits() as i32);
        assert_eq!(process(&pack_records(&[nan]), 0, 0), None);
        let mut inf = rec("future_double", 4);
        inf.fbits = f64::INFINITY.to_bits() as i64;
        assert_eq!(process(&pack_records(&[inf]), 0, 0), None);
        let mut ok = rec("future_double", 4);
        ok.fbits = 1.5f64.to_bits() as i64;
        assert_eq!(unpack_records(&process(&pack_records(&[ok]), 0, 0).unwrap()).len(), 1);
    }

    #[test]
    fn import_applies_put_rules_exactly() {
        let mut bool_ok = Record::bool("show_hidden", true);
        bool_ok.flags = 0;
        let mut bool_as_string = text_rec("dirs_first", "true");
        bool_as_string.flags = 1; // JSON string: rejected for a boolean key
        let mut int_ok = rec("trash_auto_clean_days", 2);
        int_ok.i = 30;
        let mut int_too_big = rec("editor_tab_width", 2);
        int_too_big.i = i64::from(i32::MAX) + 1;
        let mut int_fraction = rec("seed_color", 4);
        int_fraction.fbits = 1.0f64.to_bits() as i64; // longOrNull was null
        let mut float_from_int = rec("text_scale", 2);
        float_from_int.i = 2;
        let mut float_huge = rec("editor_text_size", 4);
        float_huge.fbits = 1e300f64.to_bits() as i64; // finite double, invalid float
        let mut string_ok = text_rec("start_path", "/حافظه/گزارش‌ها");
        string_ok.flags = 1;
        let mut string_wrong = rec("theme_mode", 2);
        string_wrong.i = 3;
        let mut private = Record::bool("app_lock", true);
        private.flags = 0;
        let mut unknown = text_rec("not_a_setting", "x");
        unknown.flags = 1;
        let rows = vec![
            bool_ok, bool_as_string, int_ok, int_too_big, int_fraction,
            float_from_int, float_huge, string_ok, string_wrong, private,
            unknown,
        ];
        let out = unpack_records(&process(&pack_records(&rows), 1, 0).unwrap());
        let names: Vec<Units> = out.iter().map(|r| r.name.clone()).collect();
        assert_eq!(
            names,
            vec![
                u("show_hidden"), u("start_path"),
                u("text_scale"), u("trash_auto_clean_days"),
            ]
        );
        assert_eq!(find_rec(&out, "show_hidden").i, 1);
        assert_eq!(find_rec(&out, "trash_auto_clean_days").kind, 1);
        assert_eq!(find_rec(&out, "text_scale").fbits, i64::from(2.0f32.to_bits() as i32));
        assert_eq!(find_rec(&out, "start_path").s, u("/حافظه/گزارش‌ها"));
    }

    #[test]
    fn import_rejects_non_finite_and_string_numbers() {
        for value in [f64::INFINITY, f64::NEG_INFINITY, -1e300, 1e300] {
            let mut item = rec("editor_text_size", 4);
            item.fbits = value.to_bits() as i64;
            assert!(unpack_records(&process(&pack_records(&[item]), 1, 0).unwrap()).is_empty());
        }
        let mut nan = rec("text_scale", 4);
        nan.fbits = f64::NAN.to_bits() as i64;
        assert!(unpack_records(&process(&pack_records(&[nan]), 1, 0).unwrap()).is_empty());
        let mut string_number = rec("seed_color", 2);
        string_number.i = 7;
        string_number.flags = 1;
        assert!(unpack_records(&process(&pack_records(&[string_number]), 1, 0).unwrap()).is_empty());
    }

    #[test]
    fn reset_plan_keeps_history_only() {
        let mut w = Writer::new();
        let names = ["theme_mode", "rename_history", "app_lock", "show_hidden", "reader_marks"];
        w.i32(names.len() as i32);
        for name in names {
            w.string(&u(name));
        }
        let out = process(&w.out, 2, 0).unwrap();
        let mut r = Reader::new(&out);
        assert_eq!(r.i32(), Some(2));
        assert_eq!(r.i32(), Some(0));
        assert_eq!(r.i32(), Some(3));
        assert!(r.done());
    }

    #[test]
    fn effective_defaults_for_empty_store() {
        let out = unpack_records(&process(&pack_records(&[]), 3, 0).unwrap());
        assert_eq!(out.len(), SPECS.len() + 1);
        assert_eq!(find_rec(&out, "sort_by").s, u("NAME"));
        assert_eq!(find_rec(&out, "dirs_first").i, 1);
        assert_eq!(find_rec(&out, "dynamic_color").i, 0);
        assert_eq!(find_rec(&out, "seed_color").i, i64::from(0xFF67_50A4u32 as i32));
        assert_eq!(find_rec(&out, "theme_style").s, u("TONAL_SPOT"));
        assert_eq!(find_rec(&out, "contrast").s, u("MEDIUM"));
        assert_eq!(find_rec(&out, "text_scale").fbits, i64::from(1.0f32.to_bits() as i32));
        assert_eq!(find_rec(&out, "ui_density").s, u("COMPACT"));
        assert_eq!(find_rec(&out, "vault_lock_delay").s, u("MINUTE_1"));
        assert_eq!(find_rec(&out, "lock_delay").s, u("IMMEDIATELY"));
        assert_eq!(find_rec(&out, "editor_tab_width").i, 4);
        assert_eq!(find_rec(&out, "apk_name_pattern").s, u("{A}_{V}"));
        assert_eq!(find_rec(&out, "folder_sorts").flags, 0);
        assert_eq!(find_rec(&out, "action_layout").flags, 0);
    }

    #[test]
    fn effective_validates_enums_tab_width_and_text_scale() {
        let rows = vec![
            text_rec("theme_mode", "DARK"),
            text_rec("theme_mode", "PURPLE"), // last wins, invalid -> default
            text_rec("view_mode", "GRID"),
            Record::int("editor_tab_width", 3),
            Record::float("text_scale", 1.13),
            Record::float("editor_text_size", 99.0), // raw on read, no clamp
            text_rec("start_path", "  /مسیر فارسی  "),
        ];
        let out = unpack_records(&process(&pack_records(&rows), 3, 0).unwrap());
        assert_eq!(find_rec(&out, "theme_mode").s, u("SYSTEM"));
        assert_eq!(find_rec(&out, "view_mode").s, u("GRID"));
        assert_eq!(find_rec(&out, "editor_tab_width").i, 4);
        assert_eq!(
            f32::from_bits(find_rec(&out, "text_scale").fbits as u32),
            1.15
        );
        assert_eq!(
            f32::from_bits(find_rec(&out, "editor_text_size").fbits as u32),
            99.0
        );
        assert_eq!(find_rec(&out, "start_path").s, u("  /مسیر فارسی  "));
    }

    #[test]
    fn text_scale_clamps_and_rounds_ties_to_even() {
        assert_eq!(text_scale(0.5), 0.85);
        assert_eq!(text_scale(2.0), 1.3);
        assert_eq!(text_scale(1.025), 1.0); // 20.5 -> 20 (even), as kotlin.math.round
        assert_eq!(text_scale(1.075), 1.1); // 21.5 -> 22 (even)
        assert!(text_scale(f32::NAN).is_nan());
    }

    #[test]
    fn effective_action_layout_source_selection() {
        let legacy = vec![text_rec("action_layout", "legacy")];
        let out = unpack_records(&process(&pack_records(&legacy), 3, 0).unwrap());
        assert_eq!(find_rec(&out, "action_layout").s, u("legacy"));
        assert_eq!(find_rec(&out, "action_layout").flags, 1);

        let dual = vec![
            Record::bool("dual_pane", true),
            text_rec("action_layout", "legacy"),
            text_rec("action_layout_single", "single"),
            text_rec("action_layout_dual", "dual"),
        ];
        let out = unpack_records(&process(&pack_records(&dual), 3, 0).unwrap());
        assert_eq!(find_rec(&out, "action_layout").s, u("dual"));

        // dual_pane absent reads as false, so the single layout wins.
        let single = vec![
            text_rec("action_layout", "legacy"),
            text_rec("action_layout_single", "single"),
            text_rec("action_layout_dual", "dual"),
        ];
        let out = unpack_records(&process(&pack_records(&single), 3, 0).unwrap());
        assert_eq!(find_rec(&out, "action_layout").s, u("single"));
    }

    #[test]
    fn effective_wrong_kind_defers_to_kotlin() {
        let rows = vec![Record::int("show_hidden", 1)];
        assert_eq!(process(&pack_records(&rows), 3, 0), None);
        // Unknown keys of any kind are ignored, not an error.
        let rows = vec![rec("some_future_key", 6), Record::bool("show_hidden", true)];
        let out = unpack_records(&process(&pack_records(&rows), 3, 0).unwrap());
        assert_eq!(find_rec(&out, "show_hidden").i, 1);
    }
}

#[cfg(test)]
mod tests_remote {
    use super::*;

    fn one_string_packet(s: &[u16]) -> Vec<u8> {
        let mut w = Writer::new();
        w.string(s);
        w.out
    }

    fn read_one_string(bytes: &[u8]) -> Units {
        let mut r = Reader::new(bytes);
        let s = r.string().unwrap();
        assert!(r.done());
        s
    }

    fn tabs_packet(tabs: &[(i64, &str, &str, &str)]) -> Vec<u8> {
        let mut w = Writer::new();
        w.i32(tabs.len() as i32);
        for (id, left, right, active) in tabs {
            w.i64(*id);
            w.string(&u(left));
            w.string(&u(right));
            w.string(&u(active));
        }
        w.out
    }

    #[test]
    fn tabs_round_trip_persian_spaces_and_reserved() {
        let tabs = [
            (7i64, "/storage/گزارش روزانه", "/storage/a+b%c", "LEFT"),
            (-3, "/a b/~tilde", "", "RIGHT"),
        ];
        let encoded = read_one_string(&process(&tabs_packet(&tabs), 5, 0).unwrap());
        // URLEncoder shape: space '+', '+' and '%' escaped, '~' escaped.
        let text = String::from_utf16(&encoded).unwrap();
        assert!(text.contains("%2Fstorage%2Fa%2Bb%25c"), "{text}");
        assert!(text.contains("%2Fa+b%2F%7Etilde"), "{text}");
        let decoded = process(&one_string_packet(&encoded), 4, 0).unwrap();
        let mut r = Reader::new(&decoded);
        assert_eq!(r.i32(), Some(2));
        assert_eq!(r.i64(), Some(7));
        assert_eq!(r.string().unwrap(), u("/storage/گزارش روزانه"));
        assert_eq!(r.string().unwrap(), u("/storage/a+b%c"));
        assert_eq!(r.string().unwrap(), u("LEFT"));
        assert_eq!(r.i64(), Some(-3));
        assert_eq!(r.string().unwrap(), u("/a b/~tilde"));
        assert_eq!(r.string().unwrap(), u(""));
        assert_eq!(r.string().unwrap(), u("RIGHT"));
        assert!(r.done());
    }

    #[test]
    fn tabs_decode_skips_bad_lines_caps_32_and_blank_is_empty() {
        let mut lines: Vec<String> = vec![
            "not-a-tab".into(),
            "x\u{1f}%2Fa\u{1f}%2Fb\u{1f}LEFT".into(),      // bad id
            "1\u{1f}%zz\u{1f}%2Fb\u{1f}LEFT".into(),       // bad escape
            "2\u{1f}%2F%D8%B3\u{1f}%2Fb\u{1f}RIGHT".into(), // one Persian letter
        ];
        for id in 10..50 {
            lines.push(format!("{id}\u{1f}%2Fa\u{1f}%2Fb\u{1f}LEFT"));
        }
        let text = lines.join("\n");
        let out = process(&one_string_packet(&u(&text)), 4, 0).unwrap();
        let mut r = Reader::new(&out);
        // First 32 lines only: 1 good from the head + ids 10..=37.
        assert_eq!(r.i32(), Some(29));
        assert_eq!(r.i64(), Some(2));
        assert_eq!(r.string().unwrap(), u("/س"));

        let out = process(&one_string_packet(&u("  \n\t ")), 4, 0).unwrap();
        assert_eq!(out, vec![0, 0, 0, 0]);
        // Raw non-ASCII in an encoded field defers to Kotlin.
        let raw = "1\u{1f}/سلام\u{1f}%2Fb\u{1f}LEFT";
        assert_eq!(process(&one_string_packet(&u(raw)), 4, 0), None);
    }

    #[test]
    fn tabs_encode_lone_surrogate_becomes_question_mark() {
        let mut w = Writer::new();
        w.i32(1);
        w.i64(1);
        w.string(&[0x2F, 0xD800, 0x61]); // "/<lone>a"
        w.string(&u("/b"));
        w.string(&u("LEFT"));
        let encoded = read_one_string(&process(&w.out, 5, 0).unwrap());
        assert_eq!(String::from_utf16(&encoded).unwrap(), "1\u{1f}%2F%3Fa\u{1f}%2Fb\u{1f}LEFT");
    }

    fn path_batch(ops: &[(i32, i32, &str, &str)]) -> Vec<PathResult> {
        let mut w = Writer::new();
        w.i32(ops.len() as i32);
        for (op, flags, s1, s2) in ops {
            w.i32(*op);
            w.i32(*flags);
            w.string(&u(s1));
            w.string(&u(s2));
        }
        let out = process(&w.out, 6, 0).unwrap();
        let mut r = Reader::new(&out);
        let count = r.i32().unwrap();
        let mut results = Vec::new();
        for _ in 0..count {
            let status = r.i32().unwrap();
            let value = r.i32().unwrap();
            let n = r.i32().unwrap();
            let mut strings = Vec::new();
            for _ in 0..n {
                strings.push(r.string().unwrap());
            }
            results.push(PathResult { status, value, strings });
        }
        assert!(r.done());
        results
    }

    #[test]
    fn remote_paths_normalize_name_parent_join_breadcrumbs() {
        let results = path_batch(&[
            (0, 0, "//a/./b/../c\\d/", ""),
            (0, 0, "", ""),
            (0, 0, "/../../x", ""),
            (1, 0, "/a/گزارش.txt", ""),
            (1, 0, "/", ""),
            (2, 0, "/a/b", ""),
            (2, 0, "/a", ""),
            (2, 0, "/", ""),
            (3, 0, "/", "a/b"),
            (3, 0, "/a", "../b"),
            (4, 0, "/a/ب/c", ""),
            (4, 0, "/", ""),
        ]);
        let first: Vec<Units> = results.iter().map(|r| r.strings[0].clone()).collect();
        assert_eq!(
            first,
            vec![
                u("/a/c/d"), u("/"), u("/x"), u("گزارش.txt"), u(""),
                u("/a"), u("/"), u("/"), u("/a/b"), u("/b"),
                u("/"), u("/"),
            ]
        );
        assert_eq!(
            results[10].strings,
            vec![u("/"), u("/a"), u("/a/ب"), u("/a/ب/c")]
        );
    }

    #[test]
    fn remote_paths_child_and_command_validation() {
        let results = path_batch(&[
            (5, 0, "گزارش روزانه", ""),
            (5, 0, "..", ""),
            (5, 0, "a/b", ""),
            (5, 0, "", ""),
            (6, 0, "/a//b", ""),
            (6, 0, "/a\nb", ""),
            (7, 0, "/a", "b c"),
            (7, 0, "/a", "../escape"),
        ]);
        assert_eq!(results[0].value, 1);
        assert_eq!(results[1].value, 0);
        assert_eq!(results[2].value, 0);
        assert_eq!(results[3].value, 0);
        assert_eq!(results[4].strings, vec![u("/a/b")]);
        assert_eq!(results[5].status, 1);
        assert_eq!(results[6].strings, vec![u("/a/b c")]);
        assert_eq!(results[7].status, 1);
        // validChild length cap is part of the Kotlin rule.
        let long = "x".repeat(4097);
        assert_eq!(path_batch(&[(5, 0, &long, "")])[0].value, 0);
    }

    #[test]
    fn remote_uri_parse_of_parent_child_display() {
        let results = path_batch(&[
            (8, 0, "remote://conn-1/a//b/../c", ""),
            (8, 0, "remote://conn-1", ""),
            (8, 0, "remote:///a", ""),
            (8, 0, "/local/path", ""),
            (9, 0, "conn-1", "a/b"),
            (9, 0, "bad/id", "/a"),
            (10, 0, "remote://c/a/b", ""),
            (10, 0, "remote://c/", ""),
            (11, 0, "remote://c/a", "گزارش"),
            (12, 0, "remote://c/a/فایل.txt", ""),
            (13, 1, "remote://abcdefghij/a", "سرور خانه"),
            (13, 0, "remote://abcdefghij/a", ""),
            (13, 0, "not-remote", ""),
            (14, 0, "remote://c/a", ""),
            (14, 0, "Remote://c/a", ""),
        ]);
        assert_eq!(results[0].strings, vec![u("conn-1"), u("/a/c")]);
        assert_eq!(results[1].strings, vec![u("conn-1"), u("/")]);
        assert_eq!(results[2].status, 1);
        assert_eq!(results[3].status, 1);
        assert_eq!(results[4].strings, vec![u("remote://conn-1/a/b")]);
        assert_eq!(results[5].status, 1);
        assert_eq!(results[6].strings, vec![u("remote://c/a")]);
        assert_eq!(results[7].status, 1);
        assert_eq!(results[8].strings, vec![u("remote://c/a/گزارش")]);
        assert_eq!(results[9].strings, vec![u("فایل.txt")]);
        assert_eq!(results[10].strings, vec![u("سرور خانه:/a")]);
        assert_eq!(results[11].strings, vec![u("abcdefgh:/a")]);
        assert_eq!(results[12].strings, vec![u("not-remote")]);
        assert_eq!(results[13].value, 1);
        assert_eq!(results[14].value, 0);
    }

    #[allow(clippy::too_many_arguments)]
    fn connection(
        protocol: i32, anonymous: i32, has_existing: i32,
        existing_protocol: i32, existing_port: i32,
        name: &str, host: &str, port: &str, folder: &str,
        username: &str, existing_host: &str,
    ) -> Option<(Vec<i32>, Vec<Units>)> {
        let mut w = Writer::new();
        for v in [protocol, anonymous, has_existing, existing_protocol, existing_port] {
            w.i32(v);
        }
        for s in [name, host, port, folder, username, existing_host] {
            w.string(&u(s));
        }
        let out = process(&w.out, 7, 0)?;
        let mut r = Reader::new(&out);
        let ints: Vec<i32> = (0..6).map(|_| r.i32().unwrap()).collect();
        let strings: Vec<Units> = (0..6).map(|_| r.string().unwrap()).collect();
        assert!(r.done());
        Some((ints, strings))
    }

    #[test]
    fn connection_plan_save_decisions_and_display() {
        // SFTP, blank name, padded host/username, custom port, folder set,
        // existing connection identical after trimming: host key survives.
        let (ints, strings) = connection(
            2, 0, 1, 2, 2222, "  ", " example.com ", "2222",
            "/home/ناصر", " nasser ", "example.com",
        )
        .unwrap();
        assert_eq!(ints, vec![1, 1, 1, 0, 1, 2222]);
        assert_eq!(strings[0], u(" example.com ")); // raw host, editor quirk
        assert_eq!(strings[1], u("example.com"));
        assert_eq!(strings[2], u("nasser"));
        assert_eq!(strings[3], u("/home/ناصر"));
        assert_eq!(strings[4], u("sftp://nasser@example.com:2222"));
        assert_eq!(strings[5], u("SFTP"));
    }

    #[test]
    fn connection_plan_defaults_anonymous_and_host_key_invalidation() {
        // WebDAV, anonymous, unparsable port -> default 80, no port shown,
        // unencrypted warning, blank folder -> root, host changed -> no key.
        let (ints, strings) = connection(
            4, 1, 1, 4, 80, "خانه", "dav.local", "abc", "", "ignored", "old.local",
        )
        .unwrap();
        assert_eq!(ints, vec![1, 0, 1, 1, 0, 80]);
        assert_eq!(strings[3], u("/"));
        assert_eq!(strings[4], u("webdav://dav.local"));
        assert_eq!(strings[5], u("WebDAV"));

        // Blank host disables save; SAF display is left to Kotlin.
        let (ints, strings) = connection(6, 0, 0, 0, 0, "", "  ", "0", "", "", "").unwrap();
        assert_eq!(ints[0], 0);
        assert_eq!(ints[2], 0);
        assert!(strings[4].is_empty());

        // Port overflow and sign-only text fall back to the default, while
        // Unicode digits parse as they do on the JVM.
        let (ints, _) = connection(0, 0, 0, 0, 0, "n", "h", "9999999999", "", "", "").unwrap();
        assert_eq!(ints[5], 21);
        let (ints, _) = connection(0, 0, 0, 0, 0, "n", "h", "۲۱۲۱", "", "", "").unwrap();
        assert_eq!(ints[5], 2121);
    }

    #[test]
    fn port_switch_and_digit_filter() {
        let mut w = Writer::new();
        w.i32(2); // SFTP, default 22 shown
        w.i32(3); // -> SMB
        w.string(&u("22"));
        assert_eq!(read_one_string(&process(&w.out, 8, 0).unwrap()), u("445"));

        let mut w = Writer::new();
        w.i32(2);
        w.i32(3);
        w.string(&u("2222")); // custom port survives the switch
        assert_eq!(read_one_string(&process(&w.out, 8, 0).unwrap()), u("2222"));

        // Digit filter keeps Unicode digits, drops the rest, caps at five.
        let out = process(&one_string_packet(&u("a2۲b2x22 9")), 8, 1).unwrap();
        assert_eq!(read_one_string(&out), u("2۲222"));
    }

    #[test]
    fn invalid_packets_and_caps_fall_back() {
        assert_eq!(process(&[], 0, 0), None);
        assert_eq!(process(&[0, 0, 0, 0], 99, 0), None);
        assert_eq!(process(&[0, 0, 0, 0], 0, 1), None); // b only for mode 8
        assert_eq!(process(&vec![0u8; MAX_INPUT + 1], 0, 0), None);
        // Trailing bytes are rejected.
        let mut packet = write_records(&[]).unwrap();
        packet.push(0);
        assert_eq!(process(&packet, 0, 0), None);
        // Record count over cap.
        let mut w = Writer::new();
        w.i32(MAX_RECORDS as i32 + 1);
        assert_eq!(process(&w.out, 0, 0), None);
        // String length over cap.
        let mut w = Writer::new();
        w.i32(1);
        w.i32(MAX_STRING as i32 + 1);
        assert_eq!(process(&w.out, 6, 0), None);
        // Unknown path op and bad flags.
        let mut w = Writer::new();
        w.i32(1);
        w.i32(42);
        w.i32(0);
        w.string(&u("/a"));
        w.string(&u(""));
        assert_eq!(process(&w.out, 6, 0), None);
        // Bad boolean payload and bad kind.
        let mut bad = Record::bool("show_hidden", true);
        bad.i = 2;
        assert_eq!(process(&pack_records_pub(&[bad]), 0, 0), None);
    }

    fn pack_records_pub(rows: &[Record]) -> Vec<u8> {
        write_records(rows).unwrap()
    }

    #[test]
    fn whitespace_and_blank_rules() {
        assert_eq!(trim_units(&u("  سلام\t")), Some(&u("سلام")[..]));
        assert_eq!(is_blank(&u(" \u{3000}")), Some(true));
        assert_eq!(is_blank(&u(" x ")), Some(false));
        assert_eq!(is_blank(&u("\u{00A0}")), None); // exotic: Kotlin decides
        assert_eq!(parse_long(&u("+42")), Some(Some(42)));
        assert_eq!(parse_long(&u("-9223372036854775808")), Some(Some(i64::MIN)));
        assert_eq!(parse_long(&u("9223372036854775808")), Some(None));
        assert_eq!(parse_long(&u(" 42")), Some(None));
        assert_eq!(parse_long(&u("")), Some(None));
    }
}
