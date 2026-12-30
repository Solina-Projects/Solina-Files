//! Op 103: pure planning for folder sync (mode 0) and archive walking
//! (mode 1). No I/O in either mode; Kotlin keeps enumeration, hashing,
//! permissions, canonical/symlink checks, staging, publishing and UI.
//! `None` always means "use the existing Kotlin logic", including for
//! inputs Kotlin would reject, so error behaviour is unchanged.
//!
//! Not duplicated: `sync_plan.rs` (one classified row, kept for the
//! tryPlanSync JNI path/fallback), `sync_snapshot.rs` (local inventory
//! and hashing), `sync_record.rs` (history/checkpoint codec) and
//! `archive_tree.rs` (display tree/order/selection matching). Mode 0
//! moves the rest of `SyncPlanner.calculate`: path union, Java UTF-16
//! sort, relative-path validation, alias blocking, blocked-ancestor
//! propagation, content equality, history classification, action
//! decision and totals. Kotlin still supplies each path's folded alias
//! key (NFC + lowercase(Locale.ROOT); exact folding needs JVM Unicode
//! tables, the same split archive_tree::order uses). Mode 1 replays
//! `ArchiveWalk.accept`'s pure decisions over a whole header list:
//! caps, unsafe-path rejection, normalization, duplicates, selection
//! filtering/target mapping and the size budget, stopping at the same
//! entry the streaming sink would. Kotlin still does every filesystem
//! check and write when consuming the plan.
//!
//! Packets: fixed-width little-endian records; strings are a u32
//! code-unit count plus little-endian UTF-16 units (Persian, ZWNJ and
//! lone surrogates preserved). All counts/lengths capped pre-allocation.

use std::collections::{HashMap, HashSet};

const MAX_PACKET: usize = 32 * 1024 * 1024;

// ---- shared caps (mirroring the Kotlin constants they replace) ----
const SYNC_MAX_ENTRIES: usize = 50_000; // SyncPlanner.MAX_ENTRIES, per side
const SYNC_MAX_HISTORY: usize = 100_000;
const SYNC_MAX_PATH_CHARS: usize = 4_000_000; // per side; union cap is 2x
const SYNC_MAX_DEPTH: usize = 64;
const SYNC_MAX_NAME: usize = 4096;
const SYNC_MAX_FOLDED: usize = 8192; // folding can expand a path (e.g. İ)
const SYNC_MAX_SHA: usize = 256;

const ARC_MAX_ENTRIES: usize = 50_000; // ArchiveWalk.MAX_ENTRIES
const ARC_MAX_INPUT: usize = 100_000;
const ARC_MAX_NAMES: usize = 4_000_000;
const ARC_MAX_PATH: usize = 4096;
const ARC_MAX_SLASHES: usize = 64;
const ARC_MAX_FILE: i64 = 4 << 30;
const ARC_MAX_TOTAL: i64 = 8 << 30;
const ARC_MAX_SELECTION: usize = 50_000;
const ARC_MAX_SELECTION_UNITS: usize = 4_000_000;

// Wire kinds/actions are SyncKind/SyncAction ordinals; never reorder.
const KIND_FILE: u8 = 0;
const KIND_DIR: u8 = 1;
const KIND_UNSAFE: u8 = 2;
const ACT_SKIP: u8 = 0;
const ACT_UPLOAD: u8 = 1;
const ACT_DOWNLOAD: u8 = 2;
const ACT_DELETE_LOCAL: u8 = 3;
const ACT_DELETE_REMOTE: u8 = 4;
const ACT_CREATE_LOCAL: u8 = 5;
const ACT_CREATE_REMOTE: u8 = 6;
const ACT_CONFLICT: u8 = 7;
const ACT_BLOCKED: u8 = 8;
const ACT_KEEP: u8 = 9;

// Archive verdicts.
const V_LIST: u8 = 0; // listing mode: keep as an index entry, no data
const V_DATA: u8 = 1; // verify/extract: stream this entry's bytes
const V_DIR: u8 = 2; // verify/extract: directory completes (mkdir in Kotlin)
const V_SKIP_EMPTY: u8 = 3; // empty normalized path, directory: ignored
const V_SKIP_UNSELECTED: u8 = 4; // selection target is null
const V_LIMIT: u8 = 5; // terminal: Kotlin limit()
const V_REJECT: u8 = 6; // terminal: Kotlin reject()

pub fn process(data: &[u8], a: i32, b: i32) -> Option<Vec<u8>> {
    if data.len() > MAX_PACKET {
        return None;
    }
    match a {
        0 => sync_plan(data, b),
        1 => archive_plan(data, b),
        _ => None,
    }
}

// ---------------------------------------------------------------- reader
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
    fn u8(&mut self) -> Option<u8> { Some(self.take(1)?[0]) }
    fn u16(&mut self) -> Option<u16> { Some(u16::from_le_bytes(self.take(2)?.try_into().ok()?)) }
    fn u32(&mut self) -> Option<u32> { Some(u32::from_le_bytes(self.take(4)?.try_into().ok()?)) }
    fn i64(&mut self) -> Option<i64> { Some(i64::from_le_bytes(self.take(8)?.try_into().ok()?)) }
    fn count(&mut self, max: usize) -> Option<usize> {
        let n = self.u32()? as usize;
        (n <= max).then_some(n)
    }
    /// UTF-16 code units, preserved exactly (lone surrogates included).
    fn units(&mut self, max: usize) -> Option<Vec<u16>> {
        let n = self.count(max)?;
        let bytes = self.take(n.checked_mul(2)?)?;
        Some(
            bytes
                .chunks_exact(2)
                .map(|p| u16::from_le_bytes([p[0], p[1]]))
                .collect(),
        )
    }
    fn end(&self) -> bool {
        self.at == self.data.len()
    }
}

fn put_u32(out: &mut Vec<u8>, v: u32) { out.extend_from_slice(&v.to_le_bytes()); }
fn put_i32(out: &mut Vec<u8>, v: i32) { out.extend_from_slice(&v.to_le_bytes()); }
fn put_i64(out: &mut Vec<u8>, v: i64) { out.extend_from_slice(&v.to_le_bytes()); }
fn put_units(out: &mut Vec<u8>, s: &[u16]) {
    put_u32(out, s.len() as u32);
    for &c in s {
        out.extend_from_slice(&c.to_le_bytes());
    }
}

// ================================================================ mode 0
// Input:
//   u32 nLocal, u32 nRemote, u32 nHistory
//   then nLocal + nRemote + nHistory records, each:
//     path: units, folded: units (empty for history rows),
//     kind u8, shaPresent u8, reserved u16, size i64, modified i64,
//     sha: units (only when shaPresent; Kotlin packs it for files only)
// b: direction (0 upload, 1 download, 2 two-way) | mirrorDeletes << 8
// Output:
//   u32 rows, u32 matched, u32 writes, u32 conflicts, u32 blocked,
//   i64 uploadBytes, i64 downloadBytes, i64 deleteLocalBytes,
//   i64 deleteRemoteBytes, u32 actionCounts[10]
//   then rows in Java String (UTF-16 unit) sorted path order, each 36 B:
//     i32 localIndex, i32 remoteIndex, i32 historyIndex (-1 = absent),
//     u8 action, u8 historyState, u16 flags, u16 depth, u16 reserved,
//     i64 transferBytes, i64 reserved
// flags: 1 blocked-self, 2 alias-blocked, 4 blocked-ancestor, 8 equal
// content, 16 resolvable conflict (both sides files), 32 history present.
// historyState: 0 none, 1 local changed, 2 remote changed, 3 both, 4 neither.

struct SyncRow {
    path: Vec<u16>,
    folded: Vec<u16>,
    kind: u8,
    size: i64,
    sha: Option<Vec<u16>>,
}

impl SyncRow {
    /// SyncEntry.sameContent: timestamps never imply equality.
    fn same_content(&self, other: &SyncRow) -> bool {
        self.kind == other.kind
            && match self.kind {
                KIND_FILE => {
                    self.size == other.size
                        && self.sha.is_some()
                        && self.sha == other.sha
                }
                KIND_DIR => true,
                _ => false, // UNSAFE is never equal to anything
            }
    }
}

fn read_sync_rows(
    r: &mut Reader,
    n: usize,
    folded_required: bool,
) -> Option<Vec<SyncRow>> {
    let mut rows = Vec::with_capacity(n);
    let mut seen: HashSet<Vec<u16>> = HashSet::with_capacity(n);
    let mut chars = 0usize;
    for _ in 0..n {
        let path = r.units(SYNC_MAX_NAME)?;
        let folded = r.units(SYNC_MAX_FOLDED)?;
        let kind = r.u8()?;
        let sha_present = r.u8()?;
        if r.u16()? != 0 || kind > KIND_UNSAFE || sha_present > 1 {
            return None;
        }
        let size = r.i64()?;
        let _modified = r.i64()?; // packed for parity; never decides equality
        let sha = if sha_present == 1 {
            Some(r.units(SYNC_MAX_SHA)?)
        } else {
            None
        };
        if folded_required && folded.is_empty() {
            return None;
        }
        // A duplicate path in one side is a malformed packet.
        if !seen.insert(path.clone()) {
            return None;
        }
        chars = chars.checked_add(path.len())?;
        if chars > SYNC_MAX_PATH_CHARS && folded_required {
            // Only sides are bounded here; history may be larger.
            return None;
        }
        rows.push(SyncRow {
            path,
            folded,
            kind,
            size,
            sha,
        });
    }
    Some(rows)
}

/// SyncPlanner.validName / validRelative over UTF-16 units.
fn valid_relative(path: &[u16]) -> bool {
    if path.is_empty() || path.len() > SYNC_MAX_NAME {
        return false;
    }
    let mut depth = 0usize;
    for part in path.split(|&c| c == b'/' as u16) {
        depth += 1;
        if depth > SYNC_MAX_DEPTH
            || part.is_empty()
            || part == [b'.' as u16]
            || part == [b'.' as u16, b'.' as u16]
            || part.contains(&(b'\\' as u16))
            || part.contains(&0)
        {
            return false;
        }
    }
    true
}

fn depth_of(path: &[u16]) -> usize {
    path.iter().filter(|&&c| c == b'/' as u16).count() + 1
}

/// The per-row decision, identical to SyncPlanner.decide / sync_plan.rs.
/// Kept integrated here so the whole classification is one bounded pass;
/// the fallback path still uses the originals.
fn decide(
    local: Option<&SyncRow>,
    remote: Option<&SyncRow>,
    equal: bool,
    blocked: bool,
    history_state: u8,
    direction: i32,
    mirror: bool,
) -> u8 {
    let l = local.map_or(0, |e| e.kind + 1); // 0 missing, 1 file, 2 dir, 3 unsafe
    let r = remote.map_or(0, |e| e.kind + 1);
    if blocked || l == 3 || r == 3 || (l != 0 && r != 0 && l != r) {
        return ACT_BLOCKED;
    }
    if l == r && (l != 1 || equal) {
        return ACT_SKIP;
    }
    let upload = if l == 2 { ACT_CREATE_REMOTE } else { ACT_UPLOAD };
    let download = if r == 2 { ACT_CREATE_LOCAL } else { ACT_DOWNLOAD };
    match direction {
        0 => {
            if l != 0 {
                upload
            } else if mirror && r == 1 {
                ACT_DELETE_REMOTE
            } else {
                ACT_KEEP
            }
        }
        1 => {
            if r != 0 {
                download
            } else if mirror && l == 1 {
                ACT_DELETE_LOCAL
            } else {
                ACT_KEEP
            }
        }
        _ => {
            if l == 0 || r == 0 {
                if history_state != 0 {
                    ACT_CONFLICT
                } else if l == 0 {
                    download
                } else {
                    upload
                }
            } else {
                match history_state {
                    1 => ACT_UPLOAD,
                    2 => ACT_DOWNLOAD,
                    _ => ACT_CONFLICT,
                }
            }
        }
    }
}

fn sync_plan(data: &[u8], b: i32) -> Option<Vec<u8>> {
    let direction = b & 0xff;
    let mirror = b & 0x100 != 0;
    if !(0..=2).contains(&direction) || b & !0x1ff != 0 {
        return None;
    }
    let mut r = Reader::new(data);
    let n_local = r.count(SYNC_MAX_ENTRIES)?;
    let n_remote = r.count(SYNC_MAX_ENTRIES)?;
    let n_history = r.count(SYNC_MAX_HISTORY)?;
    let local = read_sync_rows(&mut r, n_local, true)?;
    let remote = read_sync_rows(&mut r, n_remote, true)?;
    let history = read_sync_rows(&mut r, n_history, false)?;
    if !r.end() {
        return None;
    }

    // Union of paths; invalid/over-cap inputs return None so the
    // Kotlin fallback raises exactly as calculate() does today.
    let local_at: HashMap<&[u16], usize> = local
        .iter()
        .enumerate()
        .map(|(i, e)| (e.path.as_slice(), i))
        .collect();
    let remote_at: HashMap<&[u16], usize> = remote
        .iter()
        .enumerate()
        .map(|(i, e)| (e.path.as_slice(), i))
        .collect();
    let history_at: HashMap<&[u16], usize> = history
        .iter()
        .enumerate()
        .map(|(i, e)| (e.path.as_slice(), i))
        .collect();

    let mut paths: Vec<&[u16]> = Vec::with_capacity(local.len() + remote.len());
    let mut union_chars = 0usize;
    for e in local.iter().chain(remote.iter()) {
        if !valid_relative(&e.path) {
            return None;
        }
        if local_at.contains_key(e.path.as_slice())
            && remote_at.contains_key(e.path.as_slice())
            && std::ptr::eq(e, &remote[remote_at[e.path.as_slice()]])
        {
            continue; // already added from the local side
        }
        union_chars = union_chars.checked_add(e.path.len())?;
        if union_chars > SYNC_MAX_PATH_CHARS * 2 {
            return None;
        }
        paths.push(&e.path);
    }
    // Java String.compareTo is UTF-16 code-unit lexicographic order,
    // which is exactly slice order over u16 units.
    paths.sort_unstable();

    // Blocked seeds: unsafe entry, kind mismatch, or a folded alias of a
    // different path (case-insensitive / normalizing filesystems may
    // alias them; neither subtree may be copied, overwritten or deleted).
    let mut blocked: HashSet<&[u16]> = HashSet::new();
    let mut alias: HashSet<&[u16]> = HashSet::new();
    let mut spellings: HashMap<&[u16], &[u16]> = HashMap::with_capacity(paths.len());
    for &path in &paths {
        let a = local_at.get(path).map(|&i| &local[i]);
        let bside = remote_at.get(path).map(|&i| &remote[i]);
        if a.map_or(false, |e| e.kind == KIND_UNSAFE)
            || bside.map_or(false, |e| e.kind == KIND_UNSAFE)
            || (a.is_some() && bside.is_some() && a.unwrap().kind != bside.unwrap().kind)
        {
            blocked.insert(path);
        }
        let folded: &[u16] = match (a, bside) {
            (Some(x), Some(y)) => {
                if x.folded != y.folded {
                    return None;
                }
                &x.folded
            }
            (Some(x), None) => &x.folded,
            (None, Some(y)) => &y.folded,
            (None, None) => unreachable!(),
        };
        match spellings.get(folded) {
            Some(&old) if old != path => {
                blocked.insert(old);
                blocked.insert(path);
                alias.insert(old);
                alias.insert(path);
            }
            Some(_) => {}
            None => {
                spellings.insert(folded, path);
            }
        }
    }

    let mut counts = [0u32; 10];
    let mut matched = 0u32;
    let mut writes = 0u32;
    let mut conflicts = 0u32;
    let mut blocked_count = 0u32;
    let mut upload_bytes = 0i64;
    let mut download_bytes = 0i64;
    let mut delete_local_bytes = 0i64;
    let mut delete_remote_bytes = 0i64;
    let mut rows_out: Vec<u8> = Vec::with_capacity(paths.len() * 36);

    for &path in &paths {
        let li = local_at.get(path).copied();
        let ri = remote_at.get(path).copied();
        let hi = history_at.get(path).copied();
        let a = li.map(|i| &local[i]);
        let bside = ri.map(|i| &remote[i]);
        let prior = hi.map(|i| &history[i]);

        let self_blocked = blocked.contains(path);
        let mut ancestor_blocked = false;
        let mut parent = path;
        while let Some(pos) = parent.iter().rposition(|&c| c == b'/' as u16) {
            parent = &parent[..pos];
            if blocked.contains(parent) {
                ancestor_blocked = true;
                break;
            }
        }
        let is_blocked = self_blocked || ancestor_blocked;

        let equal = match (a, bside) {
            (Some(x), Some(y)) => x.same_content(y),
            _ => false,
        };
        let history_state: u8 = match prior {
            None => 0,
            Some(p) => {
                let ac = a.map_or(true, |x| !x.same_content(p));
                let bc = bside.map_or(true, |y| !y.same_content(p));
                match (ac, bc) {
                    (true, true) => 3,
                    (true, false) => 1,
                    (false, true) => 2,
                    (false, false) => 4,
                }
            }
        };
        let action = decide(a, bside, equal, is_blocked, history_state, direction, mirror);
        counts[action as usize] += 1;
        match action {
            ACT_SKIP => matched += 1,
            ACT_CONFLICT => conflicts += 1,
            ACT_BLOCKED => blocked_count += 1,
            ACT_UPLOAD | ACT_DOWNLOAD | ACT_DELETE_LOCAL | ACT_DELETE_REMOTE
            | ACT_CREATE_LOCAL | ACT_CREATE_REMOTE => writes += 1,
            _ => {}
        }
        let transfer: i64 = match action {
            ACT_UPLOAD => a.map_or(0, |e| e.size.max(0)),
            ACT_DOWNLOAD => bside.map_or(0, |e| e.size.max(0)),
            ACT_DELETE_LOCAL => a.map_or(0, |e| e.size.max(0)),
            ACT_DELETE_REMOTE => bside.map_or(0, |e| e.size.max(0)),
            _ => 0,
        };
        match action {
            ACT_UPLOAD => upload_bytes = upload_bytes.saturating_add(transfer),
            ACT_DOWNLOAD => download_bytes = download_bytes.saturating_add(transfer),
            ACT_DELETE_LOCAL => {
                delete_local_bytes = delete_local_bytes.saturating_add(transfer)
            }
            ACT_DELETE_REMOTE => {
                delete_remote_bytes = delete_remote_bytes.saturating_add(transfer)
            }
            _ => {}
        }
        let can_resolve = action == ACT_CONFLICT
            && a.map_or(false, |e| e.kind == KIND_FILE)
            && bside.map_or(false, |e| e.kind == KIND_FILE);
        let mut flags: u16 = 0;
        if self_blocked {
            flags |= 1;
        }
        if alias.contains(path) {
            flags |= 2;
        }
        if ancestor_blocked {
            flags |= 4;
        }
        if equal {
            flags |= 8;
        }
        if can_resolve {
            flags |= 16;
        }
        if prior.is_some() {
            flags |= 32;
        }
        put_i32(&mut rows_out, li.map_or(-1, |i| i as i32));
        put_i32(&mut rows_out, ri.map_or(-1, |i| i as i32));
        put_i32(&mut rows_out, hi.map_or(-1, |i| i as i32));
        rows_out.push(action);
        rows_out.push(history_state);
        rows_out.extend_from_slice(&flags.to_le_bytes());
        rows_out.extend_from_slice(&(depth_of(path) as u16).to_le_bytes());
        rows_out.extend_from_slice(&0u16.to_le_bytes());
        put_i64(&mut rows_out, transfer);
        put_i64(&mut rows_out, 0);
    }

    let mut out = Vec::with_capacity(92 + rows_out.len());
    put_u32(&mut out, paths.len() as u32);
    put_u32(&mut out, matched);
    put_u32(&mut out, writes);
    put_u32(&mut out, conflicts);
    put_u32(&mut out, blocked_count);
    put_i64(&mut out, upload_bytes);
    put_i64(&mut out, download_bytes);
    put_i64(&mut out, delete_local_bytes);
    put_i64(&mut out, delete_remote_bytes);
    for c in counts {
        put_u32(&mut out, c);
    }
    out.extend_from_slice(&rows_out);
    Some(out)
}

// ================================================================ mode 1
// Input:
//   u32 nEntries, u8 hasSelection, u8 reserved[3],
//   base: units (selection base, may be empty),
//   u32 nSelection, selection paths: units each,
//   then nEntries records, each:
//     path: units, size i64, packedSize i64, time i64, flags u32
//     (flags: 1 directory, 2 encrypted, 4 stored)
// b: mode (0 listing, 1 verify, 2 extract) | singleStream << 8
// Output:
//   u32 rows, u32 terminal (0 ok, 1 limit, 2 reject), u32 terminalIndex
//   (u32::MAX when ok), u32 completedPlanned, u32 dataCount,
//   u32 dirCount, u32 skipCount, u32 listCount, i64 totalBytes,
//   u32 maxDepth, u32 encryptedDataCount
//   then one row per entry up to and including a terminal row:
//     u32 entryIndex, u8 verdict, u8 flags, u16 depth, i64 size,
//     clean: units, mapped: units
// row flags: 1 directory, 2 encrypted, 4 stored, 8 mapped present.
// mapped is the extraction target for V_DATA/V_DIR in extract mode and
// the clean path for V_LIST; empty otherwise.

struct ArcEntry {
    path: Vec<u16>,
    size: i64,
    flags: u32,
}

/// ArchiveTree.normalize: backslashes become slashes, empty and "."
/// components drop out. ".." is preserved here; accept() rejects it
/// before normalizing, and this function is only reached after that.
fn normalize(path: &[u16]) -> Vec<u16> {
    let mut out: Vec<u16> = Vec::with_capacity(path.len());
    for part in path.split(|&c| c == b'/' as u16 || c == b'\\' as u16) {
        if part.is_empty() || part == [b'.' as u16] {
            continue;
        }
        if !out.is_empty() {
            out.push(b'/' as u16);
        }
        out.extend_from_slice(part);
    }
    out
}

/// ArchiveSelection.target over a normalized path. With a non-empty
/// base, an entry equal to the base maps to None (only "base/..."
/// strips), matching Kotlin exactly.
fn selection_target(
    clean: &[u16],
    selected: &HashSet<Vec<u16>>,
    clean_base: &[u16],
) -> Option<Vec<u16>> {
    if clean.is_empty() {
        return None;
    }
    let mut candidate: &[u16] = clean;
    loop {
        if selected.contains(candidate) {
            break;
        }
        let pos = candidate.iter().rposition(|&c| c == b'/' as u16)?;
        candidate = &candidate[..pos];
        if candidate.is_empty() {
            return None;
        }
    }
    if clean_base.is_empty() {
        return Some(clean.to_vec());
    }
    if clean.len() > clean_base.len()
        && clean.starts_with(clean_base)
        && clean[clean_base.len()] == b'/' as u16
    {
        Some(clean[clean_base.len() + 1..].to_vec())
    } else {
        None
    }
}

fn archive_plan(data: &[u8], b: i32) -> Option<Vec<u8>> {
    let mode = b & 0xff;
    let single = b & 0x100 != 0;
    if !(0..=2).contains(&mode) || b & !0x1ff != 0 {
        return None;
    }
    let mut r = Reader::new(data);
    let n_entries = r.count(ARC_MAX_INPUT)?;
    let has_selection = r.u8()?;
    if has_selection > 1 || r.take(3)? != [0, 0, 0] {
        return None;
    }
    let base = r.units(ARC_MAX_PATH)?;
    let n_selection = r.count(ARC_MAX_SELECTION)?;
    if has_selection == 0 && (n_selection != 0 || !base.is_empty()) {
        return None;
    }
    let mut selected: HashSet<Vec<u16>> = HashSet::with_capacity(n_selection);
    let mut selection_units = 0usize;
    for _ in 0..n_selection {
        let raw = r.units(ARC_MAX_PATH * 2)?;
        selection_units = selection_units.checked_add(raw.len())?;
        if selection_units > ARC_MAX_SELECTION_UNITS {
            return None;
        }
        let clean = normalize(&raw);
        if !clean.is_empty() {
            selected.insert(clean);
        }
    }
    let clean_base = normalize(&base);
    let mut entries: Vec<ArcEntry> = Vec::with_capacity(n_entries.min(ARC_MAX_ENTRIES + 1));
    let mut total_units = 0usize;
    for _ in 0..n_entries {
        let path = r.units(ARC_MAX_PATH * 4)?;
        total_units = total_units.checked_add(path.len())?;
        if total_units > ARC_MAX_NAMES + ARC_MAX_PATH * 4 {
            // Far beyond the name budget: the streaming Kotlin sink hits
            // limit() on its own; do not spend memory proving it here.
            return None;
        }
        let size = r.i64()?;
        let _packed = r.i64()?;
        let _time = r.i64()?;
        let flags = r.u32()?;
        if flags & !0b111 != 0 {
            return None;
        }
        entries.push(ArcEntry { path, size, flags });
    }
    if !r.end() {
        return None;
    }

    // Replay accept()'s decisions in walk order and check order, so
    // the terminal verdict lands where the streaming sink would stop.
    let mut seen: HashSet<Vec<u16>> = HashSet::new();
    let mut count = 0usize;
    let mut names = 0usize;
    let mut total: i64 = 0;
    let mut completed = 0u32;
    let mut data_count = 0u32;
    let mut dir_count = 0u32;
    let mut skip_count = 0u32;
    let mut list_count = 0u32;
    let mut max_depth = 0u32;
    let mut encrypted_data = 0u32;
    let mut terminal = 0u32;
    let mut terminal_index = u32::MAX;
    let mut rows_out: Vec<u8> = Vec::new();
    let mut rows = 0u32;

    for (index, entry) in entries.iter().enumerate() {
        let is_dir = entry.flags & 1 != 0;
        let encrypted = entry.flags & 2 != 0;
        // accept() first replaces '\\' with '/'; length is unchanged and
        // the slash count below therefore counts both separators.
        let replaced: Vec<u16> = entry
            .path
            .iter()
            .map(|&c| if c == b'\\' as u16 { b'/' as u16 } else { c })
            .collect();
        names += replaced.len();
        count += 1;
        let slashes = replaced.iter().filter(|&&c| c == b'/' as u16).count();

        let verdict: u8;
        let mut clean: Vec<u16> = Vec::new();
        let mut mapped: Vec<u16> = Vec::new();

        if count > ARC_MAX_ENTRIES
            || names > ARC_MAX_NAMES
            || replaced.len() > ARC_MAX_PATH
            || slashes > ARC_MAX_SLASHES
        {
            verdict = V_LIMIT;
        } else if replaced.first() == Some(&(b'/' as u16))
            || replaced.get(1) == Some(&(b':' as u16))
            || replaced.contains(&0)
            || replaced
                .split(|&c| c == b'/' as u16)
                .any(|p| p == [b'.' as u16, b'.' as u16])
            || (entry.size < 0 && !(single && entry.size == -1))
        {
            verdict = V_REJECT;
        } else {
            clean = normalize(&replaced);
            if clean.is_empty() && is_dir {
                verdict = V_SKIP_EMPTY;
            } else if clean.is_empty() || !seen.insert(clean.clone()) {
                verdict = V_REJECT;
            } else if mode == 0 {
                // Listing: entry is kept, no bytes are streamed, and the
                // size budget is not charged (startSize is not called).
                verdict = V_LIST;
                mapped = clean.clone();
            } else if mode == 1 {
                // Verify.
                if has_selection == 1
                    && selection_target(&clean, &selected, &clean_base).is_none()
                {
                    verdict = V_SKIP_UNSELECTED;
                } else if is_dir {
                    verdict = V_DIR;
                } else if entry.size > ARC_MAX_FILE
                    || entry.size > ARC_MAX_TOTAL - total
                {
                    verdict = V_LIMIT;
                } else {
                    verdict = V_DATA;
                    if entry.size >= 0 {
                        total += entry.size;
                    }
                }
            } else {
                // Extract.
                let target = if has_selection == 0 {
                    Some(clean.clone())
                } else {
                    selection_target(&clean, &selected, &clean_base)
                };
                match target {
                    None => verdict = V_SKIP_UNSELECTED,
                    Some(t) => {
                        mapped = t;
                        if is_dir {
                            verdict = V_DIR;
                        } else if entry.size > ARC_MAX_FILE
                            || entry.size > ARC_MAX_TOTAL - total
                        {
                            verdict = V_LIMIT;
                            mapped.clear();
                        } else {
                            verdict = V_DATA;
                            if entry.size >= 0 {
                                total += entry.size;
                            }
                        }
                    }
                }
            }
        }

        let depth = if clean.is_empty() {
            0
        } else {
            depth_of(&clean)
        };
        max_depth = max_depth.max(depth as u32);
        match verdict {
            V_LIST => list_count += 1,
            V_DATA => {
                data_count += 1;
                completed += 1;
                if encrypted {
                    encrypted_data += 1;
                }
            }
            V_DIR => {
                dir_count += 1;
                completed += 1;
            }
            V_SKIP_EMPTY | V_SKIP_UNSELECTED => skip_count += 1,
            _ => {}
        }
        let mut row_flags: u8 = (entry.flags & 0b111) as u8;
        if !mapped.is_empty() {
            row_flags |= 8;
        }
        put_u32(&mut rows_out, index as u32);
        rows_out.push(verdict);
        rows_out.push(row_flags);
        rows_out.extend_from_slice(&(depth as u16).to_le_bytes());
        put_i64(&mut rows_out, entry.size);
        put_units(&mut rows_out, &clean);
        put_units(&mut rows_out, &mapped);
        rows += 1;

        if verdict == V_LIMIT || verdict == V_REJECT {
            terminal = if verdict == V_LIMIT { 1 } else { 2 };
            terminal_index = index as u32;
            break;
        }
    }

    let mut out = Vec::with_capacity(48 + rows_out.len());
    put_u32(&mut out, rows);
    put_u32(&mut out, terminal);
    put_u32(&mut out, terminal_index);
    put_u32(&mut out, completed);
    put_u32(&mut out, data_count);
    put_u32(&mut out, dir_count);
    put_u32(&mut out, skip_count);
    put_u32(&mut out, list_count);
    put_i64(&mut out, total);
    put_u32(&mut out, max_depth);
    put_u32(&mut out, encrypted_data);
    out.extend_from_slice(&rows_out);
    Some(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn u(s: &str) -> Vec<u16> {
        s.encode_utf16().collect()
    }
    fn put_str(out: &mut Vec<u8>, s: &[u16]) {
        put_units(out, s);
    }

    #[derive(Clone)]
    struct SRow {
        path: Vec<u16>,
        folded: Vec<u16>,
        kind: u8,
        size: i64,
        sha: Option<Vec<u16>>,
    }
    fn srow(path: &str, kind: u8, size: i64, sha: Option<&str>) -> SRow {
        SRow {
            path: u(path),
            folded: u(&path.to_lowercase()),
            kind,
            size,
            sha: sha.map(u),
        }
    }
    fn sync_packet(local: &[SRow], remote: &[SRow], history: &[SRow]) -> Vec<u8> {
        let mut out = Vec::new();
        put_u32(&mut out, local.len() as u32);
        put_u32(&mut out, remote.len() as u32);
        put_u32(&mut out, history.len() as u32);
        for (rows, folded) in [(local, true), (remote, true), (history, false)] {
            for row in rows {
                put_str(&mut out, &row.path);
                if folded {
                    put_str(&mut out, &row.folded);
                } else {
                    put_str(&mut out, &[]);
                }
                out.push(row.kind);
                out.push(u8::from(row.sha.is_some()));
                out.extend_from_slice(&0u16.to_le_bytes());
                put_i64(&mut out, row.size);
                put_i64(&mut out, 12345); // modified: must not matter
                if let Some(sha) = &row.sha {
                    put_str(&mut out, sha);
                }
            }
        }
        out
    }
    #[derive(Debug, PartialEq)]
    struct DecodedSync {
        matched: u32,
        writes: u32,
        conflicts: u32,
        blocked: u32,
        bytes: [i64; 4],
        counts: [u32; 10],
        rows: Vec<(i32, i32, i32, u8, u8, u16, u16, i64)>,
    }
    fn decode_sync(out: &[u8]) -> DecodedSync {
        let mut r = Reader::new(out);
        let n = r.u32().unwrap() as usize;
        assert_eq!(out.len(), 92 + n * 36);
        let matched = r.u32().unwrap();
        let writes = r.u32().unwrap();
        let conflicts = r.u32().unwrap();
        let blocked = r.u32().unwrap();
        let bytes = [r.i64().unwrap(), r.i64().unwrap(), r.i64().unwrap(), r.i64().unwrap()];
        let mut counts = [0u32; 10];
        for c in &mut counts {
            *c = r.u32().unwrap();
        }
        let mut rows = Vec::new();
        for _ in 0..n {
            let li = r.u32().unwrap() as i32;
            let ri = r.u32().unwrap() as i32;
            let hi = r.u32().unwrap() as i32;
            let action = r.u8().unwrap();
            let hist = r.u8().unwrap();
            let flags = r.u16().unwrap();
            let depth = r.u16().unwrap();
            assert_eq!(r.u16().unwrap(), 0);
            let transfer = r.i64().unwrap();
            assert_eq!(r.i64().unwrap(), 0);
            rows.push((li, ri, hi, action, hist, flags, depth, transfer));
        }
        assert!(r.end());
        assert_eq!(counts.iter().sum::<u32>() as usize, n);
        DecodedSync { matched, writes, conflicts, blocked, bytes, counts, rows }
    }
    fn actions(d: &DecodedSync) -> Vec<u8> {
        d.rows.iter().map(|r| r.3).collect()
    }

    #[test]
    fn sync_upload_mirror_and_keep_extra() {
        let local = vec![
            srow("a.txt", KIND_FILE, 10, Some("aa")),
            srow("dir", KIND_DIR, 0, None),
            srow("same.txt", KIND_FILE, 5, Some("bb")),
        ];
        let remote = vec![
            srow("extra.txt", KIND_FILE, 7, Some("cc")),
            srow("same.txt", KIND_FILE, 5, Some("bb")),
            srow("olddir", KIND_DIR, 0, None),
        ];
        let packet = sync_packet(&local, &remote, &[]);
        let d = decode_sync(&process(&packet, 0, 0).unwrap());
        assert_eq!(actions(&d), [ACT_UPLOAD, ACT_CREATE_REMOTE, ACT_KEEP, ACT_KEEP, ACT_SKIP]);
        assert_eq!((d.matched, d.writes, d.conflicts, d.blocked), (1, 2, 0, 0));
        assert_eq!(d.bytes, [10, 0, 0, 0]);
        assert_eq!(d.rows[0].0, 0); // local index of a.txt
        assert_eq!(d.rows[2].1, 0); // remote index of extra.txt
        assert_eq!(d.rows[4].5 & 8, 8); // equal flag
        let d = decode_sync(&process(&packet, 0, 0x100).unwrap());
        assert_eq!(actions(&d), [ACT_UPLOAD, ACT_CREATE_REMOTE, ACT_DELETE_REMOTE, ACT_KEEP, ACT_SKIP]);
        assert_eq!(d.bytes, [10, 0, 0, 7]);
        let d = decode_sync(&process(&packet, 0, 1 | 0x100).unwrap());
        assert_eq!(actions(&d), [ACT_DELETE_LOCAL, ACT_KEEP, ACT_DOWNLOAD, ACT_CREATE_LOCAL, ACT_SKIP]);
        assert_eq!(d.bytes, [0, 7, 10, 0]);
    }

    #[test]
    fn sync_two_way_history_classification_and_conflicts() {
        let local = vec![
            srow("both.txt", KIND_FILE, 3, Some("l1")),
            srow("local.txt", KIND_FILE, 3, Some("l2")),
            srow("remote.txt", KIND_FILE, 3, Some("base")),
            srow("new.txt", KIND_FILE, 3, Some("l3")),
            srow("gone.txt", KIND_FILE, 3, Some("l4")),
        ];
        let remote = vec![
            srow("both.txt", KIND_FILE, 3, Some("r1")),
            srow("local.txt", KIND_FILE, 3, Some("base")),
            srow("remote.txt", KIND_FILE, 3, Some("r2")),
        ];
        let history = vec![
            srow("both.txt", KIND_FILE, 3, Some("base")),
            srow("local.txt", KIND_FILE, 3, Some("base")),
            srow("remote.txt", KIND_FILE, 3, Some("base")),
            srow("gone.txt", KIND_FILE, 3, Some("base")),
        ];
        let d = decode_sync(&process(&sync_packet(&local, &remote, &history), 0, 2).unwrap());
        assert_eq!(actions(&d), [ACT_CONFLICT, ACT_CONFLICT, ACT_UPLOAD, ACT_UPLOAD, ACT_DOWNLOAD]);
        assert_eq!(d.rows.iter().map(|r| r.4).collect::<Vec<_>>(), [3, 3, 1, 0, 2]);
        assert_eq!(d.conflicts, 2);
        assert_eq!(d.rows[0].5 & 16, 16); // resolvable: both sides files
        assert_eq!(d.rows[1].5 & 16, 0); // not resolvable: remote missing
        assert_eq!(d.rows[3].2, -1); // no history row
        assert_eq!(d.bytes, [6, 3, 0, 0]);
    }

    #[test]
    fn sync_blocked_unsafe_mismatch_alias_and_ancestors() {
        let local = vec![
            srow("link", KIND_UNSAFE, 0, None),
            srow("link/child.txt", KIND_FILE, 1, Some("x")),
            srow("kind", KIND_FILE, 1, Some("x")),
            srow("Case.txt", KIND_FILE, 1, Some("x")),
            srow("case.txt", KIND_FILE, 1, Some("y")),
            srow("CASE.txt/inner.txt", KIND_FILE, 1, Some("z")),
            srow("fine.txt", KIND_FILE, 1, Some("x")),
        ];
        let remote = vec![srow("kind", KIND_DIR, 0, None)];
        let d = decode_sync(&process(&sync_packet(&local, &remote, &[]), 0, 2).unwrap());
        assert_eq!(
            actions(&d),
            [ACT_UPLOAD, ACT_BLOCKED, ACT_BLOCKED, ACT_UPLOAD, ACT_BLOCKED, ACT_BLOCKED, ACT_BLOCKED]
        );
        assert_eq!(d.blocked, 5);
        assert_eq!(d.rows[0].5, 0);
        assert_eq!(d.rows[1].5 & 3, 3); // self + alias
        assert_eq!(d.rows[6].5 & 4, 4); // ancestor "link" is unsafe
        assert_eq!(d.rows[6].6, 2); // depth
    }

    #[test]
    fn sync_equality_needs_size_and_hash_not_timestamp() {
        let local = vec![
            srow("a", KIND_FILE, 5, Some("h")),
            srow("b", KIND_FILE, 5, None),
            srow("c", KIND_FILE, 5, Some("h")),
            srow("d", KIND_DIR, 99, None),
        ];
        let remote = vec![
            srow("a", KIND_FILE, 6, Some("h")),  // size differs
            srow("b", KIND_FILE, 5, None),       // no hash: never equal
            srow("c", KIND_FILE, 5, Some("h")),  // equal
            srow("d", KIND_DIR, 0, None),        // dirs equal regardless
        ];
        let d = decode_sync(&process(&sync_packet(&local, &remote, &[]), 0, 0).unwrap());
        assert_eq!(actions(&d), [ACT_UPLOAD, ACT_UPLOAD, ACT_SKIP, ACT_SKIP]);
        assert_eq!(d.matched, 2);
    }

    #[test]
    fn sync_persian_zwnj_and_lone_surrogate_paths() {
        let mut local = vec![
            srow("پوشه/فایل\u{200c}من.txt", KIND_FILE, 4, Some("h")),
            srow("آب.txt", KIND_FILE, 4, Some("h")),
        ];
        local.push(SRow {
            path: vec![0xd800, b'.' as u16, b't' as u16],
            folded: vec![0xd800, b'.' as u16, b't' as u16],
            kind: KIND_FILE,
            size: 1,
            sha: Some(u("h")),
        });
        let remote = vec![srow("پوشه/فایل\u{200c}من.txt", KIND_FILE, 4, Some("h"))];
        let d = decode_sync(&process(&sync_packet(&local, &remote, &[]), 0, 2).unwrap());
        assert_eq!(d.rows.iter().map(|r| r.0).collect::<Vec<_>>(), [1, 0, 2]);
        assert_eq!(actions(&d), [ACT_UPLOAD, ACT_SKIP, ACT_UPLOAD]);
        let mut li: Vec<i32> = d.rows.iter().map(|r| r.0).filter(|&i| i >= 0).collect();
        li.sort_unstable();
        assert_eq!(li, [0, 1, 2]);
    }

    #[test]
    fn sync_rejects_malformed_packets_to_fallback() {
        let good = sync_packet(&[srow("a", KIND_FILE, 1, Some("h"))], &[], &[]);
        assert!(process(&good, 0, 3).is_none()); // bad direction
        assert!(process(&good, 0, 0x200).is_none()); // unknown b bits
        assert!(process(&good, 9, 0).is_none()); // unknown mode
        for cut in 0..good.len() {
            assert!(process(&good[..cut], 0, 0).is_none(), "cut {cut}");
        }
        let mut trailing = good.clone();
        trailing.push(0);
        assert!(process(&trailing, 0, 0).is_none());
        for bad in ["../a", "a//b", "a/./b", "/a", "a\\b", ""] {
            let p = sync_packet(&[srow(bad, KIND_FILE, 1, Some("h"))], &[], &[]);
            assert!(process(&p, 0, 0).is_none(), "path {bad:?}");
        }
        let dup = sync_packet(
            &[srow("a", KIND_FILE, 1, Some("h")), srow("a", KIND_FILE, 1, Some("h"))],
            &[],
            &[],
        );
        assert!(process(&dup, 0, 0).is_none());
        let mut other = srow("a", KIND_FILE, 1, Some("h"));
        other.folded = u("different");
        let disagree = sync_packet(&[srow("a", KIND_FILE, 1, Some("h"))], &[other], &[]);
        assert!(process(&disagree, 0, 0).is_none());
        let mut over = Vec::new();
        put_u32(&mut over, (SYNC_MAX_ENTRIES + 1) as u32);
        put_u32(&mut over, 0);
        put_u32(&mut over, 0);
        assert!(process(&over, 0, 0).is_none());
    }

    #[test]
    fn sync_empty_and_history_only() {
        let d = decode_sync(&process(&sync_packet(&[], &[], &[]), 0, 2).unwrap());
        assert_eq!(d.rows.len(), 0);
        assert_eq!(d.matched, 0);
        let d = decode_sync(&process(
            &sync_packet(&[], &[], &[srow("old.txt", KIND_FILE, 1, Some("h"))]),
            0,
            2,
        )
        .unwrap());
        assert_eq!(d.rows.len(), 0);
    }

    fn arc_packet(
        entries: &[(&[u16], i64, u32)],
        selection: Option<(&[u16], &[&[u16]])>,
    ) -> Vec<u8> {
        let mut out = Vec::new();
        put_u32(&mut out, entries.len() as u32);
        out.push(u8::from(selection.is_some()));
        out.extend_from_slice(&[0, 0, 0]);
        match selection {
            Some((base, paths)) => {
                put_str(&mut out, base);
                put_u32(&mut out, paths.len() as u32);
                for p in paths {
                    put_str(&mut out, p);
                }
            }
            None => {
                put_str(&mut out, &[]);
                put_u32(&mut out, 0);
            }
        }
        for (path, size, flags) in entries {
            put_str(&mut out, path);
            put_i64(&mut out, *size);
            put_i64(&mut out, -1);
            put_i64(&mut out, 0);
            put_u32(&mut out, *flags);
        }
        out
    }
    #[derive(Debug, PartialEq)]
    struct DecodedArc {
        terminal: u32,
        terminal_index: u32,
        completed: u32,
        data: u32,
        dirs: u32,
        skips: u32,
        listed: u32,
        total: i64,
        max_depth: u32,
        encrypted_data: u32,
        rows: Vec<(u32, u8, u8, u16, i64, Vec<u16>, Vec<u16>)>,
    }
    fn decode_arc(out: &[u8]) -> DecodedArc {
        let mut r = Reader::new(out);
        let n = r.u32().unwrap() as usize;
        let terminal = r.u32().unwrap();
        let terminal_index = r.u32().unwrap();
        let completed = r.u32().unwrap();
        let data = r.u32().unwrap();
        let dirs = r.u32().unwrap();
        let skips = r.u32().unwrap();
        let listed = r.u32().unwrap();
        let total = r.i64().unwrap();
        let max_depth = r.u32().unwrap();
        let encrypted_data = r.u32().unwrap();
        let mut rows = Vec::new();
        for _ in 0..n {
            let index = r.u32().unwrap();
            let verdict = r.u8().unwrap();
            let flags = r.u8().unwrap();
            let depth = r.u16().unwrap();
            let size = r.i64().unwrap();
            let clean = r.units(ARC_MAX_PATH).unwrap();
            let mapped = r.units(ARC_MAX_PATH).unwrap();
            rows.push((index, verdict, flags, depth, size, clean, mapped));
        }
        assert!(r.end());
        DecodedArc {
            terminal,
            terminal_index,
            completed,
            data,
            dirs,
            skips,
            listed,
            total,
            max_depth,
            encrypted_data,
            rows,
        }
    }
    fn verdicts(d: &DecodedArc) -> Vec<u8> {
        d.rows.iter().map(|r| r.1).collect()
    }

    #[test]
    fn archive_listing_normalizes_and_keeps_order() {
        let a = u("dir\\sub//./file.txt");
        let b = u("./");
        let c = u("پوشه/فایل\u{200c}من.txt");
        let packet = arc_packet(
            &[(&a, 10, 0), (&b, 0, 1), (&c, 5, 2)],
            None,
        );
        let d = decode_arc(&process(&packet, 1, 0).unwrap());
        assert_eq!(verdicts(&d), [V_LIST, V_SKIP_EMPTY, V_LIST]);
        assert_eq!(d.rows[0].5, u("dir/sub/file.txt"));
        assert_eq!(d.rows[0].6, u("dir/sub/file.txt"));
        assert_eq!(d.rows[2].5, c);
        assert_eq!((d.listed, d.skips, d.completed, d.total), (2, 1, 0, 0));
        assert_eq!(d.max_depth, 3);
        assert_eq!(d.terminal, 0);
        assert_eq!(d.terminal_index, u32::MAX);
    }

    #[test]
    fn archive_extract_selection_and_base_mapping() {
        let entries: Vec<(Vec<u16>, i64, u32)> = vec![
            (u("root"), 0, 1),
            (u("root/a.txt"), 10, 0),
            (u("root/sub/b.txt"), 20, 2),
            (u("other/c.txt"), 30, 0),
        ];
        let refs: Vec<(&[u16], i64, u32)> =
            entries.iter().map(|(p, s, f)| (p.as_slice(), *s, *f)).collect();
        let base = u("root");
        let sel = u("root");
        let packet = arc_packet(&refs, Some((&base, &[&sel])));
        let d = decode_arc(&process(&packet, 1, 2).unwrap());
        assert_eq!(verdicts(&d), [V_SKIP_UNSELECTED, V_DATA, V_DATA, V_SKIP_UNSELECTED]);
        assert_eq!(d.rows[1].6, u("a.txt"));
        assert_eq!(d.rows[2].6, u("sub/b.txt"));
        assert_eq!((d.completed, d.data, d.total, d.encrypted_data), (2, 2, 30, 1));
        let empty = u("");
        let packet = arc_packet(&refs, Some((&empty, &[&sel])));
        let d = decode_arc(&process(&packet, 1, 2).unwrap());
        assert_eq!(verdicts(&d), [V_DIR, V_DATA, V_DATA, V_SKIP_UNSELECTED]);
        assert_eq!(d.rows[0].6, u("root"));
        assert_eq!(d.dirs, 1);
    }

    #[test]
    fn archive_verify_charges_only_selected_files() {
        let entries: Vec<(Vec<u16>, i64, u32)> = vec![
            (u("keep"), 0, 1),
            (u("keep/a.bin"), 100, 0),
            (u("skip.bin"), ARC_MAX_FILE, 0),
        ];
        let refs: Vec<(&[u16], i64, u32)> =
            entries.iter().map(|(p, s, f)| (p.as_slice(), *s, *f)).collect();
        let sel = u("keep");
        let empty = u("");
        let packet = arc_packet(&refs, Some((&empty, &[&sel])));
        let d = decode_arc(&process(&packet, 1, 1).unwrap());
        assert_eq!(verdicts(&d), [V_DIR, V_DATA, V_SKIP_UNSELECTED]);
        assert_eq!(d.total, 100);
        assert!(d.rows[1].6.is_empty()); // verify has no mapped target
    }

    #[test]
    fn archive_reject_and_limit_stop_at_same_entry_as_sink() {
        for (bad, size, flags) in [
            ("/abs.txt", 1, 0),
            ("C:/win.txt", 1, 0),
            ("a/../b.txt", 1, 0),
            ("a\\..\\b.txt", 1, 0),
            ("neg.txt", -2, 0),
            ("", 1, 0), // empty file path
        ] {
            let good = u("ok.txt");
            let bad_u = u(bad);
            let packet = arc_packet(&[(&good, 1, 0), (&bad_u, size, flags), (&good, 1, 0)], None);
            let d = decode_arc(&process(&packet, 1, 2).unwrap());
            assert_eq!(verdicts(&d), [V_DATA, V_REJECT], "path {bad:?}");
            assert_eq!((d.terminal, d.terminal_index), (2, 1));
        }
        let a = u("x/y.txt");
        let b = u("x//./y.txt");
        let d = decode_arc(&process(&arc_packet(&[(&a, 1, 0), (&b, 1, 0)], None), 1, 0).unwrap());
        assert_eq!(verdicts(&d), [V_LIST, V_REJECT]);
        let big = u("big.bin");
        let packet = arc_packet(&[(&big, ARC_MAX_FILE + 1, 0)], None);
        let d = decode_arc(&process(&packet, 1, 2).unwrap());
        assert_eq!(verdicts(&d), [V_LIMIT]);
        assert_eq!(d.terminal, 1);
        let packet = arc_packet(
            &[(&big, ARC_MAX_FILE, 0), (&u("b2.bin"), ARC_MAX_FILE, 0), (&u("b3.bin"), 1, 0)],
            None,
        );
        let d = decode_arc(&process(&packet, 1, 1).unwrap());
        assert_eq!(verdicts(&d), [V_DATA, V_DATA, V_LIMIT]);
        assert_eq!(d.total, ARC_MAX_TOTAL);
        let d = decode_arc(&process(&packet, 1, 0).unwrap());
        assert_eq!(verdicts(&d), [V_LIST, V_LIST, V_LIST]);
        assert_eq!(d.total, 0);
    }

    #[test]
    fn archive_caps_and_single_stream_size() {
        let long = vec![b'a' as u16; ARC_MAX_PATH + 1];
        let d = decode_arc(&process(&arc_packet(&[(&long, 1, 0)], None), 1, 0).unwrap());
        assert_eq!(verdicts(&d), [V_LIMIT]);
        let deep = u(&"a/".repeat(ARC_MAX_SLASHES + 1));
        let d = decode_arc(&process(&arc_packet(&[(&deep, 1, 0)], None), 1, 0).unwrap());
        assert_eq!(verdicts(&d), [V_LIMIT]);
        let name = |i: usize| u(&format!("f{i}.txt"));
        let owned: Vec<Vec<u16>> = (0..=ARC_MAX_ENTRIES).map(name).collect();
        let refs: Vec<(&[u16], i64, u32)> =
            owned.iter().map(|p| (p.as_slice(), 0, 0)).collect();
        let d = decode_arc(&process(&arc_packet(&refs, None), 1, 0).unwrap());
        assert_eq!(d.rows.len(), ARC_MAX_ENTRIES + 1);
        assert_eq!(d.rows.last().unwrap().1, V_LIMIT);
        assert_eq!(d.terminal_index as usize, ARC_MAX_ENTRIES);
        let one = u("stream.out");
        let packet = arc_packet(&[(&one, -1, 0)], None);
        let d = decode_arc(&process(&packet, 1, 2 | 0x100).unwrap());
        assert_eq!(verdicts(&d), [V_DATA]);
        assert_eq!(d.total, 0);
        let d = decode_arc(&process(&packet, 1, 2).unwrap());
        assert_eq!(verdicts(&d), [V_REJECT]);
    }

    #[test]
    fn archive_malformed_packets_fall_back() {
        let a = u("a.txt");
        let good = arc_packet(&[(&a, 1, 0)], None);
        assert!(process(&good, 1, 3).is_none());
        assert!(process(&good, 1, 0x200).is_none());
        for cut in 0..good.len() {
            assert!(process(&good[..cut], 1, 0).is_none(), "cut {cut}");
        }
        let mut trailing = good.clone();
        trailing.push(1);
        assert!(process(&trailing, 1, 0).is_none());
        let bad_flags = arc_packet(&[(&a, 1, 8)], None);
        assert!(process(&bad_flags, 1, 0).is_none());
        let sel = u("a.txt");
        let base = u("");
        let mut packet = arc_packet(&[(&a, 1, 0)], Some((&base, &[&sel])));
        packet[4] = 0; // hasSelection=0 but selection rows follow
        assert!(process(&packet, 1, 0).is_none());
    }

    #[test]
    fn archive_lone_surrogate_and_drive_like_names() {
        let lone: Vec<u16> = vec![0xd800, b'/' as u16, 0xdc00];
        let d = decode_arc(&process(&arc_packet(&[(&lone, 3, 0)], None), 1, 2).unwrap());
        assert_eq!(verdicts(&d), [V_DATA]);
        assert_eq!(d.rows[0].5, lone);
        let nested = u("dir/a:/file.txt");
        let d = decode_arc(&process(&arc_packet(&[(&nested, 3, 0)], None), 1, 2).unwrap());
        assert_eq!(verdicts(&d), [V_DATA]);
    }
}
