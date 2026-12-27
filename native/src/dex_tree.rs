//! Package trie for the DEX browser. Edges borrow UTF-16 components from
//! the request. No full ancestor strings are allocated during insertion.
use std::collections::HashMap;
const MAX_CLASSES: usize = 250_000;
const MAX_NODES: usize = 250_000;
const MAX_UNITS: usize = 4_000_000;
const MAX_DEPTH: usize = 128;
const MAX_PATH_UNITS: usize = 4_000_000;
#[derive(Default, Debug)]
struct Node {
    parent: usize,
    // Source class and prefix length identify a package without recoding it.
    source: usize,
    length: usize,
    direct: usize,
    total: usize,
    children: usize,
    child: usize,
    compact: usize,
    visible_parent: usize,
}
impl Node {
    fn shown(&self) -> bool {
        self.length == 0 || self.direct != 0 || self.children != 1
    }
}
struct Reader<'a>(&'a [u8]);
impl<'a> Reader<'a> {
    fn take(&mut self, n: usize) -> Option<&'a [u8]> {
        let (part, rest) = self.0.split_at_checked(n)?;
        self.0 = rest;
        Some(part)
    }
    fn count(&mut self, max: usize) -> Option<usize> {
        let n = u32::from_be_bytes(self.take(4)?.try_into().ok()?) as usize;
        (n <= max).then_some(n)
    }
}
struct Tree {
    nodes: Vec<Node>,
    owners: Vec<usize>,
}
fn build(bytes: &[u8]) -> Option<Tree> {
    let mut r = Reader(bytes);
    let count = r.count(MAX_CLASSES)?;
    if count > r.0.len() / 4 {
        return None;
    }
    let mut nodes = vec![Node::default()];
    let mut edges: HashMap<(usize, &[u8]), usize> = HashMap::new();
    let mut owners = Vec::with_capacity(count);
    let mut remaining = MAX_UNITS;
    let mut prefixes = MAX_PATH_UNITS;
    for source in 0..count {
        let len = r.count(remaining.min(65535))?;
        remaining -= len;
        let path = r.take(len * 2)?;
        let mut parent = 0;
        nodes[0].total += 1;
        if len > 0 {
            let mut start = 0;
            let mut depth = 0;
            for end in 0..=len {
                if end != len && path[end * 2..end * 2 + 2] != [0, b'.'] {
                    continue;
                }
                depth += 1;
                if depth > MAX_DEPTH || start == end {
                    return None;
                }
                let edge = (parent, &path[start * 2..end * 2]);
                let id = if let Some(&known) = edges.get(&edge) {
                    known
                } else {
                    if nodes.len() >= MAX_NODES {
                        return None;
                    }
                    prefixes = prefixes.checked_sub(end)?;
                    let id = nodes.len();
                    nodes.push(Node {
                        parent,
                        source,
                        length: end,
                        compact: id,
                        ..Node::default()
                    });
                    edges.insert(edge, id);
                    nodes[parent].children += 1;
                    nodes[parent].child = id;
                    id
                };
                nodes[id].total += 1;
                parent = id;
                start = end + 1;
            }
        }
        nodes[parent].direct += 1;
        owners.push(parent);
    }
    if !r.0.is_empty() {
        return None;
    }
    // Parents precede children. Resolve chains once in each direction,
    // after late insertions have turned earlier chains into branches.
    for id in 1..nodes.len() {
        let p = nodes[id].parent;
        nodes[id].visible_parent = if nodes[p].shown() {
            p
        } else {
            nodes[p].visible_parent
        };
    }
    for id in (1..nodes.len()).rev() {
        if !nodes[id].shown() {
            nodes[id].compact = nodes[nodes[id].child].compact;
        }
    }
    Some(Tree { nodes, owners })
}
pub fn plan(bytes: &[u8]) -> Option<Vec<u8>> {
    let tree = build(bytes)?;
    let mut out = Vec::with_capacity(4 + 24 * (tree.nodes.len() - 1) + 4 * tree.owners.len());
    let mut emit = |n: usize| out.extend_from_slice(&(n as u32).to_be_bytes());
    emit(tree.nodes.len() - 1);
    for n in tree.nodes.iter().skip(1) {
        for v in [
            n.parent,
            n.source,
            n.length,
            n.total,
            n.compact,
            n.visible_parent,
        ] {
            emit(v);
        }
    }
    for id in tree.owners {
        emit(id);
    }
    Some(out)
}
#[cfg(test)]
mod tests {
    use super::*;
    fn packet(paths: &[&str]) -> Vec<u8> {
        let mut out = (paths.len() as u32).to_be_bytes().to_vec();
        for p in paths {
            out.extend_from_slice(&(p.encode_utf16().count() as u32).to_be_bytes());
            for c in p.encode_utf16() {
                out.extend_from_slice(&c.to_be_bytes());
            }
        }
        out
    }
    #[test]
    fn branches_and_default_package() {
        let tree = build(&packet(&["", "a.b.c", "a.b.d", "a.b.c", "x.y.z"])).unwrap();
        assert_eq!(tree.owners, [0, 3, 4, 3, 7]);
        assert_eq!(tree.nodes[1].compact, 2);
        assert_eq!(tree.nodes[2].total, 3);
        assert_eq!(tree.nodes[3].visible_parent, 2);
        assert_eq!(tree.nodes[7].visible_parent, 0);
        assert_eq!(tree.nodes[5].compact, 7);
    }
    #[test]
    fn direct_class_breaks_chain() {
        let tree = build(&packet(&["a.b.c", "a.b"])).unwrap();
        assert_eq!(tree.nodes[1].compact, 2);
        assert_eq!(tree.nodes[3].visible_parent, 2);
        assert_eq!(tree.nodes[2].direct, 1);
    }
    #[test]
    fn unicode_and_bounds() {
        let p = packet(&["سلام.😀", "سلام.😀"]);
        assert_eq!(build(&p).unwrap().nodes[2].length, 7);
        for n in 0..p.len() {
            assert!(plan(&p[..n]).is_none());
        }
        assert!(plan(&packet(&["a..b"])).is_none());
        assert!(plan(&packet(&[&"a.".repeat(129)])).is_none());
        assert_eq!(plan(&packet(&[])).unwrap(), [0; 4]);
    }
}
