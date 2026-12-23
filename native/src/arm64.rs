//! Decoder for the existing Solina A64 instruction subset.
//! The Kotlin decoder is the compatibility reference, including its formatting
//! and treatment of unknown encodings. This is not a full ARM ISA validator.
fn bit(w: u32, at: u32) -> bool {
    (w >> at) & 1 != 0
}
fn field(w: u32, at: u32, mask: u32) -> u32 {
    (w >> at) & mask
}
fn sign(v: u32, bits: u32) -> i64 {
    ((i64::from(v)) << (64 - bits)) >> (64 - bits)
}
fn reg(n: u32, sf: bool, sp: bool) -> String {
    if n == 31 {
        if sp {
            "sp"
        } else if sf {
            "xzr"
        } else {
            "wzr"
        }
        .into()
    } else {
        format!("{}{}", if sf { "x" } else { "w" }, n)
    }
}
const COND: [&str; 16] = [
    "EQ", "NE", "CS", "CC", "MI", "PL", "VS", "VC", "HI", "LS", "GE", "LT", "GT", "LE", "AL", "NV",
];
fn shift(code: u32, n: u32) -> String {
    if n == 0 {
        String::new()
    } else {
        format!(" {} #{}", ["LSL", "LSR", "ASR", "ROR"][code as usize], n)
    }
}
fn extend(code: u32, n: u32) -> String {
    let name = [
        "UXTB", "UXTH", "UXTW", "LSL", "SXTB", "SXTH", "SXTW", "SXTX",
    ][code as usize];
    if n == 0 {
        format!(" {name}")
    } else {
        format!(" {name} #{n}")
    }
}
fn signed_hex(v: i64) -> String {
    if v < 0 {
        format!("0x-{:x}", v.unsigned_abs())
    } else {
        format!("0x{:x}", v)
    }
}
fn logical(n: u32, immr: u32, imms: u32, sf: bool) -> Option<i64> {
    let combined = (n << 6) | imms;
    if combined == 0 {
        return None;
    }
    let len = 32 - combined.leading_zeros();
    let esize = if len == 7 { 64 } else { 1 << len };
    if !sf && esize > 32 {
        return None;
    }
    let levels = esize - 1;
    let s = imms & levels;
    if s == levels {
        return None;
    }
    let r = immr & levels;
    let width = if sf { 64 } else { 32 };
    let mut elem = (1u64.wrapping_shl(s + 1)).wrapping_sub(1);
    if r != 0 {
        let mask = if esize == 64 {
            u64::MAX
        } else {
            (1u64 << esize) - 1
        };
        elem = ((elem >> r) | elem.wrapping_shl(esize - r)) & mask;
    }
    let mut value = 0u64;
    let mut filled = 0;
    while filled < width {
        value |= elem.wrapping_shl(filled);
        filled += esize;
    }
    Some(if sf {
        value as i64
    } else {
        (value & 0xffff_ffff) as i64
    })
}
fn load_name(opc: u32, size: u32) -> Option<&'static str> {
    match (opc, size) {
        (0, 0) => Some("STRB"),
        (0, 1) => Some("STRH"),
        (0, _) => Some("STR"),
        (1, 0) => Some("LDRB"),
        (1, 1) => Some("LDRH"),
        (1, _) => Some("LDR"),
        (2, 0) => Some("LDRSB"),
        (2, 1) => Some("LDRSH"),
        (2, 2) => Some("LDRSW"),
        _ => None,
    }
}

pub fn decode(w: u32, pc: i64) -> Option<String> {
    let sf = bit(w, 31);
    let (rd, rn, rm) = (field(w, 0, 31), field(w, 5, 31), field(w, 16, 31));
    let g = |n| reg(n, sf, false);
    let gs = |n| reg(n, sf, true);
    let masked = |mask: u32, value: u32| w & mask == value;
    if masked(0xfffff01f, 0xd503201f) {
        return Some("NOP".into());
    }
    if masked(0xfffff000, 0xd5032000) {
        return Some(format!("HINT #{}", field(w, 5, 127)));
    }
    for (v, name) in [
        (0xd4000001, "SVC"),
        (0xd4200000, "BRK"),
        (0xd4400000, "HLT"),
    ] {
        if masked(0xffe0001f, v) {
            return Some(format!("{name} #{}", field(w, 5, 65535)));
        }
    }
    if masked(0xfffffc1f, 0xd65f0000) {
        return Some(if rn == 30 {
            "RET".into()
        } else {
            format!("RET {}", reg(rn, true, false))
        });
    }
    if masked(0xfffffc1f, 0xd61f0000) {
        return Some(format!("BR {}", reg(rn, true, false)));
    }
    if masked(0xfffffc1f, 0xd63f0000) {
        return Some(format!("BLR {}", reg(rn, true, false)));
    }
    let addr = |delta: i64| signed_hex(pc.wrapping_add(delta));
    if masked(0x7c000000, 0x14000000) {
        return Some(format!(
            "{} {}",
            if sf { "BL" } else { "B" },
            addr(sign(w & 0x3ffffff, 26) << 2)
        ));
    }
    if masked(0xff000010, 0x54000000) {
        return Some(format!(
            "B.{} {}",
            COND[(w & 15) as usize],
            addr(sign(field(w, 5, 0x7ffff), 19) << 2)
        ));
    }
    if matches!(w & 0x7f000000, 0x34000000 | 0x35000000) {
        return Some(format!(
            "{} {}, {}",
            if bit(w, 24) { "CBNZ" } else { "CBZ" },
            g(rd),
            addr(sign(field(w, 5, 0x7ffff), 19) << 2)
        ));
    }
    if matches!(w & 0x7f000000, 0x36000000 | 0x37000000) {
        let b = (field(w, 31, 1) << 5) | field(w, 19, 31);
        return Some(format!(
            "{} {}, #{}, {}",
            if bit(w, 24) { "TBNZ" } else { "TBZ" },
            reg(rd, b >= 32, false),
            b,
            addr(sign(field(w, 5, 0x3fff), 14) << 2)
        ));
    }
    if matches!(w & 0x9f000000, 0x10000000 | 0x90000000) {
        let adrp = masked(0x9f000000, 0x90000000);
        let imm = sign((field(w, 5, 0x7ffff) << 2) | field(w, 29, 3), 21) << 2;
        let target = (if adrp { pc & -4096 } else { pc }).wrapping_add(imm);
        return Some(format!(
            "{} {}, {}",
            if adrp { "ADRP" } else { "ADR" },
            reg(rd, true, false),
            signed_hex(target)
        ));
    }
    if masked(0x1f800000, 0x12800000) {
        let (opc, hw, imm) = (field(w, 29, 3), field(w, 21, 3), field(w, 5, 65535));
        let name = match opc {
            0 => "MOVN",
            1 => return None,
            2 => "MOVZ",
            _ => "MOVK",
        };
        if opc == 2 && imm == 0 && hw == 0 {
            return Some(format!("MOV {}, #0", g(rd)));
        }
        let suffix = if hw == 0 {
            String::new()
        } else {
            format!(", LSL #{}", hw * 16)
        };
        return Some(format!(
            "{name} {}, #{}{suffix}",
            g(rd),
            signed_hex(i64::from(imm))
        ));
    }
    let op = bit(w, 30);
    let flags = bit(w, 29);
    let add_name = || {
        format!(
            "{}{}",
            if op { "SUB" } else { "ADD" },
            if flags { "S" } else { "" }
        )
    };
    let cmp_name = if op { "CMP" } else { "CMN" };
    if masked(0x1f800000, 0x11000000) {
        let imm = field(w, 10, 0xfff) << if bit(w, 22) { 12 } else { 0 };
        return Some(if flags && rd == 31 {
            format!("{cmp_name} {}, #{imm}", gs(rn))
        } else {
            format!("{} {}, {}, #{imm}", add_name(), gs(rd), gs(rn))
        });
    }
    if masked(0x1f800000, 0x12000000) {
        let (opc, n, immr, imms) = (
            field(w, 29, 3),
            field(w, 22, 1),
            field(w, 16, 63),
            field(w, 10, 63),
        );
        let imm = logical(n, immr, imms, sf)
            .map(|v| format!("#{}", signed_hex(v)))
            .unwrap_or_else(|| format!("#immr={immr} imms={imms}"));
        return Some(if opc == 1 && rn == 31 {
            format!("MOV {}, {imm}", g(rd))
        } else if opc == 3 && rd == 31 {
            format!("TST {}, {imm}", g(rn))
        } else {
            format!(
                "{} {}, {}, {imm}",
                ["AND", "ORR", "EOR", "ANDS"][opc as usize],
                g(rd),
                g(rn)
            )
        });
    }
    if masked(0x1f000000, 0x0a000000) {
        let opc = field(w, 29, 3);
        let negated = bit(w, 21);
        let s = field(w, 22, 3);
        let imm6 = field(w, 10, 63);
        let suffix = shift(s, imm6);
        if opc == 1 && !negated && rn == 31 && imm6 == 0 {
            return Some(format!("MOV {}, {}", g(rd), g(rm)));
        }
        if opc == 1 && negated && rn == 31 {
            return Some(format!("MVN {}, {}{suffix}", g(rd), g(rm)));
        }
        if opc == 3 && rd == 31 && !negated {
            return Some(format!("TST {}, {}{suffix}", g(rn), g(rm)));
        }
        let name = if negated {
            ["BIC", "ORN", "EON", "BICS"]
        } else {
            ["AND", "ORR", "EOR", "ANDS"]
        }[opc as usize];
        return Some(format!("{name} {}, {}, {}{suffix}", g(rd), g(rn), g(rm)));
    }
    if masked(0x1f000000, 0x0b000000) && !bit(w, 21) {
        let s = field(w, 22, 3);
        let imm6 = field(w, 10, 63);
        let suffix = shift(s, imm6);
        if flags && rd == 31 {
            return Some(format!("{cmp_name} {}, {}{suffix}", gs(rn), g(rm)));
        }
        if op && !flags && rn == 31 && s == 0 && imm6 == 0 {
            return Some(format!("NEG {}, {}", g(rd), g(rm)));
        }
        return Some(format!(
            "{} {}, {}, {}{suffix}",
            add_name(),
            gs(rd),
            gs(rn),
            g(rm)
        ));
    }
    if masked(0x1f200000, 0x0b200000) {
        let suffix = extend(field(w, 13, 7), field(w, 10, 7));
        return Some(if flags && rd == 31 {
            format!("{cmp_name} {}, {}{suffix}", gs(rn), g(rm))
        } else {
            format!("{} {}, {}, {}{suffix}", add_name(), gs(rd), gs(rn), g(rm))
        });
    }
    if masked(0x1f800000, 0x13000000) {
        let opc = field(w, 29, 3);
        let size = if sf { 64i32 } else { 32 };
        let immr = field(w, 16, 63) as i32;
        let imms = field(w, 10, 63) as i32;
        let operands = format!("{}, {}", g(rd), g(rn));
        if opc == 1 {
            return Some(format!("BFM {operands}, #{immr}, #{imms}"));
        }
        if imms == size - 1 && immr == 0 {
            return Some(format!("MOV {operands}"));
        }
        if opc == 2 {
            if imms == size - 1 {
                return Some(format!("LSR {operands}, #{}", (size - immr) % size));
            }
            if imms == immr - 1 && immr != 0 {
                return Some(format!("LSL {operands}, #{}", size - immr));
            }
            return Some(format!("UBFM {operands}, #{immr}, #{imms}"));
        }
        if imms == size - 1 {
            return Some(format!("ASR {operands}, #{immr}"));
        }
        return Some(format!("SBFM {operands}, #{immr}, #{imms}"));
    }
    let triple = |name: &str| format!("{name} {}, {}, {}", g(rd), g(rn), g(rm));
    if masked(0x7fe00000, 0x1b000000) {
        let sub = bit(w, 15);
        let ra = field(w, 10, 31);
        if !sub && ra == 31 {
            return Some(triple("MUL"));
        }
        return Some(format!(
            "{}, {}",
            triple(if sub { "MSUB" } else { "MADD" }),
            g(ra)
        ));
    }
    for (v, name) in [
        (0x1ac00800, "SDIV"),
        (0x1ac00c00, "UDIV"),
        (0x1ac02000, "LSLV"),
        (0x1ac02400, "LSRV"),
        (0x1ac02800, "ASRV"),
        (0x1ac02c00, "RORV"),
    ] {
        if masked(0x7fe0fc00, v) {
            return Some(triple(name));
        }
    }
    for (v, name) in [
        (0xdac00000, "RBIT"),
        (0xdac00400, "REV16"),
        (0xdac00800, "REV32"),
        (0xdac00c00, "REV"),
        (0xdac01000, "CLZ"),
        (0xdac01400, "CLS"),
    ] {
        if masked(0xfffffc00, v) {
            return Some(format!("{name} {}, {}", g(rd), g(rn)));
        }
    }
    let csel = w & 0x7fe00c00;
    let csel_name = match csel {
        0x1a800000 => Some("CSEL"),
        0x1a800400 => Some("CSINC"),
        0x1a800800 => Some("CSINV"),
        0x5a800c00 => Some("CSNEG"),
        _ => None,
    };
    if let Some(name) = csel_name {
        let cond = field(w, 12, 15);
        if csel == 0x1a800400 && rn == 31 && rm == 31 {
            return Some(format!("CSET {}, {}", g(rd), COND[(cond ^ 1) as usize]));
        }
        return Some(format!("{}, {}", triple(name), COND[cond as usize]));
    }
    let size = field(w, 30, 3);
    let opc = field(w, 22, 3);
    let regsize = size == 3 || opc == 2 && size == 2;
    let rt = reg(rd, regsize, false);
    let base = reg(rn, true, true);
    if masked(0xffc00000, (size << 30) | (0b111001 << 24) | (opc << 22)) {
        let name = load_name(opc, size)?;
        let imm = field(w, 10, 0xfff) << size;
        return Some(if imm == 0 {
            format!("{name} {rt}, [{base}]")
        } else {
            format!("{name} {rt}, [{base}, #{imm}]")
        });
    }
    if masked(0xffc00000, (size << 30) | (0b111000 << 24) | (opc << 22)) {
        let mode = field(w, 10, 3);
        let imm = sign(field(w, 12, 0x1ff), 9);
        let (unscaled, indexed) = match (opc, size) {
            (0, _) => ("STUR", "STR"),
            (1, _) => ("LDUR", "LDR"),
            (2, 0) => ("LDURSB", "LDRSB"),
            (2, 1) => ("LDURSH", "LDRSH"),
            (2, 2) => ("LDURSW", "LDRSW"),
            _ => return None,
        };
        return match mode {
            0 => Some(if imm == 0 {
                format!("{unscaled} {rt}, [{base}]")
            } else {
                format!("{unscaled} {rt}, [{base}, #{imm}]")
            }),
            1 => Some(format!("{indexed} {rt}, [{base}], #{}", imm << size)),
            3 => Some(format!("{indexed} {rt}, [{base}, #{}]!", imm << size)),
            _ => None,
        };
    }
    if masked(
        0xffc00c00,
        (size << 30) | (0b111 << 27) | (opc << 22) | 0x800,
    ) {
        let name = load_name(opc, size)?;
        let ext = if field(w, 13, 7) == 3 && bit(w, 12) {
            format!(", LSL #{size}")
        } else {
            String::new()
        };
        return Some(format!(
            "{name} {rt}, [{base}, {}{ext}]",
            reg(rm, true, false)
        ));
    }
    if matches!(w & 0xff000000, 0x18000000 | 0x58000000 | 0x98000000) {
        return Some(format!(
            "LDR {}, {}",
            reg(rd, w & 0xff000000 != 0x18000000, false),
            addr(sign(field(w, 5, 0x7ffff), 19) << 2)
        ));
    }
    if masked(0x7f000000, 0x29000000) || masked(0xffc00000, 0x69400000) {
        let ldsw = masked(0xffc00000, 0x69400000) && !masked(0x7f000000, 0x29000000);
        let wide = sf && !ldsw;
        let mode = field(w, 23, 3);
        if mode == 0 {
            return None;
        }
        let name = if ldsw {
            "LDPSW"
        } else if bit(w, 22) {
            "LDP"
        } else {
            "STP"
        };
        let imm = sign(field(w, 15, 127), 7) * if wide { 8 } else { 4 };
        let regs = format!(
            "{}, {}",
            reg(rd, wide, false),
            reg(field(w, 10, 31), wide, false)
        );
        return Some(match mode {
            1 => format!("{name} {regs}, [{base}, #{imm}]"),
            3 => format!("{name} {regs}, [{base}, #{imm}]!"),
            _ => format!("{name} {regs}, [{base}], #{imm}"),
        });
    }
    None
}

/// Input is base PC (i64 LE), then up to 100k instruction words. A length
/// of u32::MAX represents an unknown instruction; caller retains .word labels.
pub fn batch(data: &[u8]) -> Option<Vec<u8>> {
    if data.len() < 8 || (data.len() - 8) % 4 != 0 || (data.len() - 8) / 4 > 100_000 {
        return None;
    }
    let base = i64::from_le_bytes(data[..8].try_into().ok()?);
    let mut out = Vec::new();
    for (i, b) in data[8..].chunks_exact(4).enumerate() {
        let w = u32::from_le_bytes(b.try_into().ok()?);
        if let Some(text) = decode(w, base.wrapping_add(i as i64 * 4)) {
            out.extend_from_slice(&(text.len() as u32).to_le_bytes());
            out.extend_from_slice(text.as_bytes());
        } else {
            out.extend_from_slice(&u32::MAX.to_le_bytes());
        }
    }
    Some(out)
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn common_words_and_unknown() {
        assert_eq!(decode(0xd503201f, 0), Some("NOP".into()));
        assert_eq!(decode(0xd65f03c0, 0), Some("RET".into()));
        assert_eq!(decode(0x14000002, 0x1000), Some("B 0x1008".into()));
        assert!(decode(0, 0).is_none());
        let mut bytes = 0x1000i64.to_le_bytes().to_vec();
        bytes.extend_from_slice(&0xd503201fu32.to_le_bytes());
        assert_eq!(batch(&bytes).unwrap(), b"\x03\0\0\0NOP");
    }
}
