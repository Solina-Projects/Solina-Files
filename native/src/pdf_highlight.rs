//! Page-wide highlight geometry. Offsets refer to UTF-16 slots, including
//! empty glyph boxes such as newlines and continuation units.
#[derive(Clone, Copy)]
struct Rect {
    left: f32,
    top: f32,
    right: f32,
    bottom: f32,
}

impl Rect {
    fn read(bytes: &[u8]) -> Option<Self> {
        let mut fields = bytes
            .chunks_exact(4)
            .map(|p| f32::from_le_bytes(p.try_into().unwrap()));
        let mut next = || fields.next().filter(|v| v.is_finite());
        Some(Self {
            left: next()?,
            top: next()?,
            right: next()?,
            bottom: next()?,
        })
    }

    fn visible(self) -> bool {
        self.left < self.right && self.top < self.bottom
    }

    fn absorb(&mut self, other: Self) -> bool {
        let height = (self.bottom - self.top).max(other.bottom - other.top);
        if other.left > self.right + 0.35 * height {
            return false;
        }
        self.top = self.top.min(other.top);
        self.right = self.right.max(other.right);
        self.bottom = self.bottom.max(other.bottom);
        true
    }

    fn write(self, out: &mut Vec<u8>) {
        for f in [self.left, self.top, self.right, self.bottom] {
            out.extend_from_slice(&f.to_le_bytes());
        }
    }
}

fn index(bytes: &[u8]) -> usize {
    u32::from_le_bytes(bytes[..4].try_into().unwrap()) as usize
}

// Each run belongs to one hit on one line. Sort by visual position so
// mixed-direction runs merge identically to the stable JVM ordering.
fn render(run: &[u8], scratch: &mut Vec<Rect>, out: &mut Vec<u8>) -> Option<()> {
    scratch.clear();
    for glyph in run.chunks_exact(16) {
        let rect = Rect::read(glyph)?;
        if rect.visible() {
            scratch.push(rect)
        }
    }
    scratch.sort_by(|a, b| a.left.total_cmp(&b.left));
    if let Some((&first, rest)) = scratch.split_first() {
        let mut current = first;
        for &piece in rest {
            if !current.absorb(piece) {
                current.write(out);
                current = piece;
            }
        }
        current.write(out);
    }
    Some(())
}

/// Packet: line starts, half-open hit pairs, then four floats per page unit.
/// Bound aggregate work too: adjacent matches may share trailing marks.
pub fn rectangles(data: &[u8], lines: i32, hits: i32) -> Option<Vec<u8>> {
    if !(1..=250001).contains(&lines) || !(1..=250000).contains(&hits) {
        return None;
    }
    let line_bytes = lines as usize * 4;
    let header = line_bytes + hits as usize * 8;
    let boxes = data.get(header..)?;
    let len = boxes.len() / 16;
    if boxes.len() % 16 != 0 || len > 250000 {
        return None;
    }
    let starts: Vec<_> = data[..line_bytes].chunks_exact(4).map(index).collect();
    if starts[0] != 0 || starts.last()? > &len || starts.windows(2).any(|p| p[0] >= p[1]) {
        return None;
    }
    let mut budget = 500000usize;
    let mut out = Vec::new();
    let mut scratch = Vec::new();
    for pair in data[line_bytes..header].chunks_exact(8) {
        let mut at = index(pair);
        let stop = index(&pair[4..]);
        if at >= stop || stop > len {
            return None;
        }
        budget = budget.checked_sub(stop - at)?;
        let mut next = starts.partition_point(|&v| v <= at);
        while at < stop {
            let limit = starts.get(next).map_or(len, |v| v - 1).min(stop);
            if at < limit {
                render(&boxes[at * 16..limit * 16], &mut scratch, &mut out)?;
            }
            if limit == stop {
                break;
            }
            at = limit + 1;
            next += 1;
        }
    }
    Some(out)
}

#[cfg(test)]
mod tests {
    use super::*;
    fn packet(lines: &[u32], ranges: &[u32], xs: &[f32]) -> Vec<u8> {
        let mut data: Vec<_> = lines
            .iter()
            .chain(ranges)
            .flat_map(|x| x.to_le_bytes())
            .collect();
        for &x in xs {
            data.extend([x, 0., x + 1., 10.].into_iter().flat_map(f32::to_le_bytes));
        }
        data
    }
    #[test]
    fn rtl_gaps_and_line_breaks() {
        let input = packet(&[0, 4], &[0, 6], &[12., 4., 0., 99., 1., 0.]);
        let result = rectangles(&input, 2, 1).unwrap();
        let coords: Vec<_> = result
            .chunks_exact(4)
            .map(|b| f32::from_le_bytes(b.try_into().unwrap()))
            .collect();
        assert_eq!(
            coords,
            [0., 0., 5., 10., 12., 0., 13., 10., 0., 0., 2., 10.]
        );
    }
    #[test]
    fn no_merge_across_hits() {
        let input = packet(&[0], &[0, 1, 1, 2], &[1., 2.]);
        assert_eq!(rectangles(&input, 1, 2).unwrap().len(), 32);
    }
    #[test]
    fn reject_invalid_geometry() {
        let data = packet(&[0], &[0, 2], &[0., 1.]);
        for i in 0..data.len() {
            assert!(rectangles(&data[..i], 1, 1).is_none())
        }
        assert!(rectangles(&packet(&[0, 0], &[0, 1], &[0.]), 2, 1).is_none());
        assert!(rectangles(&packet(&[0], &[0, 1], &[f32::NAN]), 1, 1).is_none());
        assert!(rectangles(&data, -1, 1).is_none());
    }
}
