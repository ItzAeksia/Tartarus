//! Parses filter list lines into domain-level rules.
//!
//! Accepts adblock syntax (`||domain^`, `@@||domain^`), hosts files
//! (`0.0.0.0 domain`), wildcard lists (`*.domain`) and plain domain lists.
//! Anything that can't be applied safely at DNS level is skipped: path rules,
//! cosmetic rules, and rules limited to certain sites (`$domain=`), because
//! blocking those domains everywhere would break pages the rule never meant
//! to touch. Those rules come back in Phase 1, when the browser layer sees
//! full URLs.

use crate::domain::normalize;

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Rule {
    Block(String),
    Allow(String),
}

/// Adblock options that don't narrow where a rule applies, so the rule is
/// still safe to enforce for every lookup of that domain.
const SAFE_OPTIONS: &[&str] = &[
    "important",
    "third-party",
    "3p",
    "all",
    "doc",
    "document",
    "popup",
    "script",
    "image",
    "xhr",
    "xmlhttprequest",
    "subdocument",
    "frame",
    "media",
    "other",
    "ping",
    "websocket",
    "font",
    "stylesheet",
    "css",
    "object",
];

pub fn parse_line(line: &str) -> Option<Rule> {
    let line = line.trim();
    if line.is_empty()
        || line.starts_with('!')
        || line.starts_with('#')
        || line.starts_with('[')
        || line.contains("##")
        || line.contains("#@#")
        || line.contains("#?#")
        || line.contains("#$#")
        || line.contains("#%#")
    {
        return None;
    }

    if let Some(rest) = line.strip_prefix("@@") {
        return parse_adblock(rest).map(Rule::Allow);
    }
    if line.starts_with("||") {
        return parse_adblock(line).map(Rule::Block);
    }

    // Hosts file: "0.0.0.0 domain" or "127.0.0.1 domain # comment".
    let no_comment = line.split('#').next().unwrap_or("").trim();
    let mut parts = no_comment.split_whitespace();
    let first = parts.next()?;
    if let Some(second) = parts.next() {
        if matches!(first, "0.0.0.0" | "127.0.0.1" | "::" | "::1" | "0") {
            if matches!(
                second,
                "localhost" | "localhost.localdomain" | "local" | "broadcasthost" | "0.0.0.0"
            ) {
                return None;
            }
            return normalize(second).map(Rule::Block);
        }
        return None;
    }

    // Plain or wildcard domain list.
    if first.contains('/') || first.contains('$') || first.contains('^') {
        return None;
    }
    normalize(first).map(Rule::Block)
}

fn parse_adblock(rule: &str) -> Option<String> {
    let body = rule.strip_prefix("||")?;
    let (pattern, options) = match body.split_once('$') {
        Some((p, o)) => (p, Some(o)),
        None => (body, None),
    };
    if let Some(opts) = options {
        for opt in opts.split(',') {
            let opt = opt.trim().trim_start_matches('~');
            if !SAFE_OPTIONS.contains(&opt) {
                return None;
            }
        }
    }
    // Pattern must be exactly a domain followed by `^` (or nothing).
    let domain = pattern.strip_suffix('^').unwrap_or(pattern);
    let domain = domain.strip_suffix('|').unwrap_or(domain);
    if domain.contains(['/', '*', '^', '|', ':', '?', '=']) {
        return None;
    }
    normalize(domain)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn b(s: &str) -> Option<Rule> {
        Some(Rule::Block(s.into()))
    }

    #[test]
    fn adblock_syntax() {
        assert_eq!(parse_line("||ads.example.com^"), b("ads.example.com"));
        assert_eq!(
            parse_line("||ads.example.com^$third-party"),
            b("ads.example.com")
        );
        assert_eq!(
            parse_line("||ads.example.com^$important,3p"),
            b("ads.example.com")
        );
        assert_eq!(
            parse_line("@@||cdn.example.com^"),
            Some(Rule::Allow("cdn.example.com".into()))
        );
        // Site-specific or path rules aren't DNS-safe.
        assert_eq!(parse_line("||ads.example.com^$domain=foo.com"), None);
        assert_eq!(parse_line("||example.com/ads/*"), None);
        assert_eq!(parse_line("example.com##.ad-banner"), None);
        assert_eq!(parse_line("! comment"), None);
        assert_eq!(parse_line("[Adblock Plus 2.0]"), None);
    }

    #[test]
    fn hosts_and_plain() {
        assert_eq!(parse_line("0.0.0.0 tracker.net"), b("tracker.net"));
        assert_eq!(parse_line("127.0.0.1 tracker.net # note"), b("tracker.net"));
        assert_eq!(parse_line("127.0.0.1 localhost"), None);
        assert_eq!(parse_line("tracker.net"), b("tracker.net"));
        assert_eq!(parse_line("*.tracker.net"), b("tracker.net"));
        assert_eq!(parse_line("# comment"), None);
        assert_eq!(parse_line("192.168.1.1 router.lan"), None);
    }
}
