//! Geometry and final text preparation for the reader. Coordinates are
//! f32 throughout to keep the same rounding as Android's viewport.
const MAX_PAGES: usize = 250_000;
const MAX_CHARS: usize = 250_000;

fn float(bytes: &[u8]) -> Option<f32> {
    let value = f32::from_le_bytes(bytes.get(..4)?.try_into().ok()?);
    value.is_finite().then_some(value)
}

fn put(out: &mut Vec<u8>, value: f32) -> Option<()> {
    if !value.is_finite() {
        return None;
    }
    out.extend_from_slice(&value.to_le_bytes());
    Some(())
}

struct View {
    width: f32,
    gap: f32,
    margin: f32,
    top: f32,
    bottom: f32,
}

impl View {
    fn parse(header: &[u8]) -> Option<Self> {
        let view = Self {
            width: float(header)?,
            gap: float(&header[4..])?,
            margin: float(&header[8..])?,
            top: float(&header[12..])?,
            bottom: float(&header[16..])?,
        };
        if view.width <= 0.
            || view.gap < 0.
            || view.margin < 0.
            || view.top < 0.
            || view.bottom < 0.
        {
            return None;
        }
        Some(view)
    }
}

/// Compute a width-normalized vertical document, including the fixed
/// insets above the first page and below the last. Each record describes
/// the page's top edge, scaled width and height in document coordinates.
pub fn document(data: &[u8]) -> Option<Vec<u8>> {
    let sizes = data.get(20..)?;
    let count = sizes.len() / 8;
    if sizes.len() % 8 != 0 || count > MAX_PAGES {
        return None;
    }
    let view = View::parse(&data[..20])?;
    let mut widest = 1f32;
    for pair in sizes.chunks_exact(8) {
        let w = float(pair)?;
        let h = float(&pair[4..])?;
        if w <= 0. || h <= 0. {
            return None;
        }
        widest = widest.max(w);
    }
    let scale = ((view.width - 2. * view.margin) / widest).max(0.01);
    let mut y = view.margin + view.top;
    let mut out = Vec::with_capacity(8 + count * 12);
    put(&mut out, scale)?;
    for pair in sizes.chunks_exact(8) {
        let w = float(pair)? * scale;
        let h = float(&pair[4..])? * scale;
        if w <= 0. || h <= 0. {
            return None;
        }
        put(&mut out, y)?;
        put(&mut out, w)?;
        put(&mut out, h)?;
        let next = y + (h + view.gap);
        if next <= y {
            return None;
        }
        y = next;
    }
    let total = if count == 0 {
        0.
    } else {
        y - view.gap + view.margin + view.bottom
    };
    put(&mut out, total)?;
    Some(out)
}

const PAIRS: [(u16, u16); 6] = [
    (40, 41),
    (91, 93),
    (123, 125),
    (60, 62),
    (0xab, 0xbb),
    (0x2039, 0x203a),
];

#[derive(Default, Copy, Clone)]
struct Occurrences {
    opens: usize,
    closes: usize,
    first: usize,
    last: usize,
    closing_first: bool,
}

impl Occurrences {
    fn add(&mut self, at: usize, closing: bool) {
        if self.opens + self.closes == 0 {
            self.first = at;
            self.closing_first = closing;
        }
        self.last = at;
        if closing {
            self.closes += 1
        } else {
            self.opens += 1
        }
    }
    fn mirror(&self) -> bool {
        self.closing_first && self.opens == self.closes && self.opens > 0
    }
}

fn bracket(unit: u16) -> Option<(usize, bool)> {
    match unit {
        40 | 41 => Some((0, unit == 41)),
        91 | 93 => Some((1, unit == 93)),
        123 | 125 => Some((2, unit == 125)),
        60 | 62 => Some((3, unit == 62)),
        0xab | 0xbb => Some((4, unit == 0xbb)),
        0x2039 | 0x203a => Some((5, unit == 0x203a)),
        _ => None,
    }
}

// PDF text extraction may give both ends of a pair the same orientation.
// Preserve the original reader heuristic, without allocating per-symbol
// lists. Matching never crosses a line or changes UTF-16 offsets.
fn repair_line(line: &mut [u16], rtl: bool) {
    let mut counts = [Occurrences::default(); 6];
    for (i, &unit) in line.iter().enumerate() {
        if let Some((kind, closing)) = bracket(unit) {
            counts[kind].add(i, closing);
        }
    }
    if rtl && counts.iter().any(Occurrences::mirror) {
        for unit in line.iter_mut() {
            if let Some((kind, closing)) = bracket(*unit) {
                if counts[kind].mirror() {
                    let (open, close) = PAIRS[kind];
                    *unit = if closing { open } else { close };
                }
            }
        }
    }
    for (kind, items) in counts.iter().enumerate() {
        let (open, close) = PAIRS[kind];
        match (items.opens, items.closes) {
            (2, 0) => line[items.last] = close,
            (0, 2) => line[items.first] = open,
            _ => {}
        }
    }
}

struct Line {
    start: usize,
    rtl: bool,
}

fn line_table(bytes: &[u8], length: usize) -> Option<Vec<Line>> {
    let mut lines = Vec::with_capacity(bytes.len() / 8);
    for record in bytes.chunks_exact(8) {
        let start = u32::from_le_bytes(record[..4].try_into().unwrap()) as usize;
        let flag = u32::from_le_bytes(record[4..].try_into().unwrap());
        if start > length || flag > 1 {
            return None;
        }
        if let Some(Line {
            start: previous, ..
        }) = lines.last()
        {
            if start <= *previous {
                return None;
            }
        } else if start != 0 {
            return None;
        }
        lines.push(Line {
            start,
            rtl: flag != 0,
        });
    }
    Some(lines)
}

/// For each line cache the vertical span of visible glyphs. During handle
/// dragging, the reader only needs to scan glyphs on the closest line.
fn vertical_span(glyphs: &[u8]) -> Option<(f32, f32)> {
    let mut top = f32::MAX;
    let mut bottom = f32::MIN;
    for record in glyphs.chunks_exact(16) {
        let x = float(record)?;
        let y = float(&record[4..])?;
        let right = float(&record[8..])?;
        let lower = float(&record[12..])?;
        if right > x && lower > y {
            top = top.min(y);
            bottom = bottom.max(lower);
        }
    }
    Some((top, bottom))
}

/// Request: line starts and directions, geometry, then UTF-16 text.
/// Response: one (top,bottom) tuple per line and the repaired text.
pub fn prepare(data: &[u8], length: i32, count: i32) -> Option<Vec<u8>> {
    let length = usize::try_from(length).ok()?;
    let count = usize::try_from(count).ok()?;
    if length > MAX_CHARS || count == 0 || count > length + 1 {
        return None;
    }
    let header = 8 * count;
    let body = header + 16 * length;
    if data.len() != body + 2 * length {
        return None;
    }
    let lines = line_table(&data[..header], length)?;
    let boxes = &data[header..body];
    let mut text: Vec<_> = data[body..]
        .chunks_exact(2)
        .map(|pair| u16::from_le_bytes([pair[0], pair[1]]))
        .collect();
    let mut result = Vec::with_capacity(header + length * 2);
    for (i, line) in lines.iter().enumerate() {
        let end = if let Some(next) = lines.get(i + 1) {
            let at = next.start - 1;
            if text[at] != 10 {
                return None;
            }
            at
        } else {
            length
        };
        repair_line(&mut text[line.start..end], line.rtl);
        let (top, bottom) = vertical_span(&boxes[line.start * 16..end * 16])?;
        put(&mut result, top)?;
        put(&mut result, bottom)?;
    }
    result.extend(text.into_iter().flat_map(u16::to_le_bytes));
    Some(result)
}

#[cfg(test)]
mod tests {
    use super::*;
    fn floats(values: &[f32]) -> Vec<u8> {
        values.iter().flat_map(|x| x.to_le_bytes()).collect()
    }
    fn decode(bytes: &[u8]) -> Vec<f32> {
        bytes.chunks_exact(4).map(|p| float(p).unwrap()).collect()
    }
    #[test]
    fn different_media_boxes_and_insets() {
        let bytes = floats(&[220., 5., 10., 20., 30., 100., 200., 50., 50.]);
        assert_eq!(
            decode(&document(&bytes).unwrap()),
            [2., 30., 200., 400., 435., 100., 100., 575.]
        );
        assert_eq!(decode(&document(&bytes[..20]).unwrap()), [200., 0.]);
        assert!(document(&bytes[..35]).is_none());
    }
    #[test]
    fn invalid_dimensions_and_overflow() {
        for value in [f32::NAN, f32::INFINITY, 0., -2., f32::MAX] {
            let bytes = floats(&[200., 0., 0., 0., 0., 1., value]);
            assert!(document(&bytes).is_none());
        }
        assert!(document(&[]).is_none());
    }
    fn repaired(s: &str, rtl: bool) -> String {
        let mut units: Vec<_> = s.encode_utf16().collect();
        repair_line(&mut units, rtl);
        String::from_utf16(&units).unwrap()
    }
    #[test]
    fn all_bracket_families() {
        for (a, b) in PAIRS {
            let open = char::from_u32(a as u32).unwrap();
            let close = char::from_u32(b as u32).unwrap();
            let expected = format!("{open}سلام😀{close}");
            let backwards = format!("{close}سلام😀{open}");
            assert_eq!(repaired(&backwards, true), expected);
            assert_eq!(repaired(&backwards, false), backwards);
            for rtl in [true, false] {
                assert_eq!(repaired(&format!("{open}سلام😀{open}"), rtl), expected);
                assert_eq!(repaired(&format!("{close}سلام😀{close}"), rtl), expected);
            }
        }
        assert_eq!(repaired(")))", true), ")))");
        assert_eq!(repaired(")x[ی](", true), "(x[ی])");
    }
    #[test]
    fn bounds_skip_blank_glyphs_and_separators() {
        let mut packet: Vec<_> = [0u32, 1, 4, 0]
            .into_iter()
            .flat_map(u32::to_le_bytes)
            .collect();
        packet.extend(floats(&[
            0., 10., 3., 15., 0., -5., 0., 999., 9., 8., 12., 16., 0., -100., 123., 555., 0., 0.,
            0., 0.,
        ]));
        packet.extend(")ی(\nx".encode_utf16().flat_map(u16::to_le_bytes));
        let result = prepare(&packet, 5, 2).unwrap();
        assert_eq!(decode(&result[..16]), [8., 16., f32::MAX, f32::MIN]);
        assert_eq!(
            &result[16..],
            "(ی)\nx"
                .encode_utf16()
                .flat_map(u16::to_le_bytes)
                .collect::<Vec<_>>()
        );
        for len in 0..packet.len() {
            assert!(prepare(&packet[..len], 5, 2).is_none())
        }
        packet[8] = 3;
        assert!(prepare(&packet, 5, 2).is_none());
        packet[8] = 0;
        assert!(prepare(&packet, 5, 2).is_none());
    }
}
