//! Page-tree traversal over bounded facts resolved by the JVM. The native
//! engine owns DFS order, cycle suppression, depth and per-key inheritance.
use std::collections::{HashMap, HashSet};
const MAX_NODES: usize = 100_000;
const MAX_EDGES: usize = 250_000;
const NO_OWNER: u32 = u32::MAX;
const MAX_DEPTH: usize = 128;
#[derive(Clone, Copy)]
struct Ref {
    id: u32,
    generation: u32,
}
struct Node {
    branch: bool,
    mask: u32,
    kids: Vec<Ref>,
}
struct Reader<'a> {
    data: &'a [u8],
    at: usize,
}
impl Reader<'_> {
    fn u32(&mut self) -> Option<u32> {
        let v = u32::from_le_bytes(
            self.data
                .get(self.at..self.at.checked_add(4)?)?
                .try_into()
                .ok()?,
        );
        self.at += 4;
        Some(v)
    }
    fn reference(&mut self) -> Option<Ref> {
        let id = self.u32()?;
        let generation = self.u32()?;
        (id <= i32::MAX as u32 && generation <= i32::MAX as u32).then_some(Ref { id, generation })
    }
}
fn push(out: &mut Vec<u8>, n: u32) {
    out.extend_from_slice(&n.to_le_bytes());
}
#[derive(Clone, Copy)]
struct Page {
    reference: Ref,
    owners: [u32; 4],
}
fn visit(
    reference: Ref,
    inherited: [u32; 4],
    depth: usize,
    nodes: &HashMap<u32, Node>,
    seen: &mut HashSet<u32>,
    tree: &mut Vec<u32>,
    pages: &mut Vec<Page>,
) {
    if depth > MAX_DEPTH || !seen.insert(reference.id) {
        return;
    }
    let Some(node) = nodes.get(&reference.id) else {
        return;
    };
    if node.branch {
        tree.push(reference.id);
        let mut next = inherited;
        for (i, owner) in next.iter_mut().enumerate() {
            if node.mask & (1 << i) != 0 {
                *owner = reference.id;
            }
        }
        for &child in &node.kids {
            visit(child, next, depth + 1, nodes, seen, tree, pages);
        }
    } else {
        let mut owners = inherited;
        for (i, owner) in owners.iter_mut().enumerate() {
            // Explicit PdfNull counts as present, exactly as in the JVM.
            if node.mask & (1 << i) != 0 {
                *owner = NO_OWNER;
            }
        }
        pages.push(Page { reference, owners });
    }
}
/// Packet root(id,generation), node count, (id,branch,mask,num kids,refs).
/// Missing/unresolvable child dictionaries are absent. Result: branch count,
/// page count, branch IDs, and each leaf ref plus four inherited source IDs.
pub fn plan(data: &[u8]) -> Option<Vec<u8>> {
    let mut p = Reader { data, at: 0 };
    let root = p.reference()?;
    let count = p.u32()? as usize;
    if count > MAX_NODES {
        return None;
    }
    let mut nodes = HashMap::with_capacity(count);
    let mut edges = 0usize;
    for _ in 0..count {
        let id = p.u32()?;
        let branch = p.u32()?;
        let mask = p.u32()?;
        let n = p.u32()? as usize;
        edges = edges.checked_add(n)?;
        if id > i32::MAX as u32
            || branch > 1
            || mask > 15
            || edges > MAX_EDGES
            || (branch == 0 && n != 0)
            || n > (data.len() - p.at) / 8
        {
            return None;
        }
        let kids = (0..n).map(|_| p.reference()).collect::<Option<Vec<_>>>()?;
        if nodes
            .insert(
                id,
                Node {
                    branch: branch == 1,
                    mask,
                    kids,
                },
            )
            .is_some()
        {
            return None;
        }
    }
    if p.at != data.len() {
        return None;
    }
    let mut seen = HashSet::new();
    let mut pages = Vec::new();
    let mut tree = Vec::new();
    visit(
        root,
        [NO_OWNER; 4],
        0,
        &nodes,
        &mut seen,
        &mut tree,
        &mut pages,
    );
    let mut out = Vec::with_capacity(8 + tree.len() * 4 + pages.len() * 24);
    push(&mut out, tree.len() as u32);
    push(&mut out, pages.len() as u32);
    for id in tree {
        push(&mut out, id);
    }
    for page in pages {
        push(&mut out, page.reference.id);
        push(&mut out, page.reference.generation);
        for id in page.owners {
            push(&mut out, id);
        }
    }
    Some(out)
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn nested_inheritance_cycles_and_dfs_order() {
        let words = [
            1, 0, 4, 1, 1, 3, 3, 2, 0, 4, 0, 3, 7, 2, 1, 2, 3, 1, 0, 3, 6, 9, 0, 3, 0, 1, 0, 4, 0,
            0, 0,
        ];
        let bytes: Vec<u8> = words.into_iter().flat_map(u32::to_le_bytes).collect();
        let actual: Vec<_> = plan(&bytes)
            .unwrap()
            .chunks_exact(4)
            .map(|x| u32::from_le_bytes(x.try_into().unwrap()))
            .collect();
        assert_eq!(
            actual,
            [2, 2, 1, 2, 3, 6, NO_OWNER, 2, NO_OWNER, NO_OWNER, 4, 0, 1, 1, NO_OWNER, NO_OWNER]
        );
        assert!(plan(&bytes[..bytes.len() - 1]).is_none());
    }
}
