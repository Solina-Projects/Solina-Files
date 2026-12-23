//! Read-only Smali control-flow preview. Offsets count instructions, not
//! DEX bytes. Payloads are recognized by directives, not label suffixes.
use std::collections::{HashMap, HashSet};
const CODE: u32 = 0;
const LABEL: u32 = 1;
const BRANCH: u32 = 2;
const RETURN: u32 = 3;
const THROW: u32 = 4;
const SWITCH: u32 = 5;
const MAX_LINES: usize = 100_000;
const MAX_ITEMS: usize = 1_000_000;
const MAX_PACKET: usize = 32 * 1024 * 1024;

#[derive(Debug)]
struct Row<'a> {
    offset: i32,
    line: usize,
    source: Option<i32>,
    kind: u32,
    opcode: &'a str,
    target: Option<&'a str>,
    regs: Vec<&'a str>,
    label: Option<&'a str>,
}
#[derive(Debug)]
struct Block<'a> {
    start: usize,
    end: usize,
    id: String,
    label: Option<&'a str>,
    edges: Vec<usize>,
}
fn label(text: &str) -> Option<&str> {
    let b = text.as_bytes();
    if b.first() != Some(&b':') {
        return None;
    }
    let n = b[1..]
        .iter()
        .take_while(|c| c.is_ascii_alphanumeric() || **c == b'_')
        .count();
    (n > 0).then(|| &text[..n + 1])
}
fn code(text: &str) -> &str {
    let mut quote = 0;
    let mut skip = false;
    for (i, c) in text.bytes().enumerate() {
        if skip {
            skip = false;
            continue;
        }
        if quote != 0 {
            if c == b'\\' {
                skip = true;
            } else if c == quote {
                quote = 0;
            }
        } else if c == b'"' || c == b'\'' {
            quote = c;
        } else if c == b'#' {
            return &text[..i];
        }
    }
    text
}
fn registers(text: &str) -> Vec<&str> {
    let b = text.as_bytes();
    let mut i = 0;
    let mut quote = 0;
    let mut result = Vec::new();
    let mut seen = HashSet::new();
    while i < b.len() {
        let c = b[i];
        if quote != 0 {
            if c == b'\\' {
                i = (i + 2).min(b.len());
                continue;
            }
            if c == quote {
                quote = 0;
            }
        } else if c == b'"' || c == b'\'' {
            quote = c;
        } else if (c == b'v' || c == b'p') && (i == 0 || b" \t,{".contains(&b[i - 1])) {
            let start = i;
            let mut end = i + 1;
            while end < b.len() && b[end].is_ascii_digit() {
                end += 1;
            }
            if end > i + 1 && (end == b.len() || b" \t,}.".contains(&b[end])) {
                let reg = &text[start..end];
                if seen.insert(reg) {
                    result.push(reg);
                }
                i = end;
                continue;
            }
        }
        i += 1;
    }
    result
}
fn payload(text: &str) -> Option<(&'static str, bool)> {
    let op = code(text).split([' ', '\t']).next()?;
    match op {
        ".packed-switch" => Some((".end packed-switch", true)),
        ".sparse-switch" => Some((".end sparse-switch", true)),
        ".array-data" => Some((".end array-data", false)),
        _ => None,
    }
}
fn kind(op: &str) -> u32 {
    if op.starts_with("return") {
        RETURN
    } else if op == "throw" {
        THROW
    } else if op.starts_with("goto")
        || matches!(
            op,
            "if-eq"
                | "if-ne"
                | "if-lt"
                | "if-ge"
                | "if-gt"
                | "if-le"
                | "if-eqz"
                | "if-nez"
                | "if-ltz"
                | "if-gez"
                | "if-gtz"
                | "if-lez"
        )
    {
        BRANCH
    } else if matches!(op, "packed-switch" | "sparse-switch") {
        SWITCH
    } else {
        CODE
    }
}
fn rows<'a>(lines: &[&'a str]) -> Option<(Vec<Row<'a>>, HashMap<&'a str, Vec<&'a str>>, i32)> {
    let mut out = Vec::new();
    let mut tables = HashMap::new();
    let mut source = None;
    let mut offset = 0;
    let mut i = 0;
    let mut items = 0usize;
    while i < lines.len() {
        let text = lines[i];
        if text.is_empty() || text.starts_with('#') {
            i += 1;
            continue;
        }
        if let Some(num) = text.strip_prefix(".line ") {
            source = num.trim().split([' ', ',']).next()?.parse().ok();
        } else if let Some(l) = label(text) {
            // A payload label may have intervening comments or blank lines.
            let mut j = i + 1;
            while j < lines.len() && (lines[j].is_empty() || lines[j].starts_with('#')) {
                j += 1;
            }
            if let Some((end, has_targets)) = lines.get(j).and_then(|s| payload(s)) {
                let mut targets = Vec::new();
                j += 1;
                while j < lines.len() && code(lines[j]).trim() != end {
                    if has_targets {
                        let t = code(lines[j]).trim();
                        if let Some(target) = label(t)
                            .or_else(|| t.rsplit_once("->").and_then(|(_, v)| label(v.trim())))
                        {
                            targets.push(target);
                            items += 1;
                            if items > MAX_ITEMS {
                                return None;
                            }
                        }
                    }
                    j += 1;
                }
                tables.insert(l, targets);
                i = j + 1;
                continue;
            } else {
                out.push(Row {
                    offset: -1,
                    line: i,
                    source,
                    kind: LABEL,
                    opcode: "",
                    target: None,
                    regs: Vec::new(),
                    label: Some(l),
                });
            }
        } else if let Some((end, _)) = payload(text) {
            while i + 1 < lines.len() {
                i += 1;
                if code(lines[i]).trim() == end {
                    break;
                }
            }
        } else if !text.starts_with('.') && !text.starts_with(':') {
            let c = code(text).trim();
            let op = c.split([' ', '\t']).next()?;
            if !op.is_empty() {
                let kind = kind(op);
                let target = if kind == BRANCH || kind == SWITCH {
                    c.split([' ', '\t', ',']).filter_map(label).next_back()
                } else {
                    None
                };
                let regs = registers(c);
                items += regs.len();
                if items > MAX_ITEMS {
                    return None;
                }
                out.push(Row {
                    offset,
                    line: i,
                    source,
                    kind,
                    opcode: op,
                    target,
                    regs,
                    label: None,
                });
                offset += 1;
            }
        }
        i += 1;
    }
    Some((out, tables, offset))
}

fn blocks<'a>(rows: &[Row<'a>], tables: &HashMap<&'a str, Vec<&'a str>>) -> Option<Vec<Block<'a>>> {
    let mut result: Vec<Block> = Vec::new();
    let mut labels = HashMap::new();
    let mut used = HashSet::new();
    let mut after = false;
    for (i, row) in rows.iter().enumerate() {
        if result.is_empty() || row.kind == LABEL || after {
            if let Some(last) = result.last_mut() {
                last.end = i;
            }
            let n = result.len();
            let base = if let Some(l) = row.label {
                l[1..].to_owned()
            } else if n == 0 {
                "entry".to_owned()
            } else {
                format!("b_{}", row.offset)
            };
            let id = if used.insert(base.clone()) {
                base
            } else {
                format!("{}#{}", base, n)
            };
            if let Some(l) = row.label {
                labels.insert(l, n);
            }
            result.push(Block {
                start: i,
                end: rows.len(),
                id,
                label: row.label,
                edges: Vec::new(),
            });
        }
        after = matches!(row.kind, BRANCH | RETURN | THROW | SWITCH);
    }
    let count = result.len();
    let mut items = 0;
    let mut work = 0usize;
    for (i, b) in result.iter_mut().enumerate() {
        let next = (i + 1 < count).then_some(i + 1);
        let last = rows[b.start..b.end].iter().rev().find(|r| r.kind != LABEL);
        let mut seen = HashSet::new();
        let mut add = |edge: usize| -> Option<()> {
            if seen.insert(edge) {
                items += 1;
                if items > MAX_ITEMS {
                    return None;
                }
                b.edges.push(edge);
            }
            Some(())
        };
        match last {
            Some(r) if r.kind == RETURN || r.kind == THROW => {}
            Some(r) if r.kind == BRANCH => {
                if let Some(target) = r.target.and_then(|t| labels.get(t)) {
                    add(*target)?;
                }
                if !r.opcode.starts_with("goto") {
                    if let Some(next) = next {
                        add(next)?;
                    }
                }
            }
            Some(r) if r.kind == SWITCH => {
                if let Some(targets) = r.target.and_then(|t| tables.get(t)) {
                    work = work.checked_add(targets.len())?;
                    if work > MAX_ITEMS {
                        return None;
                    }
                    for t in targets {
                        if let Some(edge) = labels.get(t) {
                            add(*edge)?;
                        }
                    }
                }
                // Packed/sparse switch always has a default fall-through.
                if let Some(next) = next {
                    add(next)?;
                }
            }
            _ => {
                if let Some(next) = next {
                    add(next)?;
                }
            }
        }
    }
    Some(result)
}
fn integer(out: &mut Vec<u8>, n: i32) -> Option<()> {
    if out.len() > MAX_PACKET - 4 {
        return None;
    }
    out.extend_from_slice(&n.to_le_bytes());
    Some(())
}
fn string(out: &mut Vec<u8>, s: Option<&str>) -> Option<()> {
    match s {
        Some(s) => {
            integer(out, i32::try_from(s.len()).ok()?)?;
            if s.len() > MAX_PACKET - out.len() {
                return None;
            }
            out.extend_from_slice(s.as_bytes());
            Some(())
        }
        None => integer(out, -1),
    }
}
/// UTF-8 input is already split and trimmed by the JVM. Packet includes
/// line indices and computed graph edges; Kotlin restores display text.
pub fn scan(data: &[u8]) -> Option<Vec<u8>> {
    if data.len() > 8 * 1024 * 1024 {
        return None;
    }
    let text = std::str::from_utf8(data).ok()?;
    let lines: Vec<&str> = text.split('\n').take(MAX_LINES + 1).collect();
    if lines.len() > MAX_LINES {
        return None;
    }
    let (rows, tables, count) = rows(&lines)?;
    let blocks = blocks(&rows, &tables)?;
    let mut out = Vec::new();
    integer(&mut out, rows.len() as i32)?;
    integer(&mut out, blocks.len() as i32)?;
    integer(&mut out, count)?;
    for r in rows {
        for n in [
            r.offset,
            r.line as i32,
            r.source.is_some() as i32,
            r.source.unwrap_or(0),
            r.kind as i32,
        ] {
            integer(&mut out, n)?;
        }
        string(&mut out, Some(r.opcode))?;
        string(&mut out, r.target)?;
        integer(&mut out, r.regs.len() as i32)?;
        for reg in r.regs {
            string(&mut out, Some(reg))?;
        }
    }
    for b in blocks {
        integer(&mut out, b.start as i32)?;
        integer(&mut out, b.end as i32)?;
        string(&mut out, Some(&b.id))?;
        string(&mut out, b.label)?;
        integer(&mut out, b.edges.len() as i32)?;
        for edge in b.edges {
            integer(&mut out, edge as i32)?;
        }
    }
    Some(out)
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn switch_fallthrough_sparse_and_no_fake_registers() {
        let text = [
            ".method public f()V",
            "const-string v0, \"v7 # p8\" # ignored v9",
            "sparse-switch v0, :table",
            ":default",
            "return-void",
            ":case",
            "goto :default",
            ":table",
            ".sparse-switch",
            "0x1 -> :case",
            ".end sparse-switch",
        ];
        let (r, t, n) = rows(&text).unwrap();
        assert_eq!(n, 4);
        assert_eq!(r[0].regs, ["v0"]);
        assert_eq!(t[":table"], [":case"]);
        let blocks = blocks(&r, &t).unwrap();
        assert_eq!(blocks[0].edges, [2, 1]);
        assert_eq!(blocks[2].edges, [1]);
        assert!(scan(text.join("\n").as_bytes()).is_some());
    }
    #[test]
    fn labels_named_data_are_not_payloads() {
        let (r, t, n) = rows(&[
            ":loop_data",
            "goto :loop_data",
            ":arr",
            ".array-data 1",
            "0x01t",
            ".end array-data",
        ])
        .unwrap();
        assert_eq!(n, 1);
        assert_eq!(r.len(), 2);
        assert!(t.contains_key(":arr"));
        assert_eq!(blocks(&r, &t).unwrap()[0].edges, [0]);
    }
}
