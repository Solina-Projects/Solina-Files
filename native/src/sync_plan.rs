//! Pure, bounded synchronization decisions. The caller collects and validates
//! filesystem snapshots (including hashes) and never passes filesystem paths.
//! The planner cannot perform I/O or choose a direction for an unresolved conflict.
const MISSING: i32 = 0;
const FILE: i32 = 1;
const DIR: i32 = 2;
const UNSAFE: i32 = 3;
const SKIP: u8 = 0;
const UPLOAD: u8 = 1;
const DOWNLOAD: u8 = 2;
const DELETE_LOCAL: u8 = 3;
const DELETE_REMOTE: u8 = 4;
const CREATE_LOCAL: u8 = 5;
const CREATE_REMOTE: u8 = 6;
const CONFLICT: u8 = 7;
const BLOCKED: u8 = 8;
const KEEP: u8 = 9;

// Bits 0..1 local type, 2..3 remote type, 4 equal content, 5 blocked
// path/ancestor, 6..8 common-history state (0 none; 1 local changed; 2 remote
// changed; 3 both changed; 4 neither changed). History is never inferred from clocks.
pub fn plan(rows: &[i32], direction: i32, mirror: bool) -> Option<Vec<u8>> {
    if rows.len() > 100_000 || !(0..=2).contains(&direction) {
        return None;
    }
    rows.iter().map(|&row| decide(row, direction, mirror)).collect()
}

fn decide(row: i32, direction: i32, mirror: bool) -> Option<u8> {
    if row < 0 || row & !0x1ff != 0 || row >> 6 > 4 { return None; }
    let l = row & 3;
    let r = (row >> 2) & 3;
    let equal = row & 16 != 0;
    let history = row >> 6;
    if row & 32 != 0 || l == UNSAFE || r == UNSAFE ||
        (l != MISSING && r != MISSING && l != r) {
        return Some(BLOCKED);
    }
    if l == r && (l != FILE || equal) { return Some(SKIP); }
    let upload = if l == DIR { CREATE_REMOTE } else { UPLOAD };
    let download = if r == DIR { CREATE_LOCAL } else { DOWNLOAD };
    Some(match direction {
        0 => if l != MISSING { upload } else if mirror && r == FILE { DELETE_REMOTE } else { KEEP },
        1 => if r != MISSING { download } else if mirror && l == FILE { DELETE_LOCAL } else { KEEP },
        _ => if l == MISSING || r == MISSING {
            if history != 0 { CONFLICT } else if l == MISSING { download } else { upload }
        } else {
            match history { 1 => UPLOAD, 2 => DOWNLOAD, _ => CONFLICT }
        }
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    fn row(l: i32, r: i32, equal: bool, history: i32) -> i32 {
        l | (r << 2) | ((equal as i32) << 4) | (history << 6)
    }
    #[test]
    fn one_way_is_non_destructive_unless_mirror_explicit() {
        let facts = [row(FILE, MISSING, false, 0), row(MISSING, FILE, false, 0),
            row(FILE, FILE, false, 0), row(FILE, FILE, true, 0),
            row(MISSING, DIR, false, 0), row(DIR, MISSING, false, 0)];
        assert_eq!(plan(&facts, 0, false).unwrap(), [UPLOAD, KEEP, UPLOAD, SKIP, KEEP, CREATE_REMOTE]);
        assert_eq!(plan(&facts, 0, true).unwrap(), [UPLOAD, DELETE_REMOTE, UPLOAD, SKIP, KEEP, CREATE_REMOTE]);
        assert_eq!(plan(&facts, 1, true).unwrap(), [DELETE_LOCAL, DOWNLOAD, DOWNLOAD, SKIP, CREATE_LOCAL, KEEP]);
    }
    #[test]
    fn two_way_uses_history_not_clock_and_never_automatically_deletes() {
        let facts = [row(FILE, FILE, false, 0), row(FILE, FILE, false, 1),
            row(FILE, FILE, false, 2), row(FILE, FILE, false, 3),
            row(MISSING, FILE, false, 1), row(MISSING, FILE, false, 0),
            row(FILE, FILE, true, 3)];
        assert_eq!(plan(&facts, 2, true).unwrap(), [CONFLICT, UPLOAD, DOWNLOAD, CONFLICT, CONFLICT, DOWNLOAD, SKIP]);
    }
    #[test]
    fn links_type_conflicts_and_blocked_descendants_are_never_actions() {
        let facts = [row(FILE, DIR, false, 0), row(UNSAFE, MISSING, false, 0), row(FILE,MISSING,false,0)|32];
        for direction in 0..=2 {
            assert_eq!(plan(&facts, direction, true).unwrap(), [BLOCKED; 3]);
        }
        assert!(plan(&[-1], 0, false).is_none());
        assert!(plan(&[], 3, false).is_none());
        assert!(plan(&vec![0;100_001], 1, true).is_none());
    }
}
