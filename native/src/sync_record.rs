//! Version-one sync history and pending-operation records. Disk bytes remain
//! identical to Java DataOutputStream. JNI uses exact UTF-16 units. The codec
//! validates recovery actions against their recorded source and target types,
//! so malformed private state cannot request deletion of an unrelated folder.
use crate::queue_record::{encode_modified, Format, Reader};
use std::collections::HashSet;
const MAGIC: u32 = 0x53594e31;
const MAX_ENTRIES: usize = 100_000;
const MAX_CHARS: usize = 8_000_000;
const MAX_RECORD: usize = 40 * 1024 * 1024;
type Units = Vec<u16>;

fn hex(s: &[u16]) -> bool {
    s.len() == 64
        && s.iter()
            .all(|&b| (48..=57).contains(&b) || (97..=102).contains(&b))
}
fn valid_path(s: &[u16]) -> bool {
    !s.is_empty()
        && s.len() <= 4096
        && !s.contains(&0)
        && !s.contains(&92)
        && s.split(|&v| v == 47).count() <= 64
        && s.split(|&v| v == 47)
            .all(|p| !p.is_empty() && p != [46] && p != [46, 46])
}
fn uuid(s: &[u16]) -> bool {
    s.len() == 36
        && s.iter().enumerate().all(|(i, &v)| {
            if matches!(i, 8 | 13 | 18 | 23) {
                v == 45
            } else {
                (48..=57).contains(&v) || (97..=102).contains(&v)
            }
        })
}
fn write_str(out: &mut Vec<u8>, s: &[u16], format: Format) -> Option<()> {
    match format {
        Format::Disk => encode_modified(s, out)?,
        Format::Packet => {
            out.extend_from_slice(&(s.len() as u32).to_be_bytes());
            for v in s {
                out.extend_from_slice(&v.to_be_bytes());
            }
        }
    }
    (out.len() <= MAX_RECORD).then_some(())
}
#[derive(Debug, PartialEq, Eq)]
struct Fingerprint {
    kind: u32,
    size: i64,
    modified: i64,
    sha: Units,
}
impl Fingerprint {
    fn read(r: &mut Reader<'_>, format: Format) -> Option<Option<Self>> {
        if !r.boolean()? {
            return Some(None);
        }
        let kind = r.u32()?;
        let size = r.i64()?;
        let modified = r.i64()?;
        let sha = r.string(format)?;
        if kind > 2 || size < 0 || (kind == 0 && !hex(&sha)) {
            return None;
        }
        Some(Some(Self {
            kind,
            size,
            modified,
            sha,
        }))
    }
    fn write(value: Option<&Self>, out: &mut Vec<u8>, format: Format) -> Option<()> {
        out.push(u8::from(value.is_some()));
        if let Some(v) = value {
            out.extend_from_slice(&v.kind.to_be_bytes());
            out.extend_from_slice(&v.size.to_be_bytes());
            out.extend_from_slice(&v.modified.to_be_bytes());
            write_str(out, &v.sha, format)?;
        }
        Some(())
    }
}
enum Body {
    History(Vec<(Units, Fingerprint)>),
    Pending(Option<Pending>),
}
struct Pending {
    path: Units,
    local: Option<Fingerprint>,
    remote: Option<Fingerprint>,
    action: u32,
    token: Units,
    phase: u32,
}
impl Pending {
    fn valid(&self) -> bool {
        if !valid_path(&self.path) || !uuid(&self.token) || self.phase > 3 {
            return false;
        }
        let l = self.local.as_ref().map(|f| f.kind);
        let r = self.remote.as_ref().map(|f| f.kind);
        // 1 upload, 2 download, 3 delete local, 4 delete remote, 5/6 mkdir.
        let (source, target) = match self.action {
            1 | 4 | 6 => (l, r),
            2 | 3 | 5 => (r, l),
            _ => return false,
        };
        match self.action {
            1 | 2 => {
                source == Some(0)
                    && (target.is_none() || target == Some(0))
                    && (self.phase != 1 || target == Some(0))
            }
            3 | 4 => source.is_none() && target == Some(0) && self.phase != 2,
            5 | 6 => source == Some(1) && target.is_none() && matches!(self.phase, 0 | 3),
            _ => false,
        }
    }
    fn read(r: &mut Reader<'_>, format: Format) -> Option<Option<Self>> {
        if !r.boolean()? {
            return Some(None);
        }
        let record = Self {
            path: r.string(format)?,
            local: Fingerprint::read(r, format)?,
            remote: Fingerprint::read(r, format)?,
            action: r.u32()?,
            token: r.string(format)?,
            phase: r.u32()?,
        };
        record.valid().then_some(Some(record))
    }
    fn write(v: Option<&Self>, out: &mut Vec<u8>, format: Format) -> Option<()> {
        out.push(u8::from(v.is_some()));
        if let Some(v) = v {
            write_str(out, &v.path, format)?;
            Fingerprint::write(v.local.as_ref(), out, format)?;
            Fingerprint::write(v.remote.as_ref(), out, format)?;
            out.extend_from_slice(&v.action.to_be_bytes());
            write_str(out, &v.token, format)?;
            out.extend_from_slice(&v.phase.to_be_bytes());
        }
        Some(())
    }
}
struct Record {
    owner: Units,
    body: Body,
}
impl Record {
    fn read(data: &[u8], format: Format, pending: bool) -> Option<Self> {
        if data.len() > MAX_RECORD {
            return None;
        }
        let mut r = Reader::new(data);
        if r.u32()? != MAGIC {
            return None;
        }
        let owner = r.string(format)?;
        if !hex(&owner) {
            return None;
        }
        let body = if pending {
            Body::Pending(Pending::read(&mut r, format)?)
        } else {
            let n = r.u32()? as usize;
            if n > MAX_ENTRIES {
                return None;
            }
            let mut rows = Vec::with_capacity(n);
            let mut paths = HashSet::with_capacity(n);
            let mut chars = 0usize;
            for _ in 0..n {
                let path = r.string(format)?;
                chars = chars.checked_add(path.len())?;
                if !valid_path(&path) || chars > MAX_CHARS || !paths.insert(path.clone()) {
                    return None;
                }
                let entry = Fingerprint::read(&mut r, format)??;
                if entry.kind == 2 {
                    return None;
                }
                rows.push((path, entry));
            }
            Body::History(rows)
        };
        r.end().then_some(Self { owner, body })
    }
    fn write(&self, format: Format) -> Option<Vec<u8>> {
        let mut out = MAGIC.to_be_bytes().to_vec();
        write_str(&mut out, &self.owner, format)?;
        match &self.body {
            Body::History(rows) => {
                out.extend_from_slice(&(rows.len() as u32).to_be_bytes());
                for (path, entry) in rows {
                    write_str(&mut out, path, format)?;
                    Fingerprint::write(Some(entry), &mut out, format)?;
                    if out.len() > MAX_RECORD {
                        return None;
                    }
                }
            }
            Body::Pending(value) => Pending::write(value.as_ref(), &mut out, format)?,
        }
        (out.len() <= MAX_RECORD).then_some(out)
    }
}
pub fn transcode(data: &[u8], to_disk: bool, pending: bool) -> Vec<u8> {
    let (from, to) = if to_disk {
        (Format::Packet, Format::Disk)
    } else {
        (Format::Disk, Format::Packet)
    };
    Record::read(data, from, pending)
        .and_then(|r| r.write(to))
        .unwrap_or_default()
}

#[cfg(test)]
mod tests {
    use super::*;
    fn u(s: &str) -> Units {
        s.encode_utf16().collect()
    }
    fn file() -> Fingerprint {
        Fingerprint {
            kind: 0,
            size: 42,
            modified: 123,
            sha: u(&"a".repeat(64)),
        }
    }
    fn pending(
        action: u32,
        local: Option<Fingerprint>,
        remote: Option<Fingerprint>,
        phase: u32,
    ) -> Pending {
        Pending {
            path: u("سلام😀/a"),
            local,
            remote,
            action,
            token: u("12345678-0000-0000-0000-000000000000"),
            phase,
        }
    }
    #[test]
    fn history_roundtrip_and_reject_duplicate() {
        let mut record = Record {
            owner: u(&"0".repeat(64)),
            body: Body::History(vec![(u("سلام😀"), file()), (u("another"), file())]),
        };
        let disk = record.write(Format::Disk).unwrap();
        let packet = record.write(Format::Packet).unwrap();
        assert_eq!(transcode(&disk, false, false), packet);
        assert_eq!(transcode(&packet, true, false), disk);
        for n in 0..disk.len() {
            assert!(transcode(&disk[..n], false, false).is_empty());
        }
        if let Body::History(rows) = &mut record.body {
            rows.push((u("سلام😀"), file()));
        }
        assert!(transcode(&record.write(Format::Disk).unwrap(), false, false).is_empty());
    }
    #[test]
    fn recovery_cannot_reinterpret_types_or_direction() {
        let r = Record {
            owner: u(&"0".repeat(64)),
            body: Body::Pending(Some(pending(1, Some(file()), None, 0))),
        };
        let disk = r.write(Format::Disk).unwrap();
        assert_eq!(
            transcode(&disk, false, true),
            r.write(Format::Packet).unwrap()
        );
        for v in [
            pending(3, Some(file()), Some(file()), 0),
            pending(1, None, Some(file()), 0),
            pending(1, Some(file()), None, 1),
            pending(4, None, Some(file()), 2),
            pending(5, None, Some(file()), 0),
            pending(9, Some(file()), None, 0),
        ] {
            assert!(!v.valid());
        }
        assert!(pending(4, None, Some(file()), 3).valid());
    }
}
