//! Bounded pure-logic engine for the vault (toolBytes op 107): the
//! non-cryptographic logic of VaultStore/VaultTransfers — entry/tree
//! selection, path normalisation, rename/delete/mkdir/write planning,
//! summary accounting, blob header/length arithmetic, garbage and
//! index-generation decisions, restore/import planning, opened-file
//! change detection, name ordering. Crypto, index codec and commit stay
//! in crypt/vault_stream/vault_index/vault_commit; Keystore, KDF policy,
//! file I/O and error messages stay in Kotlin. Never sees keys, passwords
//! or contents — only entry metadata, treated as sensitive: owned buffers
//! are overwritten on drop and Kotlin wipes packet/output.
//! Packet (LE; string = u32 UTF-16 units + UTF-16LE, opt-string = i32
//! units, -1 = null): u32 rowCount, rows (path, u8 dir, blob opt, i64
//! size/modified/added, origin opt), then extras by sub-op `a`:
//! 1 summary: u8 hasPath[,path]  2 list/3 tree/4 stat/7 mkdir/9 normalize: path
//! 5 rename: from,to  6 delete: path (b=recursive)  8 write: path, origin
//! opt, i64 now, u8 hasModified, i64 modified  10 blob: name, i64 size,
//! u32 headerLen, header, i64 fileLength  11 garbage: names, inFlight names
//! (each u32 count + strings)  12 load: u8 primaryOk/backupOk/backupPresent,
//! backup rows  13 restore: top, fallback  14 import: dir, name, u8 isDir,
//! u8 conflict  15 opened: u32 count, per item 4xi64 + u8 isFile
//! 16 sort names: u32 count, names. Rows are 0 for 10/15/16.
//! Output = u32 status + payload at each arm; indices are input row order;
//! ordering is UTF-16 unit order (Kotlin TreeMap/String.compareTo).
//! Malformed/trailing/over-bound input -> None (Kotlin fallback); non-zero
//! status is a domain result Kotlin maps to the original exception,
//! preserving Kotlin check order.
use std::cmp::Ordering; use std::collections::HashSet; const MAX_INPUT: usize = 32 * 1024 * 1024;
const MAX_OUT: usize = 32 * 1024 * 1024; const MAX_ROWS: usize = 50_000; // matches NativeVaultIndex.MAX_ROWS
const MAX_NAMES: usize = 50_000; const MAX_UNITS: usize = 6_000_000; const MAX_PATH: usize = 16_384;
const MAX_COMPONENT: usize = 4_096; const MAX_DEPTH: usize = 64; const MAX_BLOB: usize = 128;
const HEADER_SIZE: i64 = 64; // VaultCipher.HEADER_SIZE
const TAG_SIZE: i64 = 16; // VaultCipher.TAG_SIZE
const ROOT: &[u8] = b"/\0";
/// Owned buffer overwritten before drop (std-only zeroize care).
struct Wipe(Vec<u8>); impl Drop for Wipe {
    fn drop(&mut self) {
        for b in self.0.iter_mut() {
            // Volatile so the overwrite is not optimised away.
            unsafe { std::ptr::write_volatile(b, 0) }; }
        std::sync::atomic::compiler_fence(std::sync::atomic::Ordering::SeqCst); }
}
impl std::ops::Deref for Wipe {
    type Target = [u8]; fn deref(&self) -> &[u8] {
        &self.0
    }
}
struct Reader<'a> {
    data: &'a [u8], pos: usize, budget: usize, }
impl<'a> Reader<'a> {
    fn new(data: &'a [u8]) -> Self {
        Self { data, pos: 0, budget: MAX_UNITS }
    }
    fn take(&mut self, n: usize) -> Option<&'a [u8]> {
        let end = self.pos.checked_add(n)?; let s = self.data.get(self.pos..end)?; self.pos = end; Some(s)
    }
    fn u8(&mut self) -> Option<u8> {
        Some(self.take(1)?[0])
    }
    fn flag(&mut self) -> Option<bool> {
        match self.u8()? {
            0 => Some(false), 1 => Some(true), _ => None, }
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
    fn count(&mut self, max: usize) -> Option<usize> {
        let n = self.u32()? as usize; (n <= max).then_some(n)
    }
    fn string(&mut self, max: usize) -> Option<&'a [u8]> {
        let units = self.u32()? as usize; if units > max {
            return None; }
        self.budget = self.budget.checked_sub(units)?; self.take(units.checked_mul(2)?)
    }
    fn opt_string(&mut self, max: usize) -> Option<Option<&'a [u8]>> {
        let units = self.i32()?; if units == -1 {
            return Some(None); }
        if units < 0 || units as usize > max {
            return None; }
        self.budget = self.budget.checked_sub(units as usize)?; Some(Some(self.take((units as usize).checked_mul(2)?)?))
    }
    fn done(&self) -> bool {
        self.pos == self.data.len()
    }
}
struct Writer {
    out: Vec<u8>, }
impl Writer {
    fn new(status: u32) -> Self {
        let mut w = Self { out: Vec::with_capacity(256) }; w.out.extend_from_slice(&status.to_le_bytes()); w
    }
    fn raw(&mut self, b: &[u8]) -> Option<()> {
        if self.out.len().checked_add(b.len())? > MAX_OUT {
            return None; }
        self.out.extend_from_slice(b); Some(())
    }
    fn u8(&mut self, v: u8) -> Option<()> {
        self.raw(&[v])
    }
    fn u32(&mut self, v: u32) -> Option<()> {
        self.raw(&v.to_le_bytes())
    }
    fn i32(&mut self, v: i32) -> Option<()> {
        self.raw(&v.to_le_bytes())
    }
    fn i64(&mut self, v: i64) -> Option<()> {
        self.raw(&v.to_le_bytes())
    }
    fn string(&mut self, s: &[u8]) -> Option<()> {
        self.u32((s.len() / 2) as u32)?; self.raw(s)
    }
    fn opt_string(&mut self, s: Option<&[u8]>) -> Option<()> {
        match s {
            None => self.i32(-1), Some(s) => {
                self.i32((s.len() / 2) as i32)?; self.raw(s)
            }
        }
    }
    fn indices(&mut self, idx: &[usize]) -> Option<()> {
        self.u32(idx.len() as u32)?; for &i in idx {
            self.u32(i as u32)?; }
        Some(())
    }
}
// --- UTF-16LE unit helpers (strings are byte slices, 2 bytes per unit) ---
fn ulen(s: &[u8]) -> usize {
    s.len() / 2
}
fn unit(s: &[u8], i: usize) -> u16 {
    u16::from_le_bytes([s[2 * i], s[2 * i + 1]])
}
fn cmp_u(a: &[u8], b: &[u8]) -> Ordering {
    for i in 0..ulen(a).min(ulen(b)) {
        match unit(a, i).cmp(&unit(b, i)) {
            Ordering::Equal => {}
            o => return o, }
    }
    ulen(a).cmp(&ulen(b))
}
fn starts_u(s: &[u8], prefix: &[u8]) -> bool {
    s.len() >= prefix.len() && &s[..prefix.len()] == prefix
}
fn eq_ascii(s: &[u8], ascii: &str) -> bool {
    ulen(s) == ascii.len()
        && ascii.bytes().enumerate().all(|(i, c)| unit(s, i) == c as u16)
}
fn contains_unit(s: &[u8], u: u16) -> bool {
    (0..ulen(s)).any(|i| unit(s, i) == u)
}
fn last_unit_pos(s: &[u8], u: u16) -> Option<usize> {
    (0..ulen(s)).rev().find(|&i| unit(s, i) == u)
}
fn units_to_bytes(units: &[u16]) -> Wipe {
    let mut v = Vec::with_capacity(units.len() * 2); for u in units {
        v.extend_from_slice(&u.to_le_bytes()); }
    Wipe(v)
}
fn concat(parts: &[&[u8]]) -> Wipe {
    let mut v = Vec::with_capacity(parts.iter().map(|p| p.len()).sum()); for p in parts {
        v.extend_from_slice(p); }
    Wipe(v)
}
/// RemotePaths.normalize: backslash->slash, empty/"." drop, ".." pops.
fn normalize(path: &[u8]) -> Wipe {
    let mut stack: Vec<Vec<u16>> = Vec::new(); let mut cur: Vec<u16> = Vec::new();
    let flush = |cur: &mut Vec<u16>, stack: &mut Vec<Vec<u16>>| {
        if cur.is_empty() || *cur == [b'.' as u16] {
            // dropped
        } else if *cur == [b'.' as u16, b'.' as u16] {
            stack.pop(); } else {
            stack.push(std::mem::take(cur)); return; }
        cur.clear(); }; for i in 0..ulen(path) {
        let u = unit(path, i); if u == b'/' as u16 || u == b'\\' as u16 {
            flush(&mut cur, &mut stack); } else {
            cur.push(u); }
    }
    flush(&mut cur, &mut stack); let mut out: Vec<u16> = vec![b'/' as u16]; for (i, comp) in stack.iter().enumerate() {
        if i > 0 {
            out.push(b'/' as u16); }
        out.extend_from_slice(comp); }
    // Overwrite component copies before they drop.
    for comp in stack.iter_mut() {
        for u in comp.iter_mut() {
            unsafe { std::ptr::write_volatile(u, 0) }; }
    }
    let bytes = units_to_bytes(&out); for u in out.iter_mut() {
        unsafe { std::ptr::write_volatile(u, 0) }; }
    bytes
}
/// `RemotePaths.name` of an already-normalised path.
fn name_of(p: &[u8]) -> &[u8] {
    match last_unit_pos(p, b'/' as u16) {
        Some(i) => &p[2 * (i + 1)..], None => p, }
}
/// `RemotePaths.parent` of an already-normalised path.
fn parent_of(p: &[u8]) -> &[u8] {
    if p == ROOT {
        return ROOT; }
    match last_unit_pos(p, b'/' as u16) {
        Some(0) | None => ROOT, Some(i) => &p[..2 * i], }
}
fn depth_of(p: &[u8]) -> usize {
    if p == ROOT {
        0
    } else {
        (0..ulen(p)).filter(|&i| unit(p, i) == b'/' as u16).count()
    }
}
/// Hex.isBlobName: exactly 32 lowercase hex units (VaultCipher.ID_SIZE * 2).
fn is_blob_name(s: &[u8]) -> bool {
    ulen(s) == 32
        && (0..32).all(|i| matches!(unit(s, i), 0x30..=0x39 | 0x61..=0x66))
}
fn hex_value(u: u16) -> Option<u8> {
    match u {
        0x30..=0x39 => Some((u - 0x30) as u8), 0x61..=0x66 => Some((u - 0x61 + 10) as u8),
        0x41..=0x46 => Some((u - 0x41 + 10) as u8), _ => None, }
}
#[derive(Clone, Copy)]
struct Row<'a> {
    path: &'a [u8], dir: bool, blob: Option<&'a [u8]>, size: i64, modified: i64, added: i64, origin: Option<&'a [u8]>, }
/// Stored paths are normalised/index-validated; other shapes fall back.
fn valid_row(r: &Row) -> bool {
    let p = r.path; if ulen(p) < 2 || unit(p, 0) != b'/' as u16 || contains_unit(p, 0)
        || contains_unit(p, b'\\' as u16) || r.size < 0
    {
        return false; }
    let mut depth = 0usize; let mut start = 1usize; for i in 1..=ulen(p) {
        if i == ulen(p) || unit(p, i) == b'/' as u16 {
            let comp = &p[2 * start..2 * i]; if comp.is_empty() || ulen(comp) > MAX_COMPONENT
                || eq_ascii(comp, ".") || eq_ascii(comp, "..")
            {
                return false; }
            depth += 1; if depth > MAX_DEPTH {
                return false; }
            start = i + 1; }
    }
    if r.dir {
        r.blob.is_none() && r.size == 0
    } else {
        r.blob.map(is_blob_name).unwrap_or(false)
    }
}
fn read_rows<'a>(rd: &mut Reader<'a>) -> Option<Vec<Row<'a>>> {
    let n = rd.count(MAX_ROWS)?; let mut rows = Vec::with_capacity(n.min(4096)); for _ in 0..n {
        let path = rd.string(MAX_PATH)?; let dir = rd.flag()?; let blob = rd.opt_string(MAX_BLOB)?;
        let size = rd.i64()?; let modified = rd.i64()?; let added = rd.i64()?;
        let origin = rd.opt_string(MAX_PATH)?; if origin.map(|o| contains_unit(o, 0)).unwrap_or(false) {
            return None; }
        let row = Row { path, dir, blob, size, modified, added, origin }; if !valid_row(&row) {
            return None; }
        rows.push(row); }
    // Duplicate paths cannot exist in the TreeMap; reject to fallback.
    let mut seen: HashSet<&[u8]> = HashSet::with_capacity(rows.len()); if rows.iter().any(|r| !seen.insert(r.path)) {
        return None; }
    Some(rows)
}
/// Indices in TreeMap (UTF-16 unit) order.
fn sorted(rows: &[Row]) -> Vec<usize> {
    let mut idx: Vec<usize> = (0..rows.len()).collect(); idx.sort_by(|&x, &y| cmp_u(rows[x].path, rows[y].path)); idx
}
fn find(rows: &[Row], path: &[u8]) -> Option<usize> {
    rows.iter().position(|r| r.path == path)
}
/// VaultStore.children incl. subMap bound prefix+U+FFFF (quirk kept).
fn children(rows: &[Row], order: &[usize], p: &[u8]) -> Vec<usize> {
    let prefix = if p == ROOT {
        concat(&[ROOT])
    } else {
        concat(&[p, ROOT])
    }; let upper = concat(&[&prefix, &[0xFF, 0xFF]]); order
        .iter()
        .copied()
        .filter(|&i| {
            let path = rows[i].path; cmp_u(path, &prefix) != Ordering::Less
                && cmp_u(path, &upper) == Ordering::Less
                && ulen(path) > ulen(&prefix)
                && !contains_unit(&path[prefix.len()..], b'/' as u16)
        })
        .collect()
}
/// VaultStore.descendants, with the same subMap bound quirk.
fn descendants(rows: &[Row], order: &[usize], p: &[u8]) -> Vec<usize> {
    let prefix = concat(&[p, ROOT]); let upper = concat(&[&prefix, &[0xFF, 0xFF]]); order
        .iter()
        .copied()
        .filter(|&i| {
            cmp_u(rows[i].path, &prefix) != Ordering::Less
                && cmp_u(rows[i].path, &upper) == Ordering::Less
        })
        .collect()
}
/// VaultStore.checkParent: parent must be the root or an existing folder.
fn parent_ok(rows: &[Row], p: &[u8]) -> bool {
    let parent = parent_of(p); parent == ROOT || find(rows, parent).map(|i| rows[i].dir).unwrap_or(false)
}
/// VaultStore.tree selection. Err(()) = not found.
fn tree(rows: &[Row], order: &[usize], p: &[u8]) -> Result<Vec<usize>, ()> {
    if p == ROOT {
        return Ok(order.to_vec()); }
    let entry = find(rows, p).ok_or(())?; let mut out = vec![entry]; out.extend(descendants(rows, order, p)); Ok(out)
}
fn summary_of(rows: &[Row], idx: &[usize]) -> Option<(u32, u32, i64, i64, u32, i64)> {
    let (mut files, mut folders, mut bytes, mut largest, mut max_depth, mut latest) =
        (0u32, 0u32, 0i64, 0i64, 0u32, 0i64); for &i in idx {
        let r = &rows[i]; max_depth = max_depth.max(depth_of(r.path) as u32); latest = latest.max(r.modified); if r.dir {
            folders += 1; } else {
            files += 1; bytes = bytes.checked_add(r.size)?; // Kotlin would wrap; fall back
            largest = largest.max(r.size); }
    }
    Some((files, folders, bytes, largest, max_depth, latest))
}
pub fn process(data: &[u8], a: i32, b: i32) -> Option<Vec<u8>> {
    if data.len() > MAX_INPUT || !(1..=16).contains(&a) {
        return None; }
    if a == 6 {
        if !(0..=1).contains(&b) {
            return None; }
    } else if b != 0 {
        return None; }
    let mut rd = Reader::new(data); let rows = read_rows(&mut rd)?; let order = sorted(&rows); let out = match a {
        // 1 summary: status 0 ok / 1 not-found (subtree path);
        1 => {
            let idx = if rd.flag()? {
                let p = normalize(rd.string(MAX_PATH)?); match tree(&rows, &order, &p) {
                    Ok(idx) => idx, Err(()) => {
                        if !rd.done() { return None; }
                        return Some(Writer::new(1).out); }
                }
            } else {
                order.clone()
            }; if !rd.done() { return None; }
            let (files, folders, bytes, largest, max_depth, latest) = summary_of(&rows, &idx)?;
            let mut w = Writer::new(0); w.u32(files)?; w.u32(folders)?; w.i64(bytes)?; w.i64(largest)?;
            w.u32(max_depth)?; w.i64(latest)?; w.out
        }
        // 2 list: status 0 ok / 1 not-found; payload child indices.
        2 => {
            let p = normalize(rd.string(MAX_PATH)?); if !rd.done() { return None; }
            if p.as_ref() != ROOT
                && !find(&rows, &p).map(|i| rows[i].dir).unwrap_or(false)
            {
                return Some(Writer::new(1).out); }
            let mut w = Writer::new(0); w.indices(&children(&rows, &order, &p))?; w.out
        }
        // 3 tree: status 0 ok / 1 not-found; payload indices.
        3 => {
            let p = normalize(rd.string(MAX_PATH)?); if !rd.done() { return None; }
            match tree(&rows, &order, &p) {
                Ok(idx) => {
                    let mut w = Writer::new(0); w.indices(&idx)?; w.out
                }
                Err(()) => Writer::new(1).out, }
        }
        // 4 stat: status 0 found (+u32 index) / 1 root / 2 absent.
        4 => {
            let p = normalize(rd.string(MAX_PATH)?); if !rd.done() { return None; }
            if p.as_ref() == ROOT {
                Writer::new(1).out
            } else if let Some(i) = find(&rows, &p) {
                let mut w = Writer::new(0); w.u32(i as u32)?; w.out
            } else {
                Writer::new(2).out
            }
        }
        // 5 rename: 0 ok/1 root/2 same/3 not-found/4 exists/5 into-itself/6 no-parent; payload from,to[,moved].
        5 => {
            let from = normalize(rd.string(MAX_PATH)?); let to = normalize(rd.string(MAX_PATH)?);
            if !rd.done() { return None; }
            let entry = find(&rows, &from); let status = if from.as_ref() == ROOT || to.as_ref() == ROOT {
                1
            } else if from.as_ref() == to.as_ref() {
                2
            } else if entry.is_none() {
                3
            } else if find(&rows, &to).is_some() {
                4
            } else if rows[entry.unwrap()].dir
                && starts_u(&to, &concat(&[&from, ROOT]))
            {
                5
            } else if !parent_ok(&rows, &to) {
                6
            } else {
                0
            }; let mut w = Writer::new(status); w.string(&from)?; w.string(&to)?; if status == 0 {
                let mut moved = vec![entry.unwrap()]; moved.extend(descendants(&rows, &order, &from));
                w.u32(moved.len() as u32)?; for i in moved {
                    let suffix = &rows[i].path[from.len()..]; let new_path = concat(&[&to, suffix]);
                    if ulen(&new_path) > MAX_PATH {
                        return None; }
                    w.u32(i as u32)?; w.string(&new_path)?; }
            }
            w.out
        }
        // 6 delete: status 0 ok / 1 root / 2 not-found / 3 not-empty.
        6 => {
            let p = normalize(rd.string(MAX_PATH)?); if !rd.done() { return None; }
            let entry = find(&rows, &p); let inside = if entry.is_some() {
                descendants(&rows, &order, &p)
            } else {
                Vec::new()
            }; let status = if p.as_ref() == ROOT {
                1
            } else if entry.is_none() {
                2
            } else if rows[entry.unwrap()].dir && !inside.is_empty() && b == 0 {
                3
            } else {
                0
            }; let mut w = Writer::new(status); w.string(&p)?; if status == 0 {
                let mut all = vec![entry.unwrap()]; all.extend(inside); w.indices(&all)?; }
            w.out
        }
        // 7 mkdir: 0 ok/1 exists(incl root)/2 no-parent; payload path.
        7 => {
            let p = normalize(rd.string(MAX_PATH)?); if !rd.done() { return None; }
            let status = if p.as_ref() == ROOT {
                1
            } else if !parent_ok(&rows, &p) {
                2
            } else if find(&rows, &p).is_some() {
                1
            } else {
                0
            }; let mut w = Writer::new(status); w.string(&p)?; w.out
        }
        // 8 write: 0 ok/1 is-folder/2 no-parent; payload path[,old,added,modified,origin].
        8 => {
            let p = normalize(rd.string(MAX_PATH)?); let origin = rd.opt_string(MAX_PATH)?; let now = rd.i64()?;
            let has_modified = rd.flag()?; let modified_value = rd.i64()?;
            let modified = has_modified.then_some(modified_value); if !rd.done() { return None; }
            let old = find(&rows, &p); let status = if p.as_ref() == ROOT {
                1
            } else if !parent_ok(&rows, &p) {
                2
            } else if old.map(|i| rows[i].dir).unwrap_or(false) {
                1
            } else {
                0
            }; let mut w = Writer::new(status); w.string(&p)?; if status == 0 {
                w.i32(old.map(|i| i as i32).unwrap_or(-1))?; w.i64(old.map(|i| rows[i].added).unwrap_or(now))?;
                w.i64(modified.unwrap_or(now))?; w.opt_string(origin.or(old.and_then(|i| rows[i].origin)))?; }
            w.out
        }
        // 9 normalize: payload path,name,parent,depth,breadcrumbs.
        9 => {
            let p = normalize(rd.string(MAX_PATH)?); if !rd.done() { return None; }
            let mut w = Writer::new(0); w.string(&p)?; w.string(name_of(&p))?; w.string(parent_of(&p))?;
            w.u32(depth_of(&p) as u32)?; if p.as_ref() == ROOT {
                w.u32(1)?; w.string(ROOT)?; } else {
                let mut crumbs: Vec<Wipe> = vec![concat(&[ROOT])]; let mut at = 0usize; for i in 1..ulen(&p) {
                    if unit(&p, i) == b'/' as u16 {
                        crumbs.push(concat(&[&p[..2 * i]])); at = i; }
                }
                let _ = at; crumbs.push(concat(&[&p])); w.u32(crumbs.len() as u32)?; for c in &crumbs {
                    w.string(c)?; }
            }
            w.out
        }
        _ => return process_rest(&rows, &order, &mut rd, a, b), }; Some(out)
}
fn process_rest(
    rows: &[Row], order: &[usize], rd: &mut Reader, a: i32, _b: i32, ) -> Option<Vec<u8>> {
    let out = match a {
        // 10 blob: 0 available/1 invalid; payload expected,chunks,chunkLog2.
        10 => {
            let blob = rd.string(MAX_BLOB)?; let size = rd.i64()?; let header_len = rd.count(4096)?;
            let header = rd.take(header_len)?; let file_len = rd.i64()?; if !rd.done() { return None; }
            let mut expected = 0i64; let mut chunks = 0i64; let mut chunk_log = 0u32;
            let mut ok = is_blob_name(blob) && size >= 0
                && header_len == HEADER_SIZE as usize
                && &header[..8] == b"STRAVLT1"
                && header[8] == 1
                && (12..=24).contains(&header[9]); if ok {
                chunk_log = header[9] as u32;
                // Header id (bytes 16..32) must equal the blob name's hex.
                ok = (0..16).all(|i| {
                    hex_value(unit(blob, 2 * i))
                        .zip(hex_value(unit(blob, 2 * i + 1)))
                        .map(|(hi, lo)| (hi << 4 | lo) == header[16 + i])
                        .unwrap_or(false)
                }); }
            if ok {
                let chunk = 1i64 << chunk_log; chunks = if size == 0 { 1 } else { (size - 1) / chunk + 1 };
                // Same overflow guards as the Kotlin original.
                if size > i64::MAX - HEADER_SIZE
                    || chunks > 0x1_0000_0000
                    || chunks > (i64::MAX - HEADER_SIZE - size) / TAG_SIZE
                {
                    ok = false; chunks = 0; } else {
                    expected = HEADER_SIZE + size + chunks * TAG_SIZE; ok = file_len == expected; }
            }
            let mut w = Writer::new(u32::from(!ok)); w.i64(expected)?; w.i64(chunks)?; w.u32(chunk_log)?; w.out
        }
        // 11 garbage: payload deletable name indices (FS checks in Kotlin).
        11 => {
            let n = rd.count(MAX_NAMES)?; let mut names = Vec::with_capacity(n.min(4096)); for _ in 0..n {
                names.push(rd.string(MAX_COMPONENT)?); }
            let m = rd.count(MAX_NAMES)?;
            let mut in_flight: HashSet<&[u8]> = HashSet::with_capacity(m.min(4096)); for _ in 0..m {
                in_flight.insert(rd.string(MAX_BLOB)?); }
            if !rd.done() { return None; }
            let keep: HashSet<&[u8]> =
                rows.iter().filter_map(|r| r.blob).collect(); let deletable: Vec<usize> = names
                .iter()
                .enumerate()
                .filter(|(_, name)| {
                    is_blob_name(name)
                        && !keep.contains(*name)
                        && !in_flight.contains(*name)
                })
                .map(|(i, _)| i)
                .collect(); let mut w = Writer::new(0); w.indices(&deletable)?; w.out
        }
        // 12 load: 0 primary+GC(keep blobs)/1 primary/2 backup/3 damaged.
        12 => {
            let primary_ok = rd.flag()?; let backup_ok = rd.flag()?; let backup_present = rd.flag()?;
            let backup = read_rows(rd)?; if !rd.done() { return None; }
            if primary_ok && (backup_ok || !backup_present) {
                let mut keep: Vec<&[u8]> = Vec::new(); let mut seen: HashSet<&[u8]> = HashSet::new();
                for r in rows.iter().chain(backup.iter()) {
                    if let Some(blob) = r.blob {
                        if seen.insert(blob) {
                            keep.push(blob); }
                    }
                }
                let mut w = Writer::new(0); w.u32(keep.len() as u32)?; for blob in keep {
                    w.string(blob)?; }
                w.out
            } else if primary_ok {
                Writer::new(1).out
            } else if backup_ok {
                Writer::new(2).out
            } else {
                Writer::new(3).out
            }
        }
        // 13 restore: 0 ok/1 not-found; payload top,plan,totals,deleteDirs.
        13 => {
            let top = normalize(rd.string(MAX_PATH)?); let fallback = rd.string(MAX_PATH)?; if !rd.done() { return None; }
            let mut w = Writer::new(0);
            let idx = match tree(rows, order, &top) {
                Ok(idx) => idx, Err(()) => {
                    let mut w = Writer::new(1); w.string(&top)?; return Some(w.out); }
            }; let base = parent_of(&top).to_vec(); let base = Wipe(base); let mut sorted_idx = idx.clone();
            // Kotlin sortedBy { it.path.length } is stable.
            sorted_idx.sort_by_key(|&i| ulen(rows[i].path));
            let in_plan: HashSet<usize> = idx.iter().copied().collect(); let mut total_bytes = 0i64;
            let mut total_files = 0u32; w.string(&top)?; w.u32(sorted_idx.len() as u32)?; for &i in &sorted_idx {
                let r = &rows[i]; if !r.dir {
                    total_files += 1; total_bytes = total_bytes.checked_add(r.size)?; }
                // Empty folder: no other planned entry below it.
                let empty_dir = r.dir && !idx.iter().any(|&j| {
                    j != i && in_plan.contains(&j)
                        && starts_u(rows[j].path, &concat(&[r.path, ROOT]))
                }); let relative: &[u8] = if base.as_ref() == ROOT {
                    &r.path[2..] // removePrefix("/")
                } else {
                    // removePrefix("$base/"); tree entries always carry it,
                    let prefix = concat(&[&base, ROOT]); if starts_u(r.path, &prefix) {
                        &r.path[prefix.len()..]
                    } else {
                        r.path
                    }
                }; let wanted = match r.origin {
                    Some(origin) => concat(&[origin]), None => {
                        if fallback.is_empty() {
                            concat(&[relative])
                        } else if unit(fallback, ulen(fallback) - 1) == b'/' as u16 {
                            concat(&[fallback, relative])
                        } else {
                            concat(&[fallback, ROOT, relative])
                        }
                    }
                }; if ulen(&wanted) > MAX_PATH + MAX_COMPONENT {
                    return None; }
                w.u32(i as u32)?; w.u8(u8::from(empty_dir))?; w.string(&wanted)?; w.string(name_of(r.path))?; }
            w.i64(total_bytes)?; w.u32(total_files)?; let delete_dirs: Vec<usize> = sorted_idx
                .iter()
                .rev()
                .copied()
                .filter(|&i| rows[i].dir && rows[i].path != ROOT)
                .collect(); w.indices(&delete_dirs)?; w.out
        }
        // 14 import plan (VaultTransfers.target): status 0 ok /
        14 => {
            let dir = normalize(rd.string(MAX_PATH)?); let name = rd.string(MAX_COMPONENT)?;
            let is_dir = rd.flag()?; let conflict = rd.u8()?; if !rd.done() { return None; }
            if conflict > 2 || name.is_empty()
                || contains_unit(name, b'/' as u16)
                || contains_unit(name, 0)
            {
                return None; // not a plain source name: Kotlin decides
            }
            if dir.as_ref() != ROOT
                && !find(rows, &dir).map(|i| rows[i].dir).unwrap_or(false)
            {
                let mut w = Writer::new(1); w.string(&dir)?; w.opt_string(None)?; return Some(w.out); }
            let taken: HashSet<&[u8]> = children(rows, order, &dir)
                .iter()
                .map(|&i| name_of(rows[i].path))
                .collect(); let chosen: Option<Wipe> = if !taken.contains(name) {
                Some(concat(&[name]))
            } else {
                match conflict {
                    0 => None, 1 => Some(concat(&[name])), _ => {
                        let dot = last_unit_pos(name, b'.' as u16); let (base, ext): (&[u8], &[u8]) = match dot {
                            Some(d) if !is_dir && d > 0 => {
                                (&name[..2 * d], &name[2 * d..])
                            }
                            _ => (name, &[]), }; let mut found = None;
                        // At most taken.len()+1 candidates can collide.
                        for i in 1..=(taken.len() + 1) {
                            let suffix = format!(" ({i})"); let suffix_units: Vec<u16> =
                                suffix.bytes().map(|c| c as u16).collect();
                            let suffix_bytes = units_to_bytes(&suffix_units);
                            let cand = concat(&[base, &suffix_bytes, ext]); if ulen(&cand) > MAX_COMPONENT {
                                return None; }
                            if !taken.contains(cand.as_ref()) {
                                found = Some(cand); break; }
                        }
                        Some(found?)
                    }
                }
            }; match chosen {
                None => {
                    let mut w = Writer::new(2); w.string(&dir)?; w.opt_string(None)?; w.out
                }
                Some(chosen_name) => {
                    // RemotePaths.join(dir, chosen)
                    let joined = if dir.as_ref() == ROOT {
                        concat(&[ROOT, &chosen_name])
                    } else {
                        concat(&[&dir, ROOT, &chosen_name])
                    }; let target = normalize(&joined); let mut w = Writer::new(0); w.string(&dir)?;
                    w.opt_string(Some(&target))?; w.out
                }
            }
        }
        // 15 opened plan (saveOpened change detection): payload indices
        15 => {
            let n = rd.count(MAX_ROWS)?; let mut changed = Vec::new(); for i in 0..n {
                let stamp = rd.i64()?; let length = rd.i64()?; let cur_stamp = rd.i64()?;
                let cur_length = rd.i64()?; let is_file = rd.flag()?;
                if is_file && (cur_stamp != stamp || cur_length != length) {
                    changed.push(i); }
            }
            if !rd.done() { return None; }
            let mut w = Writer::new(0); w.indices(&changed)?; w.out
        }
        // 16 sort names (copyIn's sortedBy { it.name }, stable):
        16 => {
            let n = rd.count(MAX_NAMES)?; let mut names = Vec::with_capacity(n.min(4096)); for _ in 0..n {
                names.push(rd.string(MAX_COMPONENT)?); }
            if !rd.done() { return None; }
            let mut idx: Vec<usize> = (0..names.len()).collect();
            idx.sort_by(|&x, &y| cmp_u(names[x], names[y])); let mut w = Writer::new(0); w.indices(&idx)?; w.out
        }
        _ => return None, }; Some(out)
}
#[cfg(test)]
mod tests { use super::*; fn s(out: &mut Vec<u8>, text: &str) { let units: Vec<u16> = text.encode_utf16().collect();
        out.extend_from_slice(&(units.len() as u32).to_le_bytes()); for u in units { out.extend_from_slice(&u.to_le_bytes()); }
    }
    fn os(out: &mut Vec<u8>, text: Option<&str>) { match text { None => out.extend_from_slice(&(-1i32).to_le_bytes()),
            Some(t) => { let units: Vec<u16> = t.encode_utf16().collect();
                out.extend_from_slice(&(units.len() as i32).to_le_bytes()); for u in units {
                    out.extend_from_slice(&u.to_le_bytes()); }
            }
        }
    }
    type Spec<'a> = (&'a str, bool, Option<&'a str>, i64, i64, i64, Option<&'a str>); fn blob(n: u32) -> String {
        format!("{n:032x}")
    }
    fn packet(rows: &[Spec], extras: impl Fn(&mut Vec<u8>)) -> Vec<u8> {
        let mut v = Vec::new(); v.extend_from_slice(&(rows.len() as u32).to_le_bytes());
        for (path, dir, b, size, modified, added, origin) in rows {
            s(&mut v, path); v.push(u8::from(*dir)); os(&mut v, *b); v.extend_from_slice(&size.to_le_bytes());
            v.extend_from_slice(&modified.to_le_bytes()); v.extend_from_slice(&added.to_le_bytes()); os(&mut v, *origin); }
        extras(&mut v); v
    }
    fn dir(path: &str) -> Spec<'_> { (path, true, None, 0, 10, 5, None)
    }
    fn file<'a>(path: &'a str, b: &'a str, size: i64) -> Spec<'a> { (path, false, Some(b), size, 20, 7, None)
    }
    struct Out { data: Vec<u8>, pos: usize, }
    impl Out { fn new(data: Vec<u8>) -> Self { Self { data, pos: 0 }
        }
        fn u32(&mut self) -> u32 {
            let v = u32::from_le_bytes(self.data[self.pos..self.pos + 4].try_into().unwrap()); self.pos += 4; v
        }
        fn i32(&mut self) -> i32 {
            let v = i32::from_le_bytes(self.data[self.pos..self.pos + 4].try_into().unwrap()); self.pos += 4; v
        }
        fn i64(&mut self) -> i64 {
            let v = i64::from_le_bytes(self.data[self.pos..self.pos + 8].try_into().unwrap()); self.pos += 8; v
        }
        fn u8(&mut self) -> u8 { let v = self.data[self.pos]; self.pos += 1; v
        }
        fn string(&mut self) -> String { let n = self.u32() as usize; let units: Vec<u16> = (0..n)
                .map(|i| u16::from_le_bytes([
                    self.data[self.pos + 2 * i], self.data[self.pos + 2 * i + 1], ]))
                .collect(); self.pos += 2 * n; String::from_utf16(&units).unwrap()
        }
        fn opt_string(&mut self) -> Option<String> { let n = self.i32(); if n == -1 { return None; }
            let units: Vec<u16> = (0..n as usize)
                .map(|i| u16::from_le_bytes([
                    self.data[self.pos + 2 * i], self.data[self.pos + 2 * i + 1], ]))
                .collect(); self.pos += 2 * n as usize; Some(String::from_utf16(&units).unwrap())
        }
        fn indices(&mut self) -> Vec<u32> { let n = self.u32(); (0..n).map(|_| self.u32()).collect()
        }
        fn done(&self) { assert_eq!(self.pos, self.data.len(), "trailing output bytes"); }
    }
    fn run(rows: &[Spec], a: i32, b: i32, extras: impl Fn(&mut Vec<u8>)) -> Out {
        Out::new(process(&packet(rows, extras), a, b).expect("native result"))
    }
    #[test]
    fn summary_counts_bytes_largest_depth_and_subtree() { let (b1, b2, b3) = (blob(1), blob(2), blob(3)); let rows = [
            dir("/docs"), file("/docs/a.txt", &b1, 100), file("/docs/گزارش.pdf", &b2, 250), dir("/empty"),
            file("/top.bin", &b3, 7), ]; let mut o = run(&rows, 1, 0, |v| v.push(0)); assert_eq!(o.u32(), 0);
        assert_eq!((o.u32(), o.u32(), o.i64(), o.i64(), o.u32(), o.i64()), (3, 2, 357, 250, 2, 20)); o.done();
        let mut o = run(&rows, 1, 0, |v| { v.push(1); s(v, "/docs/"); }); assert_eq!(o.u32(), 0);
        assert_eq!((o.u32(), o.u32(), o.i64(), o.i64(), o.u32(), o.i64()), (2, 1, 350, 250, 2, 20)); o.done();
        let mut o = run(&rows, 1, 0, |v| { v.push(1); s(v, "/missing"); }); assert_eq!(o.u32(), 1); o.done();
        let mut o = run(&[], 1, 0, |v| v.push(0)); assert_eq!(o.u32(), 0);
        assert_eq!((o.u32(), o.u32(), o.i64(), o.i64(), o.u32(), o.i64()), (0, 0, 0, 0, 0, 0)); o.done(); }
    #[test]
    fn list_children_tree_stat_with_persian_and_order() { let (b1, b2, b3) = (blob(1), blob(2), blob(3)); let rows = [
            file("/docs/z.txt", &b1, 1), dir("/docs"), file("/docs/الف.txt", &b2, 2), dir("/docs/sub"),
            file("/docs/sub/deep.txt", &b3, 3), dir("/other"),
        ]; let mut o = run(&rows, 2, 0, |v| s(v, "docs")); assert_eq!(o.u32(), 0);
        assert_eq!(o.indices(), vec![3, 0, 2]); o.done(); let mut o = run(&rows, 2, 0, |v| s(v, "/"));
        assert_eq!(o.u32(), 0); assert_eq!(o.indices(), vec![1, 5]); o.done();
        let mut o = run(&rows, 2, 0, |v| s(v, "/docs/z.txt")); assert_eq!(o.u32(), 1); // not a folder
        o.done(); let mut o = run(&rows, 3, 0, |v| s(v, "/docs")); assert_eq!(o.u32(), 0);
        assert_eq!(o.indices(), vec![1, 3, 4, 0, 2]); o.done(); let mut o = run(&rows, 3, 0, |v| s(v, "/"));
        assert_eq!(o.u32(), 0); assert_eq!(o.indices(), vec![1, 3, 4, 0, 2, 5]); o.done();
        let mut o = run(&rows, 4, 0, |v| s(v, "/docs/../docs/z.txt")); assert_eq!((o.u32(), o.u32()), (0, 0));
        o.done(); let mut o = run(&rows, 4, 0, |v| s(v, "/")); assert_eq!(o.u32(), 1); o.done();
        let mut o = run(&rows, 4, 0, |v| s(v, "/nope")); assert_eq!(o.u32(), 2); o.done(); }
    #[test]
    fn list_replicates_submap_ffff_quirk() { let b1 = blob(1); let rows = [file("/\u{ffff}x.txt", &b1, 1), dir("/a")];
        let mut o = run(&rows, 2, 0, |v| s(v, "/")); assert_eq!(o.u32(), 0);
        assert_eq!(o.indices(), vec![1]); // U+FFFF child excluded, as in Kotlin
        o.done(); let mut o = run(&rows, 4, 0, |v| s(v, "/\u{ffff}x.txt")); assert_eq!((o.u32(), o.u32()), (0, 0)); o.done(); }
    #[test]
    fn rename_plan_moves_subtree_and_preserves_check_order() { let (b1, b2) = (blob(1), blob(2)); let rows = [
            dir("/a"), file("/a/f.txt", &b1, 1), dir("/a/sub"), file("/a/sub/عکس.jpg", &b2, 2), dir("/b"),
        ]; let mut o = run(&rows, 5, 0, |v| { s(v, "/a"); s(v, "/b/الف"); }); assert_eq!(o.u32(), 0);
        assert_eq!(o.string(), "/a"); assert_eq!(o.string(), "/b/الف"); assert_eq!(o.u32(), 4); let moved: Vec<(u32, String)> =
            (0..4).map(|_| (o.u32(), o.string())).collect(); assert_eq!(moved, vec![
            (0, "/b/الف".into()), (1, "/b/الف/f.txt".into()), (2, "/b/الف/sub".into()), (3, "/b/الف/sub/عکس.jpg".into()),
        ]); o.done(); for (from, to, status) in [
            ("/", "/x", 1), ("/a", "/", 1), ("/a", "/a/", 2),           // same after normalisation
            ("/missing", "/missing", 2), // same wins over not-found
            ("/missing", "/x", 3), ("/a", "/b", 4),             // exists
            ("/a", "/a/inner", 5),       // into itself
            ("/a/f.txt", "/no-parent/x", 6), ] { let mut o = run(&rows, 5, 0, |v| { s(v, from); s(v, to); });
            assert_eq!(o.u32(), status, "{from} -> {to}"); o.string(); o.string(); o.done(); }
    }
    #[test]
    fn delete_and_mkdir_plans() { let b1 = blob(1); let rows = [dir("/a"), file("/a/f.txt", &b1, 1), dir("/empty")];
        let mut o = run(&rows, 6, 1, |v| s(v, "/a")); assert_eq!(o.u32(), 0); assert_eq!(o.string(), "/a");
        assert_eq!(o.indices(), vec![0, 1]); o.done(); let mut o = run(&rows, 6, 0, |v| s(v, "/a"));
        assert_eq!(o.u32(), 3); // not empty, non-recursive
        o.string(); o.done(); let mut o = run(&rows, 6, 0, |v| s(v, "/empty")); assert_eq!(o.u32(), 0);
        o.string(); assert_eq!(o.indices(), vec![2]); o.done(); for (path, status) in [("/", 1), ("/missing", 2)] {
            let mut o = run(&rows, 6, 1, |v| s(v, path)); assert_eq!(o.u32(), status); o.string(); o.done(); }
        for (path, status) in [
            ("/", 1), ("/a", 1), ("/a/new", 0), ("/new", 0), ("/missing/new", 2), ("/a/f.txt/new", 2), ] {
            let mut o = run(&rows, 7, 0, |v| s(v, path)); assert_eq!(o.u32(), status, "mkdir {path}"); o.string(); o.done(); }
    }
    #[test]
    fn write_plan_merges_old_entry_fields() { let b1 = blob(1); let rows = [
            dir("/a"), ("/a/f.txt", false, Some(b1.as_str()), 9, 20, 7, Some("/sdcard/f.txt")), ];
        let mut o = run(&rows, 8, 0, |v| { s(v, "/a/f.txt"); os(v, None); v.extend_from_slice(&100i64.to_le_bytes()); v.push(0);
            v.extend_from_slice(&0i64.to_le_bytes()); }); assert_eq!(o.u32(), 0); assert_eq!(o.string(), "/a/f.txt");
        assert_eq!((o.i32(), o.i64(), o.i64()), (1, 7, 100));
        assert_eq!(o.opt_string().as_deref(), Some("/sdcard/f.txt")); o.done(); let mut o = run(&rows, 8, 0, |v| {
            s(v, "/a/جدید.txt"); os(v, Some("/sdcard/جدید.txt"));
            v.extend_from_slice(&100i64.to_le_bytes()); v.push(1); v.extend_from_slice(&55i64.to_le_bytes());
        }); assert_eq!(o.u32(), 0); assert_eq!(o.string(), "/a/جدید.txt"); assert_eq!((o.i32(), o.i64(), o.i64()), (-1, 100, 55));
        assert_eq!(o.opt_string().as_deref(), Some("/sdcard/جدید.txt")); o.done();
        for (path, status) in [("/", 1), ("/a", 1), ("/missing/f", 2)] { let mut o = run(&rows, 8, 0, |v| {
                s(v, path); os(v, None); v.extend_from_slice(&1i64.to_le_bytes()); v.push(0);
                v.extend_from_slice(&0i64.to_le_bytes()); }); assert_eq!(o.u32(), status, "write {path}"); o.string(); o.done(); }
    }
    #[test]
    fn normalize_name_parent_breadcrumbs() { for (input, norm, name, parent, depth) in [
            ("", "/", "", "/", 0), ("/", "/", "", "/", 0), ("a\\b\\.\\c\\..\\d", "/a/b/d", "d", "/a/b", 3),
            ("/../../x", "/x", "x", "/", 1), ("//a///b//", "/a/b", "b", "/a", 2),
            ("/اسناد/گزارش", "/اسناد/گزارش", "گزارش", "/اسناد", 2), ] {
            let mut o = run(&[], 9, 0, |v| s(v, input)); assert_eq!(o.u32(), 0);
            assert_eq!(o.string(), norm, "normalize {input}"); assert_eq!(o.string(), name);
            assert_eq!(o.string(), parent); assert_eq!(o.u32(), depth); let crumbs: Vec<String> = {
                let n = o.u32(); (0..n).map(|_| o.string()).collect()
            }; assert_eq!(crumbs.first().map(|c| c.as_str()), Some("/"));
            assert_eq!(crumbs.last().map(|c| c.as_str()), Some(norm)); assert_eq!(crumbs.len() as u32, depth + 1); o.done(); }
    }
    fn blob_packet(name: &str, size: i64, header: &[u8], file_len: i64) -> Vec<u8> { packet(&[], |v| {
            s(v, name); v.extend_from_slice(&size.to_le_bytes());
            v.extend_from_slice(&(header.len() as u32).to_le_bytes()); v.extend_from_slice(header);
            v.extend_from_slice(&file_len.to_le_bytes()); })
    }
    fn header(id: u32, chunk_log: u8) -> Vec<u8> {
        let mut h = vec![0u8; 64]; h[..8].copy_from_slice(b"STRAVLT1"); h[8] = 1; h[9] = chunk_log;
        h[16..32].copy_from_slice(&id.to_be_bytes().repeat(4)); h
    }
    #[test]
    fn blob_check_math_and_rejection() { let name = format!("{:08x}", 0x0102_0304u32).repeat(4);
        let mut o = Out::new(process(&blob_packet(&name, 0, &header(0x0102_0304, 16), 80), 10, 0).unwrap());
        assert_eq!((o.u32(), o.i64(), o.i64(), o.u32()), (0, 80, 1, 16)); o.done(); let expected = 64 + 65536 + 16;
        let mut o = Out::new(process(&blob_packet(&name, 65536, &header(0x0102_0304, 16), expected), 10, 0).unwrap());
        assert_eq!((o.u32(), o.i64(), o.i64(), o.u32()), (0, expected, 1, 16)); o.done(); let expected = 64 + 65537 + 32;
        let mut o = Out::new(process(&blob_packet(&name, 65537, &header(0x0102_0304, 16), expected - 1), 10, 0).unwrap());
        assert_eq!((o.u32(), o.i64(), o.i64(), o.u32()), (1, expected, 2, 16)); o.done();
        let mut bad = header(0x0102_0304, 16); bad[0] = b'X'; for (n, size, h, len) in [
            (name.as_str(), 0, bad, 80), (name.as_str(), 0, header(0x0102_0304, 11), 80),
            (name.as_str(), 0, header(0x0102_0304, 25), 80), (name.as_str(), 0, header(0x0506_0708, 16), 80),
            (name.as_str(), 0, header(0x0102_0304, 16)[..63].to_vec(), 80), ("XYZ", 0, header(0x0102_0304, 16), 80),
            (name.as_str(), -1, header(0x0102_0304, 16), 80), ] {
            let mut o = Out::new(process(&blob_packet(n, size, &h, len), 10, 0).unwrap());
            assert_eq!(o.u32(), 1); o.i64(); o.i64(); o.u32(); o.done(); }
        let mut o = Out::new(process(
            &blob_packet(&name, i64::MAX - 10, &header(0x0102_0304, 12), i64::MAX), 10, 0,
        ).unwrap()); assert_eq!(o.u32(), 1); o.i64(); o.i64(); o.u32(); o.done(); }
    #[test]
    fn garbage_plan_keeps_referenced_and_in_flight() {
        let (b1, b2, b3, b4) = (blob(1), blob(2), blob(3), blob(4)); let rows = [file("/a", &b1, 1), dir("/d")];
        let names = [&b1, &b2, &b3, "not-a-blob", "index.bin"]; let mut o = run(&rows, 11, 0, |v| {
            v.extend_from_slice(&(names.len() as u32).to_le_bytes()); for n in names { s(v, n); }
            v.extend_from_slice(&1u32.to_le_bytes()); s(v, &b3); // in flight
            let _ = &b4; }); assert_eq!(o.u32(), 0); assert_eq!(o.indices(), vec![1]); // only b2 is collectable
        o.done(); }
    #[test]
    fn load_plan_generation_decisions() { let (b1, b2) = (blob(1), blob(2)); let primary = [file("/a", &b1, 1)];
        let backup = [file("/a", &b2, 1), dir("/d")]; let extras = |p: bool, bk: bool, present: bool| { move |v: &mut Vec<u8>| {
                v.push(u8::from(p)); v.push(u8::from(bk)); v.push(u8::from(present));
                v.extend_from_slice(&(backup.len() as u32).to_le_bytes()); for (path, d, bl, size, m, ad, origin) in backup {
                    s(v, path); v.push(u8::from(d)); os(v, bl); v.extend_from_slice(&size.to_le_bytes());
                    v.extend_from_slice(&m.to_le_bytes()); v.extend_from_slice(&ad.to_le_bytes()); os(v, origin); }
            }
        }; let mut o = run(&primary, 12, 0, extras(true, true, true)); assert_eq!(o.u32(), 0);
        assert_eq!(o.u32(), 2); assert_eq!(o.string(), b1); assert_eq!(o.string(), b2); o.done();
        let mut o = run(&primary, 12, 0, |v| { v.push(1); v.push(0); v.push(0); v.extend_from_slice(&0u32.to_le_bytes());
        }); assert_eq!(o.u32(), 0); assert_eq!(o.u32(), 1); assert_eq!(o.string(), b1); o.done();
        let mut o = run(&primary, 12, 0, extras(true, false, true)); assert_eq!(o.u32(), 1); o.done();
        let mut o = run(&[], 12, 0, extras(false, true, true)); assert_eq!(o.u32(), 2); o.done();
        let mut o = run(&[], 12, 0, extras(false, false, true)); assert_eq!(o.u32(), 3); o.done(); }
    #[test]
    fn restore_plan_origin_fallback_empty_dirs_and_totals() { let (b1, b2, b3) = (blob(1), blob(2), blob(3)); let rows = [
            dir("/docs"), ("/docs/a.txt", false, Some(b1.as_str()), 10, 20, 7, Some("/sdcard/a.txt")),
            file("/docs/b.txt", &b2, 20), dir("/docs/empty"), dir("/docs/sub"), file("/docs/sub/c.txt", &b3, 30),
        ]; let mut o = run(&rows, 13, 0, |v| { s(v, "/docs"); s(v, "/fallback"); }); assert_eq!(o.u32(), 0);
        assert_eq!(o.string(), "/docs"); assert_eq!(o.u32(), 6); let plan: Vec<(u32, u8, String, String)> = (0..6)
            .map(|_| (o.u32(), o.u8(), o.string(), o.string()))
            .collect(); assert_eq!(plan, vec![
            (0, 0, "/fallback/docs".into(), "docs".into()), (4, 0, "/fallback/docs/sub".into(), "sub".into()),
            (1, 0, "/sdcard/a.txt".into(), "a.txt".into()), (2, 0, "/fallback/docs/b.txt".into(), "b.txt".into()),
            (3, 1, "/fallback/docs/empty".into(), "empty".into()), (5, 0, "/fallback/docs/sub/c.txt".into(), "c.txt".into()),
        ]); assert_eq!((o.i64(), o.u32()), (60, 3)); assert_eq!(o.indices(), vec![3, 4, 0]); o.done();
        let mut o = run(&rows, 13, 0, |v| { s(v, "/docs/b.txt"); s(v, "/fb/"); }); assert_eq!(o.u32(), 0);
        o.string(); assert_eq!(o.u32(), 1); assert_eq!(o.u32(), 2); assert_eq!(o.u8(), 0);
        assert_eq!(o.string(), "/fb/b.txt"); assert_eq!(o.string(), "b.txt");
        assert_eq!((o.i64(), o.u32()), (20, 1)); assert_eq!(o.indices(), Vec::<u32>::new()); o.done();
        let mut o = run(&rows, 13, 0, |v| { s(v, "/missing"); s(v, "/fb"); }); assert_eq!(o.u32(), 1);
        assert_eq!(o.string(), "/missing"); o.done(); }
    #[test]
    fn import_plan_conflicts_and_unique_names() { let (b1, b2, b3) = (blob(1), blob(2), blob(3)); let rows = [
            dir("/in"), file("/in/report.pdf", &b1, 1), file("/in/report (1).pdf", &b2, 1), dir("/in/folder"),
            file("/in/.hidden", &b3, 1), ]; let plan = |name: &str, is_dir: bool, conflict: u8| { run(&rows, 14, 0, |v| {
                s(v, "/in"); s(v, name); v.push(u8::from(is_dir)); v.push(conflict); })
        }; let mut o = plan("new.txt", false, 0); assert_eq!(o.u32(), 0); o.string();
        assert_eq!(o.opt_string().as_deref(), Some("/in/new.txt")); o.done();
        let mut o = plan("report.pdf", false, 0); assert_eq!(o.u32(), 2); o.string();
        assert_eq!(o.opt_string(), None); o.done(); let mut o = plan("report.pdf", false, 1); assert_eq!(o.u32(), 0); o.string();
        assert_eq!(o.opt_string().as_deref(), Some("/in/report.pdf")); o.done();
        let mut o = plan("report.pdf", false, 2); assert_eq!(o.u32(), 0); o.string();
        assert_eq!(o.opt_string().as_deref(), Some("/in/report (2).pdf")); o.done();
        let mut o = plan("folder", true, 2); assert_eq!(o.u32(), 0); o.string();
        assert_eq!(o.opt_string().as_deref(), Some("/in/folder (1)")); o.done();
        let mut o = plan(".hidden", false, 2); assert_eq!(o.u32(), 0); o.string();
        assert_eq!(o.opt_string().as_deref(), Some("/in/.hidden (1)")); o.done(); let mut o = run(&rows, 14, 0, |v| {
            s(v, "/missing"); s(v, "x"); v.push(0); v.push(0);
        }); assert_eq!(o.u32(), 1); o.string(); assert_eq!(o.opt_string(), None); o.done(); assert!(process(&packet(&rows, |v| {
            s(v, "/in"); s(v, "a/b"); v.push(0); v.push(0); }), 14, 0).is_none()); }
    #[test]
    fn opened_plan_and_sort_names() { let mut o = run(&[], 15, 0, |v| {
            v.extend_from_slice(&4u32.to_le_bytes()); for (stamp, len, cur_stamp, cur_len, is_file) in [
                (10i64, 5i64, 10i64, 5i64, true),   // unchanged
                (10, 5, 11, 5, true),               // stamp changed
                (10, 5, 10, 6, true),               // length changed
                (10, 5, 99, 99, false),             // gone: not saved
            ] { for n in [stamp, len, cur_stamp, cur_len] { v.extend_from_slice(&n.to_le_bytes()); }
                v.push(u8::from(is_file)); }
        }); assert_eq!(o.u32(), 0); assert_eq!(o.indices(), vec![1, 2]); o.done();
        let names = ["ب.txt", "a.txt", "الف.txt", "a.txt"]; let mut o = run(&[], 16, 0, |v| {
            v.extend_from_slice(&(names.len() as u32).to_le_bytes()); for n in names { s(v, n); }
        }); assert_eq!(o.u32(), 0); assert_eq!(o.indices(), vec![1, 3, 2, 0]); o.done(); }
    #[test]
    fn malformed_and_over_bound_inputs_fall_back() { let b1 = blob(1); let rows = [dir("/a"), file("/a/f", &b1, 1)];
        assert!(process(&packet(&rows, |v| s(v, "/a")), 99, 0).is_none());
        assert!(process(&packet(&rows, |v| s(v, "/a")), 2, 1).is_none());
        assert!(process(&packet(&rows, |v| s(v, "/a")), 6, 2).is_none());
        let mut p = packet(&rows, |v| s(v, "/a")); p.push(0); assert!(process(&p, 2, 0).is_none());
        let p = packet(&rows, |v| s(v, "/a")); assert!(process(&p[..p.len() - 3], 2, 0).is_none());
        let mut p = Vec::new(); p.extend_from_slice(&((MAX_ROWS + 1) as u32).to_le_bytes()); assert!(process(&p, 1, 0).is_none());
        for bad in [
            vec![dir("/a"), dir("/a")], vec![dir("a")], vec![dir("/a/./b")], vec![dir("/a/../b")], vec![dir("/a\\b")],
            vec![dir("/")], vec![dir("/a//b")], ] { assert!(process(&packet(&bad, |v| v.push(0)), 1, 0).is_none(), "{bad:?}"); }
        let bad: Vec<Spec> = vec![("/a", true, Some(b1.as_str()), 0, 0, 0, None)];
        assert!(process(&packet(&bad, |v| v.push(0)), 1, 0).is_none());
        let bad: Vec<Spec> = vec![("/a", false, None, 0, 0, 0, None)];
        assert!(process(&packet(&bad, |v| v.push(0)), 1, 0).is_none());
        let bad: Vec<Spec> = vec![("/a", false, Some(b1.as_str()), -5, 0, 0, None)];
        assert!(process(&packet(&bad, |v| v.push(0)), 1, 0).is_none());
        let deep = format!("/{}", vec!["d"; MAX_DEPTH + 1].join("/"));
        let bad: Vec<Spec> = vec![(deep.as_str(), true, None, 0, 0, 0, None)];
        assert!(process(&packet(&bad, |v| v.push(0)), 1, 0).is_none());
        let b2 = blob(2); let rows = [file("/a", &b1, i64::MAX), file("/b", &b2, 1)];
        assert!(process(&packet(&rows, |v| v.push(0)), 1, 0).is_none()); }
}
