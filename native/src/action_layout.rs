//! Zoned action-layout engine (tool op 99) for `core/model/ActionLayout.kt`.
//!
//! Enum values cross the boundary as ordinal indices; Kotlin supplies the
//! enum names, default zonings and caps wherever text or defaults are
//! involved, so this file holds no second copy of the layout tables.
//! Returning `None` always means "run the existing Kotlin path", including
//! for inputs where Kotlin would throw (empty zone list, negative cap).
//!
//! Packet: first byte is the subcommand; integers are big-endian.
//!   string  = u32 UTF-16 unit count + UTF-16BE units (lone surrogates kept)
//!   names   = u16 count + that many strings (the enum entries, in order)
//!   zoned   = u16 zone count + per zone (u16 item count + u16 indices)
//!   caps    = u16 cap count + i32 caps (missing caps mean Int.MAX_VALUE,
//!             extra caps are ignored, exactly like Kotlin's getOrElse)
//! Subcommands:
//!   0 moveTo:    u16 enumCount, zoned, caps, u16 item, i32 zone, i32 index
//!                -> zoned
//!   1 dropAt:    u16 enumCount, zoned, caps, u16 item, i32 flatIndex
//!                -> zoned
//!   2 flat:      u16 enumCount, zoned -> u16 slots, per slot
//!                u8 kind (0 header, 1 item), u16 a, u16 b where a header is
//!                (zone, zone) and an item is (index, zone)
//!   3 zoneOf:    u16 enumCount, zoned, u16 item -> i32 zone or -1
//!   4 spilledBy: u16 enumCount, zoned before, zoned after, u16 item
//!                -> u16 count + u16 indices
//!   5 encode:    names, zoned -> string "A,B;C" (zones ';', items ',')
//!   6 decode:    names, zoned defaults, caps, u8 hasText, string?
//!                -> zoned
//!   7 layout encode: 4 sections of (names, zoned) in b/s/q/f order
//!                -> string "b=..|s=..|q=..|f=.."
//!   8 layout decode: u8 hasText, string?, then 4 sections of
//!                (names, zoned defaults, caps) in b/s/q/f order
//!                -> 4 zoned values in b/s/q/f order

const MAX_INPUT: usize = 4 * 1024 * 1024;
const MAX_TEXT: usize = 262_144;
const MAX_NAME: usize = 1_024;
const MAX_ENUM: usize = 1_024;
const MAX_ZONES: usize = 64;
const MAX_ZONE_ITEMS: usize = 4_096;
const MAX_TOTAL_ITEMS: usize = 4_096;
const MAX_CAPS: usize = 64;

type Zoned = Vec<Vec<u16>>;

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
    fn u16(&mut self) -> Option<u16> {
        Some(u16::from_be_bytes(self.take(2)?.try_into().ok()?))
    }
    fn u32(&mut self) -> Option<u32> {
        Some(u32::from_be_bytes(self.take(4)?.try_into().ok()?))
    }
    fn i32(&mut self) -> Option<i32> {
        Some(i32::from_be_bytes(self.take(4)?.try_into().ok()?))
    }
    fn string(&mut self, max: usize) -> Option<Vec<u16>> {
        let n = self.u32()? as usize;
        if n > max {
            return None;
        }
        let bytes = self.take(n * 2)?;
        Some(
            bytes
                .chunks_exact(2)
                .map(|c| u16::from_be_bytes([c[0], c[1]]))
                .collect(),
        )
    }
    fn names(&mut self) -> Option<Vec<Vec<u16>>> {
        let n = self.u16()? as usize;
        if n > MAX_ENUM {
            return None;
        }
        (0..n).map(|_| self.string(MAX_NAME)).collect()
    }
    /// A zoned value; every index must be below `limit` (enum count or the
    /// supplied names count) so a corrupt packet cannot invent actions.
    fn zoned(&mut self, limit: usize) -> Option<Zoned> {
        let zones = self.u16()? as usize;
        if zones > MAX_ZONES {
            return None;
        }
        let mut total = 0usize;
        let mut out = Vec::with_capacity(zones);
        for _ in 0..zones {
            let n = self.u16()? as usize;
            if n > MAX_ZONE_ITEMS {
                return None;
            }
            total += n;
            if total > MAX_TOTAL_ITEMS {
                return None;
            }
            let mut zone = Vec::with_capacity(n);
            for _ in 0..n {
                let index = self.u16()?;
                if index as usize >= limit {
                    return None;
                }
                zone.push(index);
            }
            out.push(zone);
        }
        Some(out)
    }
    fn caps(&mut self) -> Option<Vec<i32>> {
        let n = self.u16()? as usize;
        if n > MAX_CAPS {
            return None;
        }
        (0..n).map(|_| self.i32()).collect()
    }
    fn enum_count(&mut self) -> Option<usize> {
        let n = self.u16()? as usize;
        (1..=MAX_ENUM).contains(&n).then_some(n)
    }
    fn item(&mut self, limit: usize) -> Option<u16> {
        let index = self.u16()?;
        (index as usize >= limit)
            .then_some(())
            .map_or(Some(index), |_| None)
    }
    fn optional_text(&mut self) -> Option<Option<Vec<u16>>> {
        match self.u8()? {
            0 => Some(None),
            1 => Some(Some(self.string(MAX_TEXT)?)),
            _ => None,
        }
    }
    fn done(&self) -> bool {
        self.data.is_empty()
    }
}

fn write_zoned(out: &mut Vec<u8>, zoned: &Zoned) {
    out.extend_from_slice(&(zoned.len() as u16).to_be_bytes());
    for zone in zoned {
        out.extend_from_slice(&(zone.len() as u16).to_be_bytes());
        for index in zone {
            out.extend_from_slice(&index.to_be_bytes());
        }
    }
}

fn write_string(out: &mut Vec<u8>, units: &[u16]) {
    out.extend_from_slice(&(units.len() as u32).to_be_bytes());
    for unit in units {
        out.extend_from_slice(&unit.to_be_bytes());
    }
}

fn zone_of(zoned: &Zoned, item: u16) -> i32 {
    zoned
        .iter()
        .position(|zone| zone.contains(&item))
        .map_or(-1, |zone| zone as i32)
}

/// Kotlin `spill`: for each zone but the last, move overflow from the end
/// of the zone to the front of the next, one at a time (so a spilled block
/// keeps its order), sparing `keep` when it sits last by taking the item
/// before it instead. A negative cap makes Kotlin remove until it throws
/// on the empty zone, so it falls back here.
fn spill(mut lists: Zoned, caps: &[i32], keep: Option<u16>) -> Option<Zoned> {
    if lists.is_empty() {
        return Some(lists);
    }
    for z in 0..lists.len() - 1 {
        let cap = caps.get(z).copied().unwrap_or(i32::MAX);
        if cap < 0 {
            return None;
        }
        while lists[z].len() > cap as usize {
            let zone = &mut lists[z];
            let victim = if zone.last() == keep.as_ref() && zone.len() >= 2 {
                zone.remove(zone.len() - 2)
            } else {
                zone.remove(zone.len() - 1)
            };
            lists[z + 1].insert(0, victim);
        }
    }
    Some(lists)
}

fn move_to(zoned: Zoned, caps: &[i32], item: u16, zone: i32, index: i32) -> Option<Zoned> {
    if zoned.is_empty() {
        return None; // Kotlin coerceIn(0, -1) throws
    }
    let mut lists = zoned;
    for list in &mut lists {
        if let Some(at) = list.iter().position(|&value| value == item) {
            list.remove(at);
        }
    }
    let z = zone.clamp(0, lists.len() as i32 - 1) as usize;
    let at = index.clamp(0, lists[z].len() as i32) as usize;
    lists[z].insert(at, item);
    spill(lists, caps, Some(item))
}

fn drop_at(zoned: Zoned, caps: &[i32], item: u16, flat_index: i32) -> Option<Zoned> {
    if zoned.is_empty() {
        return None; // Kotlin coerceIn(1, 0) throws
    }
    // Flat slots without the dragged item, headers kept in place.
    let mut rest: Vec<(bool, u16)> = Vec::new(); // (is_header, zone or item)
    for (zone, items) in zoned.iter().enumerate() {
        rest.push((true, zone as u16));
        for &value in items {
            if value != item {
                rest.push((false, value));
            }
        }
    }
    let at = flat_index.clamp(1, rest.len() as i32) as usize;
    rest.insert(at, (false, item));
    let mut lists: Zoned = vec![Vec::new(); zoned.len()];
    let mut current = 0usize;
    for (is_header, value) in rest {
        if is_header {
            current = value as usize;
        } else {
            lists[current].push(value);
        }
    }
    spill(lists, caps, Some(item))
}

fn flat(zoned: &Zoned) -> Vec<u8> {
    let slots = zoned.len() + zoned.iter().map(Vec::len).sum::<usize>();
    let mut out = Vec::with_capacity(2 + slots * 5);
    out.extend_from_slice(&(slots as u16).to_be_bytes());
    for (zone, items) in zoned.iter().enumerate() {
        out.push(0);
        out.extend_from_slice(&(zone as u16).to_be_bytes());
        out.extend_from_slice(&(zone as u16).to_be_bytes());
        for &item in items {
            out.push(1);
            out.extend_from_slice(&item.to_be_bytes());
            out.extend_from_slice(&(zone as u16).to_be_bytes());
        }
    }
    out
}

fn spilled_by(before: &Zoned, after: &Zoned, item: u16) -> Vec<u8> {
    let kept: Vec<u16> = before
        .first()
        .map_or(&[][..], Vec::as_slice)
        .iter()
        .copied()
        .filter(|&value| value != item && zone_of(after, value) > 0)
        .collect();
    let mut out = Vec::with_capacity(2 + kept.len() * 2);
    out.extend_from_slice(&(kept.len() as u16).to_be_bytes());
    for value in kept {
        out.extend_from_slice(&value.to_be_bytes());
    }
    out
}

fn encode_zoned(names: &[Vec<u16>], zoned: &Zoned) -> Vec<u16> {
    let mut out = Vec::new();
    for (zone_at, zone) in zoned.iter().enumerate() {
        if zone_at > 0 {
            out.push(';' as u16);
        }
        for (item_at, &item) in zone.iter().enumerate() {
            if item_at > 0 {
                out.push(',' as u16);
            }
            out.extend_from_slice(&names[item as usize]);
        }
    }
    out
}

fn is_whitespace(unit: u16) -> bool {
    matches!(
        unit,
        0x0009..=0x000D
            | 0x001C..=0x001F
            | 0x0020
            | 0x00A0
            | 0x1680
            | 0x2000..=0x200A
            | 0x2028
            | 0x2029
            | 0x202F
            | 0x205F
            | 0x3000
    )
}

fn is_blank(units: &[u16]) -> bool {
    units.iter().all(|&unit| is_whitespace(unit))
}

fn trim(units: &[u16]) -> &[u16] {
    let start = units
        .iter()
        .position(|&u| !is_whitespace(u))
        .unwrap_or(units.len());
    let end = units
        .iter()
        .rposition(|&u| !is_whitespace(u))
        .map_or(start, |at| at + 1);
    &units[start..end]
}

/// Kotlin split(Char): every part is kept, including empty and trailing.
fn split<'a>(units: &'a [u16], separator: u16) -> Vec<&'a [u16]> {
    let mut parts = Vec::new();
    let mut start = 0;
    for (at, &unit) in units.iter().enumerate() {
        if unit == separator {
            parts.push(&units[start..at]);
            start = at + 1;
        }
    }
    parts.push(&units[start..]);
    parts
}

fn decode_zoned(
    text: Option<&[u16]>,
    names: &[Vec<u16>],
    defaults: &Zoned,
    caps: &[i32],
) -> Option<Zoned> {
    let Some(text) = text.filter(|text| !is_blank(text)) else {
        return Some(defaults.clone()); // returned unspilled, as in Kotlin
    };
    let parts = split(text, ';' as u16);
    let mut seen = vec![false; names.len()];
    let mut lists: Zoned = Vec::with_capacity(defaults.len());
    for zone in 0..defaults.len() {
        let part = parts.get(zone).copied().unwrap_or(&[]);
        let mut list = Vec::new();
        for raw in split(part, ',' as u16) {
            let name = trim(raw);
            if let Some(index) = names
                .iter()
                .position(|candidate| candidate.as_slice() == name)
            {
                if !seen[index] {
                    seen[index] = true;
                    list.push(index as u16);
                }
            }
        }
        lists.push(list);
    }
    let last = defaults.len().checked_sub(1);
    for (index, &present) in seen.iter().enumerate() {
        if present {
            continue;
        }
        // With no default zones Kotlin indexes lists[-1] and throws.
        let last = last?;
        let home = match zone_of(defaults, index as u16) {
            zone if zone >= 0 => (zone.max(1) as usize).min(last),
            _ => last,
        };
        lists[home].push(index as u16);
    }
    spill(lists, caps, None)
}

fn layout_decode(reader: &mut Reader) -> Option<Vec<u8>> {
    let text = reader.optional_text()?;
    let mut sections = Vec::with_capacity(4);
    for _ in 0..4 {
        let names = reader.names()?;
        let defaults = reader.zoned(names.len())?;
        let caps = reader.caps()?;
        sections.push((names, defaults, caps));
    }
    if !reader.done() {
        return None;
    }
    let Some(text) = text.filter(|text| !is_blank(text)) else {
        let mut out = Vec::new();
        for (_, defaults, _) in &sections {
            write_zoned(&mut out, defaults);
        }
        return Some(out);
    };
    // Kotlin: split('|'), keep parts with '=' past position 0, later keys
    // overwrite earlier ones, keys are not trimmed.
    let mut values: [Option<&[u16]>; 4] = [None; 4];
    for part in split(&text, '|' as u16) {
        let Some(eq) = part.iter().position(|&unit| unit == '=' as u16) else {
            continue;
        };
        if eq == 0 {
            continue;
        }
        let slot = match &part[..eq] {
            key if key == ['b' as u16] => 0,
            key if key == ['s' as u16] => 1,
            key if key == ['q' as u16] => 2,
            key if key == ['f' as u16] => 3,
            _ => continue,
        };
        values[slot] = Some(&part[eq + 1..]);
    }
    let mut out = Vec::new();
    for (slot, (names, defaults, caps)) in sections.iter().enumerate() {
        let decoded = if slot == 3 {
            // Floating: missing, blank, or all-blank segments keep the
            // default instead of home-inserting everything into zone 1.
            match values[slot] {
                Some(value)
                    if !is_blank(value)
                        && !split(value, ';' as u16).iter().all(|part| is_blank(part)) =>
                {
                    decode_zoned(Some(value), names, defaults, caps)?
                }
                _ => defaults.clone(),
            }
        } else {
            decode_zoned(values[slot], names, defaults, caps)?
        };
        write_zoned(&mut out, &decoded);
    }
    Some(out)
}

pub fn process(data: &[u8]) -> Option<Vec<u8>> {
    if data.len() > MAX_INPUT {
        return None;
    }
    let mut reader = Reader { data };
    let out = match reader.u8()? {
        0 => {
            let limit = reader.enum_count()?;
            let zoned = reader.zoned(limit)?;
            let caps = reader.caps()?;
            let item = reader.item(limit)?;
            let zone = reader.i32()?;
            let index = reader.i32()?;
            let mut out = Vec::new();
            write_zoned(&mut out, &move_to(zoned, &caps, item, zone, index)?);
            out
        }
        1 => {
            let limit = reader.enum_count()?;
            let zoned = reader.zoned(limit)?;
            let caps = reader.caps()?;
            let item = reader.item(limit)?;
            let flat_index = reader.i32()?;
            let mut out = Vec::new();
            write_zoned(&mut out, &drop_at(zoned, &caps, item, flat_index)?);
            out
        }
        2 => {
            let limit = reader.enum_count()?;
            flat(&reader.zoned(limit)?)
        }
        3 => {
            let limit = reader.enum_count()?;
            let zoned = reader.zoned(limit)?;
            let item = reader.item(limit)?;
            zone_of(&zoned, item).to_be_bytes().to_vec()
        }
        4 => {
            let limit = reader.enum_count()?;
            let before = reader.zoned(limit)?;
            let after = reader.zoned(limit)?;
            let item = reader.item(limit)?;
            spilled_by(&before, &after, item)
        }
        5 => {
            let names = reader.names()?;
            let zoned = reader.zoned(names.len())?;
            let mut out = Vec::new();
            write_string(&mut out, &encode_zoned(&names, &zoned));
            out
        }
        6 => {
            let names = reader.names()?;
            let defaults = reader.zoned(names.len())?;
            let caps = reader.caps()?;
            let text = reader.optional_text()?;
            let mut out = Vec::new();
            write_zoned(
                &mut out,
                &decode_zoned(text.as_deref(), &names, &defaults, &caps)?,
            );
            out
        }
        7 => {
            let mut units = Vec::new();
            for (slot, key) in ['b', 's', 'q', 'f'].iter().enumerate() {
                let names = reader.names()?;
                let zoned = reader.zoned(names.len())?;
                if slot > 0 {
                    units.push('|' as u16);
                }
                units.push(*key as u16);
                units.push('=' as u16);
                units.extend(encode_zoned(&names, &zoned));
            }
            let mut out = Vec::new();
            write_string(&mut out, &units);
            out
        }
        8 => return layout_decode(&mut reader),
        _ => return None,
    };
    reader.done().then_some(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn put_string(data: &mut Vec<u8>, s: &str) {
        let units: Vec<u16> = s.encode_utf16().collect();
        data.extend_from_slice(&(units.len() as u32).to_be_bytes());
        for unit in units {
            data.extend_from_slice(&unit.to_be_bytes());
        }
    }
    fn put_names(data: &mut Vec<u8>, names: &[&str]) {
        data.extend_from_slice(&(names.len() as u16).to_be_bytes());
        for name in names {
            put_string(data, name);
        }
    }
    fn put_zoned(data: &mut Vec<u8>, zoned: &Zoned) {
        write_zoned(data, zoned);
    }
    fn put_caps(data: &mut Vec<u8>, caps: &[i32]) {
        data.extend_from_slice(&(caps.len() as u16).to_be_bytes());
        for cap in caps {
            data.extend_from_slice(&cap.to_be_bytes());
        }
    }
    fn read_zoned(out: &[u8]) -> Zoned {
        let mut reader = Reader { data: out };
        let zoned = reader.zoned(usize::MAX).unwrap();
        assert!(reader.done());
        zoned
    }
    fn read_string(out: &[u8]) -> String {
        let mut reader = Reader { data: out };
        let units = reader.string(MAX_TEXT).unwrap();
        assert!(reader.done());
        String::from_utf16(&units).unwrap()
    }

    const NAMES: [&str; 6] = ["A", "B", "C", "D", "E", "F"];
    // zones: [A,B] [C,D] [] with defaults home A,B->0 C,D->1 E,F->2
    fn defaults() -> Zoned {
        vec![vec![0, 1], vec![2, 3], vec![4, 5]]
    }

    fn move_packet(zoned: &Zoned, caps: &[i32], item: u16, zone: i32, index: i32) -> Vec<u8> {
        let mut data = vec![0];
        data.extend_from_slice(&6u16.to_be_bytes());
        put_zoned(&mut data, zoned);
        put_caps(&mut data, caps);
        data.extend_from_slice(&item.to_be_bytes());
        data.extend_from_slice(&zone.to_be_bytes());
        data.extend_from_slice(&index.to_be_bytes());
        data
    }
    fn drop_packet(zoned: &Zoned, caps: &[i32], item: u16, flat_index: i32) -> Vec<u8> {
        let mut data = vec![1];
        data.extend_from_slice(&6u16.to_be_bytes());
        put_zoned(&mut data, zoned);
        put_caps(&mut data, caps);
        data.extend_from_slice(&item.to_be_bytes());
        data.extend_from_slice(&flat_index.to_be_bytes());
        data
    }
    fn decode_packet(text: Option<&str>, caps: &[i32]) -> Vec<u8> {
        let mut data = vec![6];
        put_names(&mut data, &NAMES);
        put_zoned(&mut data, &defaults());
        put_caps(&mut data, caps);
        match text {
            Some(text) => {
                data.push(1);
                put_string(&mut data, text);
            }
            None => data.push(0),
        }
        data
    }

    #[test]
    fn move_to_clamps_and_removes_first_occurrence_per_zone() {
        let zoned = vec![vec![0, 1, 0], vec![2, 0], vec![]];
        // Moving A: first A removed from zone 0 (second stays), A removed
        // from zone 1, inserted at clamped zone/index.
        let out = process(&move_packet(&zoned, &[i32::MAX], 0, 99, 99)).unwrap();
        assert_eq!(read_zoned(&out), [vec![1, 0], vec![2], vec![0]]);
        let out = process(&move_packet(&zoned, &[], 0, -5, -5)).unwrap();
        assert_eq!(read_zoned(&out), [vec![0, 1, 0], vec![2], vec![]]);
        // Item not present anywhere is inserted.
        let out = process(&move_packet(&zoned, &[], 5, 1, 1)).unwrap();
        assert_eq!(read_zoned(&out), [vec![0, 1, 0], vec![2, 5, 0], vec![]]);
        assert!(process(&move_packet(&vec![], &[], 0, 0, 0)).is_none());
    }

    #[test]
    fn spill_caps_cascade_and_keep_victim_choice() {
        // Cap zone0 at 2: overflow leaves from the end, lands at the front
        // of zone1 in original order, then zone1 cap pushes its tail on.
        let zoned = vec![vec![0, 1, 2, 3], vec![4], vec![5]];
        let out = process(&move_packet(&zoned, &[2, 2, i32::MAX], 5, 2, 1)).unwrap();
        assert_eq!(read_zoned(&out), [vec![0, 1], vec![2, 3], vec![4, 5]]);
        // keep: the just-moved item ends zone0 over cap, so its neighbour
        // spills instead of it.
        let zoned = vec![vec![0, 1], vec![2], vec![]];
        let out = process(&move_packet(&zoned, &[2, i32::MAX, i32::MAX], 3, 0, 2)).unwrap();
        assert_eq!(read_zoned(&out), [vec![0, 3], vec![1, 2], vec![]]);
        // keep alone over a zero cap still spills (size 1 takes the else).
        let zoned = vec![vec![], vec![1], vec![]];
        let out = process(&move_packet(&zoned, &[0, i32::MAX, i32::MAX], 0, 0, 0)).unwrap();
        assert_eq!(read_zoned(&out), [vec![], vec![0, 1], vec![]]);
        // Missing caps are unlimited; extra caps ignored; last zone uncapped.
        let zoned = vec![vec![0, 1, 2], vec![3, 4, 5]];
        let out = process(&move_packet(&zoned, &[1], 5, 1, 2)).unwrap();
        assert_eq!(read_zoned(&out), [vec![0], vec![1, 2, 3, 4, 5]]);
        let out = process(&move_packet(&zoned, &[9, 0, -1], 5, 1, 2)).unwrap();
        assert_eq!(read_zoned(&out), [vec![0, 1, 2], vec![3, 4, 5]]);
        // Negative cap on a spilled-from zone: Kotlin throws, we fall back.
        assert!(process(&move_packet(&zoned, &[-1], 5, 1, 2)).is_none());
    }

    #[test]
    fn drop_at_flat_positions_and_spill() {
        // flat: H0 A B H1 C D H2 ; dragging B out leaves H0 A H1 C D H2.
        let zoned = vec![vec![0, 1], vec![2, 3], vec![]];
        let caps = [i32::MAX; 3];
        // flatIndex 0 clamps to 1 (right after first header).
        let out = process(&drop_packet(&zoned, &caps, 1, 0)).unwrap();
        assert_eq!(read_zoned(&out), [vec![1, 0], vec![2, 3], vec![]]);
        // rest is H0 A H1 C D H2: drop at 2 is just before H1 (zone 0 end).
        let out = process(&drop_packet(&zoned, &caps, 1, 2)).unwrap();
        assert_eq!(read_zoned(&out), [vec![0, 1], vec![2, 3], vec![]]);
        // Drop at 3 is right after H1 and starts zone 1.
        let out = process(&drop_packet(&zoned, &caps, 1, 3)).unwrap();
        assert_eq!(read_zoned(&out), [vec![0], vec![1, 2, 3], vec![]]);
        // Huge index clamps to the end (last zone).
        let out = process(&drop_packet(&zoned, &caps, 1, 999)).unwrap();
        assert_eq!(read_zoned(&out), [vec![0], vec![2, 3], vec![1]]);
        // All duplicates of the dragged item are removed first.
        let dup = vec![vec![1, 0, 1], vec![1], vec![]];
        let out = process(&drop_packet(&dup, &caps, 1, 2)).unwrap();
        assert_eq!(read_zoned(&out), [vec![0, 1], vec![], vec![]]);
        // Drop with caps spills, sparing the dropped item at the zone end.
        let out = process(&drop_packet(&zoned, &[2, i32::MAX, i32::MAX], 4, 3)).unwrap(); // zone0=[0,1,4] over cap
        assert_eq!(read_zoned(&out), [vec![0, 4], vec![1, 2, 3], vec![]]);
        assert!(process(&drop_packet(&vec![], &caps, 0, 1)).is_none());
    }

    #[test]
    fn flat_zone_of_spilled_by() {
        let zoned = vec![vec![0, 1], vec![], vec![2]];
        let mut data = vec![2];
        data.extend_from_slice(&6u16.to_be_bytes());
        put_zoned(&mut data, &zoned);
        assert_eq!(
            process(&data).unwrap(),
            [
                0, 6, // six slots
                0, 0, 0, 0, 0, // header 0
                1, 0, 0, 0, 0, // A in 0
                1, 0, 1, 0, 0, // B in 0
                0, 0, 1, 0, 1, // header 1
                0, 0, 2, 0, 2, // header 2
                1, 0, 2, 0, 2, // C in 2
            ]
        );
        let mut data = vec![3];
        data.extend_from_slice(&6u16.to_be_bytes());
        put_zoned(&mut data, &zoned);
        data.extend_from_slice(&2u16.to_be_bytes());
        assert_eq!(process(&data).unwrap(), 2i32.to_be_bytes());
        let mut data = vec![3];
        data.extend_from_slice(&6u16.to_be_bytes());
        put_zoned(&mut data, &zoned);
        data.extend_from_slice(&5u16.to_be_bytes());
        assert_eq!(process(&data).unwrap(), (-1i32).to_be_bytes());

        // spilledBy: zone0 of before, excluding the item, keeping those now
        // in a zone > 0 (missing from after, zone -1, does not count).
        let before = vec![vec![0, 1, 2, 3, 1], vec![4], vec![]];
        let after = vec![vec![0], vec![1, 2], vec![]];
        let mut data = vec![4];
        data.extend_from_slice(&6u16.to_be_bytes());
        put_zoned(&mut data, &before);
        put_zoned(&mut data, &after);
        data.extend_from_slice(&2u16.to_be_bytes());
        assert_eq!(process(&data).unwrap(), [0, 2, 0, 1, 0, 1]);
        // Empty before: no first zone.
        let mut data = vec![4];
        data.extend_from_slice(&6u16.to_be_bytes());
        put_zoned(&mut data, &vec![]);
        put_zoned(&mut data, &after);
        data.extend_from_slice(&2u16.to_be_bytes());
        assert_eq!(process(&data).unwrap(), [0, 0]);
    }

    #[test]
    fn encode_zoned_and_persian_names() {
        let mut data = vec![5];
        put_names(&mut data, &["باز", "بستن", "حذف"]);
        put_zoned(&mut data, &vec![vec![0, 2], vec![], vec![1]]);
        assert_eq!(read_string(&process(&data).unwrap()), "باز,حذف;;بستن");
        let mut data = vec![5];
        put_names(&mut data, &NAMES);
        put_zoned(&mut data, &vec![]);
        assert_eq!(read_string(&process(&data).unwrap()), "");
    }

    #[test]
    fn decode_blank_and_null_return_defaults_unspilled() {
        // Cap 1 would spill the 2-item default zones if it were applied.
        for text in [None, Some(""), Some("  \t\u{a0}\u{3000} ")] {
            let out = process(&decode_packet(text, &[1, 1, 1])).unwrap();
            assert_eq!(read_zoned(&out), defaults(), "{text:?}");
        }
    }

    #[test]
    fn decode_garbage_duplicates_and_missing_home() {
        let caps = [i32::MAX; 3];
        // Unknown names dropped, duplicates first-wins, whitespace trimmed
        // (including NBSP), missing C,D,E,F home-inserted: C,D default
        // zone 1, E,F default zone 2.
        let out = process(&decode_packet(Some(" B ,X,B ;\u{a0}A\t"), &caps)).unwrap();
        assert_eq!(read_zoned(&out), [vec![1], vec![0, 2, 3], vec![4, 5]]);
        // Parts beyond the default zone count are ignored entirely; items
        // named only there count as missing. A,B default zone 0 -> home 1.
        let out = process(&decode_packet(Some(";;C;A,B,D,E,F"), &caps)).unwrap();
        assert_eq!(read_zoned(&out), [vec![], vec![0, 1, 3], vec![2, 4, 5]]);
        // Empty segments and trailing separators.
        let out = process(&decode_packet(Some("F;;"), &caps)).unwrap();
        assert_eq!(read_zoned(&out), [vec![5], vec![0, 1, 2, 3], vec![4]]);
        // Pure garbage: everything home-inserted.
        let out = process(&decode_packet(Some("???"), &caps)).unwrap();
        assert_eq!(read_zoned(&out), [vec![], vec![0, 1, 2, 3], vec![4, 5]]);
        // Caps spill after decode, keep=None.
        let out = process(&decode_packet(Some("A,B,C;D;E,F"), &[2, 2, i32::MAX])).unwrap();
        assert_eq!(read_zoned(&out), [vec![0, 1], vec![2, 3], vec![4, 5]]);
        // Round trip through encode.
        let mut data = vec![5];
        put_names(&mut data, &NAMES);
        put_zoned(&mut data, &vec![vec![5, 0], vec![3], vec![1, 2, 4]]);
        let text = read_string(&process(&data).unwrap());
        let out = process(&decode_packet(Some(&text), &caps)).unwrap();
        assert_eq!(read_zoned(&out), [vec![5, 0], vec![3], vec![1, 2, 4]]);
    }

    #[test]
    fn decode_single_zone_and_empty_defaults() {
        // One default zone: home coerces 1 back down to 0.
        let mut data = vec![6];
        put_names(&mut data, &NAMES);
        put_zoned(&mut data, &vec![vec![0, 1]]);
        put_caps(&mut data, &[i32::MAX]);
        data.push(1);
        put_string(&mut data, "C");
        let out = process(&data).unwrap();
        assert_eq!(read_zoned(&out), [vec![2, 0, 1, 3, 4, 5]]);
        // No default zones with missing items: Kotlin throws, we fall back.
        let mut data = vec![6];
        put_names(&mut data, &NAMES);
        put_zoned(&mut data, &vec![]);
        put_caps(&mut data, &[]);
        data.push(1);
        put_string(&mut data, "A");
        assert!(process(&data).is_none());
        // Item absent from defaults homes to the last zone.
        let mut data = vec![6];
        put_names(&mut data, &NAMES);
        put_zoned(&mut data, &vec![vec![0], vec![1], vec![]]);
        put_caps(&mut data, &[i32::MAX; 3]);
        data.push(1);
        put_string(&mut data, "A;B");
        let out = process(&data).unwrap();
        assert_eq!(read_zoned(&out), [vec![0], vec![1], vec![2, 3, 4, 5]]);
    }

    fn layout_sections(data: &mut Vec<u8>, with_caps: bool) {
        // Four small sections with distinct names/defaults per slot.
        let sections: [(&[&str], Zoned); 4] = [
            (&["A", "B", "C"], vec![vec![0], vec![1], vec![2]]),
            (&["D", "E"], vec![vec![0, 1], vec![], vec![]]),
            (&["F", "G", "H", "I"], vec![vec![0, 1], vec![2], vec![3]]),
            (&["J", "K"], vec![vec![0], vec![1], vec![]]),
        ];
        for (names, zoned) in &sections {
            put_names(data, names);
            put_zoned(data, zoned);
            if with_caps {
                put_caps(data, &[i32::MAX; 3]);
            }
        }
    }
    fn layout_decode_packet(text: Option<&str>) -> Vec<u8> {
        let mut data = vec![8];
        match text {
            Some(text) => {
                data.push(1);
                put_string(&mut data, text);
            }
            None => data.push(0),
        }
        layout_sections(&mut data, true);
        data
    }
    fn read_layout(out: &[u8]) -> Vec<Zoned> {
        let mut reader = Reader { data: out };
        let sections = (0..4).map(|_| reader.zoned(usize::MAX).unwrap()).collect();
        assert!(reader.done());
        sections
    }

    #[test]
    fn layout_encode_structure() {
        let mut data = vec![7];
        layout_sections(&mut data, false);
        assert_eq!(
            read_string(&process(&data).unwrap()),
            "b=A;B;C|s=D,E;;|q=F,G;H;I|f=J;K;"
        );
    }

    #[test]
    fn layout_decode_structure_and_floating_rule() {
        let defaults: Vec<Zoned> = vec![
            vec![vec![0], vec![1], vec![2]],
            vec![vec![0, 1], vec![], vec![]],
            vec![vec![0, 1], vec![2], vec![3]],
            vec![vec![0], vec![1], vec![]],
        ];
        for text in [None, Some(""), Some("   ")] {
            assert_eq!(
                read_layout(&process(&layout_decode_packet(text)).unwrap()),
                defaults
            );
        }
        // Repeated key: later wins. Parts without '=' past 0, unknown keys
        // and untrimmed keys are ignored. Missing sections keep defaults.
        let out = process(&layout_decode_packet(Some(
            "b=C;;|junk|=x| b=A;;|x=1|b=B;;A",
        )))
        .unwrap();
        let sections = read_layout(&out);
        assert_eq!(sections[0], [vec![1], vec![], vec![0, 2]]);
        assert_eq!(sections[1], defaults[1]);
        assert_eq!(sections[3], defaults[3]);
        // Floating all-blank segments keep the default, unlike other
        // sections where garbage home-inserts.
        let out = process(&layout_decode_packet(Some("f= ; ;|s=??"))).unwrap();
        let sections = read_layout(&out);
        assert_eq!(sections[3], defaults[3]);
        assert_eq!(sections[1], [vec![], vec![0, 1], vec![]]);
        // Floating with real content decodes normally.
        let out = process(&layout_decode_packet(Some("f=K;J"))).unwrap();
        assert_eq!(read_layout(&out)[3], [vec![1], vec![0], vec![]]);
        // A value may itself contain '=' (split at the first one only).
        let out = process(&layout_decode_packet(Some("b=A=B;;"))).unwrap();
        assert_eq!(read_layout(&out)[0], [vec![], vec![0, 1], vec![2]]);
    }

    #[test]
    fn malformed_packets_never_return_partial_results() {
        let packet = decode_packet(Some("B;A"), &[2, 2, 2]);
        for end in 0..packet.len() {
            assert!(process(&packet[..end]).is_none(), "prefix {end}");
        }
        let mut trailing = packet.clone();
        trailing.push(0);
        assert!(process(&trailing).is_none());
        assert!(process(&[10]).is_none());
        assert!(process(&[]).is_none());
        // Index at/over the enum limit, in zoned and as the item.
        let zoned = vec![vec![6], vec![], vec![]];
        assert!(process(&move_packet(&zoned, &[], 0, 0, 0)).is_none());
        assert!(process(&move_packet(&defaults(), &[], 6, 0, 0)).is_none());
        // Absurd zone count.
        let mut data = vec![2, 0, 6, 255, 255];
        assert!(process(&data).is_none());
        data[3] = 0;
        data[4] = 65;
        assert!(process(&data).is_none());
        // Bad optional-text flag.
        let mut packet = decode_packet(None, &[]);
        *packet.last_mut().unwrap() = 2;
        assert!(process(&packet).is_none());
    }
}
