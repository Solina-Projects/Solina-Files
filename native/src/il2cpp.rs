//! Decode IL2CPP fixed-size definition tables using the existing Solina
//! metadata layout variants. Output is packed little endian i32 values,
//! with u16 flags/counts widened. Type/name resolution stays in Kotlin.
const MAX_ROWS: usize = 500_000;
const MAX_RESULT: usize = 48 * 1024 * 1024;
#[derive(Clone, Copy)]
enum Field {
    I32(usize),
    U16(usize),
}
use Field::{I32 as W, U16 as H};

fn schema(kind: i32, version: i32) -> Option<(usize, Vec<Field>)> {
    let v24 = version == 240;
    let legacy = matches!(version, 240 | 241);
    if !legacy && !matches!(version, 27 | 28 | 29) {
        return None;
    }
    Some(match kind {
        // Image, assembly.
        1 => (
            if v24 { 32 } else { 40 },
            vec![W(0), W(4), W(8), W(12), W(28)],
        ),
        2 => (if legacy { 68 } else { 64 }, vec![W(16)]),
        // Type definition. Account for customAttributeIndex, byrefTypeIndex,
        // and rgctx fields that were removed from the later layout.
        3 => {
            let custom = if v24 { 4 } else { 0 };
            let byref = if legacy { 4 } else { 0 };
            let rgctx = if legacy { 8 } else { 0 };
            let d = custom + byref;
            let t = d + rgctx;
            (
                if v24 {
                    104
                } else if legacy {
                    96
                } else {
                    88
                },
                vec![
                    W(0),
                    W(4),
                    W(8 + custom),
                    W(12 + d),
                    W(16 + d),
                    W(20 + d),
                    W(24 + t),
                    W(28 + t),
                    W(32 + t),
                    W(36 + t),
                    W(40 + t),
                    W(44 + t),
                    W(48 + t),
                    W(52 + t),
                    H(64 + t),
                    H(66 + t),
                    H(68 + t),
                    H(70 + t),
                    H(72 + t),
                    H(76 + t),
                    W(80 + t),
                ],
            )
        }
        // Method, parameter, field, property, event.
        4 => {
            let f = if v24 {
                48
            } else if legacy {
                44
            } else {
                24
            };
            (
                if v24 {
                    56
                } else if legacy {
                    52
                } else {
                    36
                },
                vec![W(0), W(4), W(8), W(12), H(f), H(f + 6)],
            )
        }
        5 => (
            if v24 { 16 } else { 12 },
            vec![W(0), W(if v24 { 12 } else { 8 })],
        ),
        6 => (if v24 { 16 } else { 12 }, vec![W(0), W(4)]),
        7 => (if v24 { 24 } else { 20 }, vec![W(0), W(4), W(8), W(12)]),
        8 => (
            if v24 { 28 } else { 24 },
            vec![W(0), W(4), W(8), W(12), W(16)],
        ),
        9 => (16, vec![W(4), W(12)]),       // Generic container
        10 => (16, vec![W(4)]),             // Generic parameter
        11 => (8, vec![W(0), W(4)]),        // String literal
        12 => (12, vec![W(0), W(4), W(8)]), // Default value
        _ => return None,
    })
}

pub fn rows(data: &[u8], kind: i32, version: i32) -> Option<Vec<u8>> {
    let (stride, fields) = schema(kind, version)?;
    if data.len() % stride != 0 {
        return None;
    }
    let count = data.len() / stride;
    let size = count.checked_mul(fields.len())?.checked_mul(4)?;
    if count > MAX_ROWS || size > MAX_RESULT {
        return None;
    }
    let mut out = Vec::with_capacity(size);
    for row in data.chunks_exact(stride) {
        for &field in &fields {
            match field {
                W(at) => out.extend_from_slice(row.get(at..at + 4)?),
                H(at) => {
                    let v = u16::from_le_bytes(row.get(at..at + 2)?.try_into().ok()?);
                    out.extend_from_slice(&u32::from(v).to_le_bytes());
                }
            }
        }
    }
    Some(out)
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn all_schemas_are_bounded_and_reject_partial_rows() {
        for version in [240, 241, 27, 28, 29] {
            for kind in 1..=12 {
                let (stride, fields) = schema(kind, version).unwrap();
                let input: Vec<u8> = (0..stride * 2).map(|i| i as u8).collect();
                let output = rows(&input, kind, version).unwrap();
                assert_eq!(output.len(), fields.len() * 8);
                assert!(rows(&input[..input.len() - 1], kind, version).is_none());
            }
        }
        assert!(rows(&[], 3, 31).is_none());
    }
    #[test]
    fn widened_counts_and_signed_indices() {
        let mut row = vec![0; 88];
        row[8..12].copy_from_slice(&(-1i32).to_le_bytes());
        row[64..66].copy_from_slice(&65535u16.to_le_bytes());
        let p = rows(&row, 3, 29).unwrap();
        assert_eq!(&p[8..12], &(-1i32).to_le_bytes());
        assert_eq!(&p[14 * 4..15 * 4], &65535i32.to_le_bytes());
    }
}
