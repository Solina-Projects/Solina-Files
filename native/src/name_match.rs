//! Fast path for the subset shared by Kotlin Regex and regex-lite.
//! None means Kotlin must decide, never that a name failed to match.
use regex_lite::{Regex, RegexBuilder};

pub struct NameMatch {
    engine: Engine,
    sensitive: bool,
}

enum Engine {
    Pattern(Regex),
    Suffix(String),
    Literal(String),
}

// Arabic-script letters have no case. Other Unicode case mappings must
// stay on the JVM because regex-lite only folds ASCII.
fn simple_case(s: &str) -> bool {
    s.chars()
        .all(|c| c.is_ascii() || ('\u{0600}'..='\u{06ff}').contains(&c))
}

fn compatible(pattern: &str) -> bool {
    // Includes JVM flags, lookaround, possessive quantifiers and class set operations.
    if ["(?", "++", "*+", "?+", "}+", "&&", "--", "~~", "[:"]
        .iter()
        .any(|s| pattern.contains(s))
    {
        return false;
    }
    let mut class = false;
    let mut chars = pattern.chars();
    while let Some(c) = chars.next() {
        match c {
            '\\' => match chars.next() {
                Some(x) if ".^$|?*+()[]{}\\".contains(x) => {}
                _ => return false,
            },
            '[' if class => return false,
            '[' => class = true,
            ']' => class = false,
            _ => {}
        }
    }
    !class
}

impl NameMatch {
    pub fn compile(pattern: &str, mode: i64, sensitive: bool) -> Option<Self> {
        if pattern.is_empty() || pattern.len() > 4096 || (!sensitive && !simple_case(pattern)) {
            return None;
        }
        let source = match mode {
            1 => {
                return Some(Self {
                    engine: Engine::Literal(pattern.to_owned()),
                    sensitive,
                })
            }
            2 => {
                if let Some(suffix) = pattern
                    .strip_prefix('*')
                    .filter(|s| !s.contains(['*', '?']))
                {
                    return Some(Self {
                        engine: Engine::Suffix(suffix.to_owned()),
                        sensitive,
                    });
                }
                let mut source = String::from("^");
                for c in pattern.chars() {
                    match c {
                        '*' => source.push_str(".*"),
                        '?' => source.push('.'),
                        _ => {
                            if ".^$|?*+()[]{}\\".contains(c) {
                                source.push('\\');
                            }
                            source.push(c);
                        }
                    }
                }
                source.push('$');
                source
            }
            3 if compatible(pattern) => pattern.to_owned(),
            _ => return None,
        };
        let regex = RegexBuilder::new(&source)
            .case_insensitive(!sensitive)
            .nest_limit(48)
            .size_limit(512 * 1024)
            .build()
            .ok()?;
        Some(Self {
            engine: Engine::Pattern(regex),
            sensitive,
        })
    }

    pub fn matches(&self, name: &str) -> Option<bool> {
        if (!self.sensitive && !simple_case(name))
            || name.contains(['\n', '\r', '\u{0085}', '\u{2028}', '\u{2029}'])
        {
            return None;
        }
        Some(match &self.engine {
            Engine::Pattern(regex) => regex.is_match(name),
            Engine::Suffix(s) if self.sensitive => name.ends_with(s),
            Engine::Suffix(s) => {
                name.len() >= s.len()
                    && name.as_bytes()[name.len() - s.len()..].eq_ignore_ascii_case(s.as_bytes())
            }
            Engine::Literal(s) if self.sensitive => name.contains(s),
            Engine::Literal(s) => name
                .as_bytes()
                .windows(s.len())
                .any(|w| w.eq_ignore_ascii_case(s.as_bytes())),
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn plain_glob_and_regex_are_distinct() {
        let plain = NameMatch::compile("a.b", 1, false).unwrap();
        assert_eq!(plain.matches("file-A.B.txt"), Some(true));
        assert_eq!(plain.matches("axb"), Some(false));
        let glob = NameMatch::compile("س?ام*.txt", 2, false).unwrap();
        assert_eq!(glob.matches("سلام۱.TXT"), Some(true));
        assert_eq!(glob.matches("سلام.txt.bak"), Some(false));
        let regex = NameMatch::compile(r"^file-[0-9]+\.txt$", 3, true).unwrap();
        assert_eq!(regex.matches("file-23.txt"), Some(true));
        assert_eq!(regex.matches("FILE-23.txt"), Some(false));
    }
    #[test]
    fn ambiguous_patterns_and_names_defer_to_kotlin() {
        for p in [r"(a)\1", "(?=x)", "[a-z&&[b]]", "a++a", r"\w+", "["] {
            assert!(NameMatch::compile(p, 3, false).is_none());
        }
        let m = NameMatch::compile("*.txt", 2, false).unwrap();
        assert_eq!(m.matches("İ.txt"), None);
        assert_eq!(m.matches("a\rb.txt"), None);
    }
}
