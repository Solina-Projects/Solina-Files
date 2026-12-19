//! Streaming local UTF-8 search. Never expose partial hits on failure.
use crate::{cancellation, name_match};
use std::io::{self, Read};

const MAX_BYTES: usize = 25 * 1024 * 1024;
const BLOCK: usize = 32 * 1024;
const PREVIEW: usize = 200;
const REGEX_LINE_LIMIT: usize = 128 * 1024;

fn whitespace(c: char) -> bool {
    // Kotlin Char.isWhitespace includes the information separators but not NEL.
    (c.is_whitespace() && c != '\u{85}') || ('\u{1c}'..='\u{1f}').contains(&c)
}

// KMP retains a prefix length across blocks, even for one very long line.
struct Literal {
    needle: Vec<char>,
    prefix: Vec<usize>,
    units: usize,
    matched: usize,
}

impl Literal {
    fn new(text: &str, sensitive: bool) -> Self {
        let needle: Vec<_> = text
            .chars()
            .map(|c| if sensitive { c } else { c.to_ascii_lowercase() })
            .collect();
        let mut prefix = vec![0; needle.len()];
        for i in 1..needle.len() {
            let mut j = prefix[i - 1];
            while j > 0 && needle[j] != needle[i] {
                j = prefix[j - 1];
            }
            if needle[j] == needle[i] {
                j += 1;
            }
            prefix[i] = j;
        }
        Self {
            needle,
            prefix,
            units: text.encode_utf16().count(),
            matched: 0,
        }
    }

    fn push(&mut self, c: char) -> bool {
        while self.matched > 0 && self.needle[self.matched] != c {
            self.matched = self.prefix[self.matched - 1];
        }
        if self.needle[self.matched] == c {
            self.matched += 1;
        }
        self.matched == self.needle.len()
    }
}

#[derive(Default)]
struct Line {
    units: usize,
    col: Option<usize>,
    preview: Vec<u16>,
    trimmed: usize,
    regex_text: String,
}

impl Line {
    fn push(&mut self, c: char) {
        self.units += c.len_utf16();
        let space = whitespace(c);
        if self.preview.is_empty() && space {
            return;
        }
        if self.preview.len() < PREVIEW {
            let mut buf = [0; 2];
            self.preview.extend_from_slice(c.encode_utf16(&mut buf));
        }
        if !space {
            self.trimmed = self.preview.len().min(PREVIEW);
        }
    }

    fn finish(
        &mut self,
        number: u32,
        regex: Option<&regex_lite::Regex>,
        out: &mut Vec<u8>,
    ) -> usize {
        if let Some(re) = regex {
            self.col = re
                .find(&self.regex_text)
                .map(|m| self.regex_text[..m.start()].encode_utf16().count());
        }
        let hit = self.col.is_some();
        if let Some(col) = self.col {
            out.extend_from_slice(&number.to_le_bytes());
            out.extend_from_slice(&(col as u32).to_le_bytes());
            out.extend_from_slice(&(self.trimmed as u16).to_le_bytes());
            for unit in &self.preview[..self.trimmed] {
                out.extend_from_slice(&unit.to_le_bytes());
            }
        }
        self.preview.clear();
        self.regex_text.clear();
        self.trimmed = 0;
        self.units = 0;
        self.col = None;
        usize::from(hit)
    }
}

/// None requests Kotlin compatibility handling. Empty bytes means a completed search with no hits.
pub fn scan(
    file: impl Read,
    pattern: &str,
    sensitive: bool,
    is_regex: bool,
    limit: usize,
    token: i64,
) -> io::Result<Option<Vec<u8>>> {
    scan_lines(file, pattern, sensitive, is_regex, limit, token, u32::MAX)
}

pub fn scan_lines(
    mut file: impl Read,
    pattern: &str,
    sensitive: bool,
    is_regex: bool,
    limit: usize,
    token: i64,
    max_lines: u32,
) -> io::Result<Option<Vec<u8>>> {
    if pattern.is_empty()
        || pattern.len() > 4096
        || limit > 1024
        || (!sensitive && !name_match::simple_case(pattern))
    {
        return Ok(None);
    }
    let regex = if is_regex {
        if !name_match::compatible(pattern) {
            return Ok(None);
        }
        let Ok(re) = regex_lite::RegexBuilder::new(pattern)
            .case_insensitive(!sensitive)
            .nest_limit(48)
            .size_limit(512 * 1024)
            .build()
        else {
            return Ok(None);
        };
        Some(re)
    } else {
        None
    };
    let mut literal = Literal::new(pattern, sensitive);
    let mut line = Line::default();
    let mut number = 1;
    let mut hits = 0;
    let mut cr = false;
    let mut out = Vec::new();
    let mut buf = vec![0u8; BLOCK];
    let mut carry = 0;
    let mut total = 0;
    loop {
        if cancellation::is_cancelled(token) {
            return Err(io::ErrorKind::Interrupted.into());
        }
        let mut n = carry;
        while n < BLOCK {
            let got = file.read(&mut buf[n..])?;
            if got == 0 {
                break;
            }
            n += got;
        }
        if total == 0 && buf[..n.min(8000)].contains(&0) {
            return Ok(Some(Vec::new()));
        }
        total += n - carry;
        if total > MAX_BYTES {
            return Ok(Some(Vec::new()));
        }
        let text = match std::str::from_utf8(&buf[..n]) {
            Ok(s) => s,
            Err(e) if n == BLOCK && e.error_len().is_none() => {
                std::str::from_utf8(&buf[..e.valid_up_to()]).unwrap()
            }
            Err(_) => return Ok(None),
        };
        for c in text.chars() {
            if cr && c == '\n' {
                cr = false;
                continue;
            }
            cr = c == '\r';
            if cr || c == '\n' {
                hits += line.finish(number, regex.as_ref(), &mut out);
                if hits >= limit.max(1) || number >= max_lines {
                    return Ok(Some(out));
                }
                number += 1;
                literal.matched = 0;
                continue;
            }
            if !sensitive
                && !c.is_ascii()
                && (c.is_uppercase()
                    || c.is_lowercase()
                    || c.is_alphabetic() && !('\u{600}'..='\u{6ff}').contains(&c))
            {
                return Ok(None);
            }
            line.push(c);
            if is_regex {
                if line.regex_text.len() + c.len_utf8() > REGEX_LINE_LIMIT {
                    return Ok(None);
                }
                line.regex_text.push(c);
            } else if line.col.is_none()
                && literal.push(if sensitive { c } else { c.to_ascii_lowercase() })
            {
                line.col = Some(line.units - literal.units);
            }
        }
        if n < BLOCK {
            break;
        }
        let used = text.len();
        carry = n - used;
        buf.copy_within(used..n, 0);
    }
    if line.units > 0 {
        line.finish(number, regex.as_ref(), &mut out);
    }
    Ok(Some(out))
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn cancelled_read_never_yields_partial_hits() {
        let token = 90127;
        assert!(cancellation::begin(token));
        cancellation::cancel(token);
        let err = scan("abc".as_bytes(), "a", true, false, 1, token).unwrap_err();
        cancellation::finish(token);
        assert_eq!(err.kind(), io::ErrorKind::Interrupted);
    }

    #[test]
    fn boundary_overlap_and_column_units() {
        let text = format!("{}😀aaaba", "x".repeat(BLOCK - 1));
        let out = scan(text.as_bytes(), "aaba", true, false, 1, 0)
            .unwrap()
            .unwrap();
        assert_eq!(
            u32::from_le_bytes(out[4..8].try_into().unwrap()),
            (BLOCK + 2) as u32
        );
        assert_eq!(out.len(), 10 + 2 * PREVIEW);
        let text = format!("{}abab", "x".repeat(BLOCK - 2));
        let out = scan(text.as_bytes(), "abab", false, false, 1, 0)
            .unwrap()
            .unwrap();
        assert_eq!(
            u32::from_le_bytes(out[4..8].try_into().unwrap()),
            (BLOCK - 2) as u32
        );
    }

    #[test]
    fn binary_and_fallback_are_distinct() {
        let mut bytes = vec![b'a'; 8100];
        bytes[7999] = 0;
        assert_eq!(
            scan(&bytes[..], "a", true, false, 1, 0).unwrap(),
            Some(vec![])
        );
        assert_eq!(scan(&[0xff][..], "a", true, false, 1, 0).unwrap(), None);
        assert_eq!(scan(&b"abc"[..], "(?=a)", true, true, 1, 0).unwrap(), None);
    }
}
