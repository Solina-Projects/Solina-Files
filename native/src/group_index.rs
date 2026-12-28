//! Group row positions by exact UTF-16BE key, preserving the first occurrence
//! of every group and the original order within each group.
use std::collections::HashMap;
const MAX_ROWS: usize = 250_000;
const MAX_BYTES: usize = 32 * 1024 * 1024;

fn count(data: &mut &[u8], limit: usize) -> Option<usize> {
    let value = u32::from_be_bytes(data.get(..4)?.try_into().ok()?) as usize;
    *data = &data[4..];
    (value <= limit).then_some(value)
}

// A flat permutation with group lengths avoids one allocation per unique key.
pub fn groups(mut data: &[u8]) -> Option<Vec<u8>> {
    if data.len() > MAX_BYTES {
        return None;
    }
    let n = count(&mut data, MAX_ROWS)?;
    if n > data.len() / 4 {
        return None;
    }
    let mut ids = HashMap::new();
    let mut lengths = Vec::new();
    let mut owners = Vec::with_capacity(n);
    for _ in 0..n {
        let bytes = count(&mut data, 65535)? * 2;
        let key = data.get(..bytes)?;
        data = &data[bytes..];
        let id = *ids.entry(key).or_insert_with(|| {
            let next = lengths.len();
            lengths.push(0usize);
            next
        });
        lengths[id] += 1;
        owners.push(id);
    }
    if !data.is_empty() {
        return None;
    }
    drop(ids);
    let mut output = vec![0u8; 4 * (1 + lengths.len() + n)];
    output[..4].copy_from_slice(&(lengths.len() as u32).to_be_bytes());
    let mut start = 4 * (1 + lengths.len());
    for (group, length) in lengths.iter_mut().enumerate() {
        let offset = 4 * (1 + group);
        output[offset..offset + 4].copy_from_slice(&(*length as u32).to_be_bytes());
        let next = start + 4 * *length;
        *length = start;
        start = next;
    }
    for (row, owner) in owners.into_iter().enumerate() {
        let at = lengths[owner];
        output[at..at + 4].copy_from_slice(&(row as u32).to_be_bytes());
        lengths[owner] += 4;
    }
    Some(output)
}

#[cfg(test)]
mod tests {
    use super::*;
    fn packet(keys: &[&[u16]]) -> Vec<u8> {
        let mut data = (keys.len() as u32).to_be_bytes().to_vec();
        for key in keys {
            data.extend_from_slice(&(key.len() as u32).to_be_bytes());
            for unit in *key {
                data.extend_from_slice(&unit.to_be_bytes())
            }
        }
        data
    }
    #[test]
    fn exact_java_keys_and_order() {
        let data = packet(&[&[], &[65], &[97], &[], &[0xd800], &[65], &[0xd800]]);
        assert_eq!(
            groups(&data).unwrap(),
            [4u32, 2, 2, 1, 2, 0, 3, 1, 5, 2, 4, 6]
                .map(u32::to_be_bytes)
                .concat()
        );
        assert_eq!(groups(&packet(&[])).unwrap(), [0; 4]);
    }
    #[test]
    fn strict_framing() {
        let mut data = packet(&[&[0, 1], &[], &[2]]);
        for end in 0..data.len() {
            assert!(groups(&data[..end]).is_none())
        }
        data.push(0);
        assert!(groups(&data).is_none());
        assert!(groups(&[255; 4]).is_none());
        assert!(groups(&[0, 0, 0, 1, 0, 1, 0, 0]).is_none());
    }
    #[test]
    fn maximum_rows_single_group() {
        let mut data = vec![0; 4 * (MAX_ROWS + 1)];
        data[..4].copy_from_slice(&(MAX_ROWS as u32).to_be_bytes());
        let out = groups(&data).unwrap();
        assert_eq!(out.len(), 4 * (MAX_ROWS + 2));
        for (i, b) in out[8..].chunks_exact(4).enumerate() {
            assert_eq!(b, (i as u32).to_be_bytes())
        }
    }
}
