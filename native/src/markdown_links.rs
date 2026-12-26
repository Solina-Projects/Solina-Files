//! Resolve only the local/web link categories supported by the Android
//! reader. This is path normalization, NOT an authorization check.
const MAX_TEXT: usize = 128 * 1024;

fn hex(c: u8) -> Option<u8> {
    match c {
        b'0'..=b'9' => Some(c - b'0'),
        b'a'..=b'f' => Some(c - b'a' + 10),
        b'A'..=b'F' => Some(c - b'A' + 10),
        _ => None,
    }
}
fn decode(s: &str) -> Option<String> {
    let b = s.as_bytes();
    let mut out = Vec::with_capacity(b.len());
    let mut i = 0;
    while i < b.len() {
        if b[i] == b'%' && i + 2 < b.len() {
            if let (Some(a), Some(c)) = (hex(b[i + 1]), hex(b[i + 2])) {
                out.push((a << 4) | c);
                i += 3;
                continue;
            }
        }
        // Preserve all unescaped UTF-8 bytes, including astral characters.
        out.push(b[i]);
        i += 1;
    }
    // Java determines replacement semantics for malformed encoded UTF-8.
    String::from_utf8(out).ok()
}
fn scheme(s: &str) -> Option<&str> {
    let (a, _) = s.split_once(':')?;
    if a.as_bytes().first()?.is_ascii_alphabetic()
        && a.bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'+' | b'.' | b'-'))
    {
        Some(a)
    } else {
        None
    }
}
fn normalize(path: &str) -> String {
    let mut items = Vec::new();
    for x in path.split('/') {
        match x {
            "" | "." => {}
            ".." => {
                items.pop();
            }
            _ => items.push(x),
        }
    }
    format!("/{}", items.join("/"))
}
#[derive(Debug, PartialEq, Eq)]
enum Link {
    Unsupported,
    Web(String),
    Local(String, Option<String>),
    Anchor(String),
}
fn local(folder: &str, link: &str) -> Option<Link> {
    let (before, frag) = match link.split_once('#') {
        Some((a, b)) => (a, Some(decode(b)?)),
        None => (link, None),
    };
    let path = decode(before.split('?').next()?)?;
    if path.is_empty() {
        return Some(frag.map(Link::Anchor).unwrap_or(Link::Unsupported));
    }
    let joined = if path.starts_with('/') {
        path
    } else {
        format!("{}/{}", folder.trim_end_matches('/'), path)
    };
    Some(Link::Local(normalize(&joined), frag))
}

fn resolve(folder: &str, link: &str) -> Option<Link> {
    if link.is_empty() {
        return Some(Link::Unsupported);
    }
    if let Some(fragment) = link.strip_prefix('#') {
        return Some(Link::Anchor(decode(fragment)?));
    }
    if let Some(s) = scheme(link) {
        if ["http", "https", "mailto"]
            .iter()
            .any(|w| s.eq_ignore_ascii_case(w))
        {
            return Some(Link::Web(link.to_owned()));
        } else if s.eq_ignore_ascii_case("file") {
            return local("/", &format!("/{}", link.get(5..)?.trim_start_matches('/')));
        } else {
            return Some(Link::Unsupported);
        }
    }
    local(folder, link)
}

fn field(out: &mut Vec<u8>, s: &str) {
    out.extend_from_slice(&(s.len() as u32).to_le_bytes());
    out.extend_from_slice(s.as_bytes());
}
/// Packet: trimmed link UTF-8 followed by base folder, split at link_len.
/// Result contains category byte and length-prefixed UTF-8 fields.
pub fn packet(data: &[u8], link_len: i32) -> Option<Vec<u8>> {
    if data.len() > MAX_TEXT {
        return None;
    }
    let n = usize::try_from(link_len).ok()?;
    let link = std::str::from_utf8(data.get(..n)?).ok()?;
    let folder = std::str::from_utf8(data.get(n..)?).ok()?;
    let mut out = Vec::new();
    match resolve(folder, link)? {
        Link::Unsupported => out.push(0),
        Link::Web(s) => {
            out.push(1);
            field(&mut out, &s);
        }
        Link::Local(p, f) => {
            out.push(2);
            field(&mut out, &p);
            match f {
                Some(s) => {
                    out.push(1);
                    field(&mut out, &s);
                }
                None => out.push(0),
            }
        }
        Link::Anchor(s) => {
            out.push(3);
            field(&mut out, &s);
        }
    }
    Some(out)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn categorizes() {
        assert_eq!(
            resolve("/a", "HTTPS://x/#a"),
            Some(Link::Web("HTTPS://x/#a".into()))
        );
        assert_eq!(resolve("/a", "data:x"), Some(Link::Unsupported));
        assert_eq!(resolve("/a", "?q#"), Some(Link::Anchor("".into())));
        assert_eq!(
            resolve("/a", "FiLe:////a/b/../x?q#م"),
            Some(Link::Local("/a/x".into(), Some("م".into())))
        );
        assert_eq!(
            resolve("/a", "../../😀/%D8%A7%20b.png#%23"),
            Some(Link::Local("/😀/ا b.png".into(), Some("#".into())))
        );
        assert_eq!(resolve("/a", "%FF"), None);
        assert_eq!(
            resolve("/a", "a%G0"),
            Some(Link::Local("/a/a%G0".into(), None))
        );
    }
}
