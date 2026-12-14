//! Domain normalisation and hashing.
//!
//! Filter sets store 64-bit FNV-1a hashes of normalised domains instead of the
//! strings themselves. A million domains then cost 8 MB of memory instead of
//! 60+ MB, and lookups are a binary search. The hash function is part of the
//! bundle format and must never change without bumping the format version.

/// FNV-1a, 64-bit. Stable across platforms and releases.
pub fn hash(domain: &str) -> u64 {
    let mut h: u64 = 0xcbf2_9ce4_8422_2325;
    for b in domain.as_bytes() {
        h ^= u64::from(*b);
        h = h.wrapping_mul(0x0000_0100_0000_01b3);
    }
    h
}

/// Lower-cases, strips a trailing dot and a leading `*.` or `.`, and checks
/// that the result looks like a hostname. Returns `None` for anything that
/// can't be a DNS name we would filter (IP addresses, single labels, junk).
pub fn normalize(input: &str) -> Option<String> {
    let mut d = input.trim().trim_end_matches('.').to_ascii_lowercase();
    if let Some(rest) = d.strip_prefix("*.") {
        d = rest.to_string();
    }
    let d = d.trim_start_matches('.').to_string();
    if d.len() < 3 || d.len() > 253 || !d.contains('.') {
        return None;
    }
    if d.parse::<std::net::Ipv4Addr>().is_ok() {
        return None;
    }
    for label in d.split('.') {
        if label.is_empty() || label.len() > 63 {
            return None;
        }
        if !label
            .bytes()
            .all(|c| c.is_ascii_alphanumeric() || c == b'-' || c == b'_')
        {
            return None;
        }
    }
    Some(d)
}

/// Yields the domain itself and then each parent, most specific first,
/// stopping before the bare top-level label: `a.b.example.com`,
/// `b.example.com`, `example.com`.
pub fn suffixes(domain: &str) -> impl Iterator<Item = &str> {
    let mut rest = Some(domain);
    std::iter::from_fn(move || {
        let cur = rest?;
        rest = cur
            .find('.')
            .map(|i| &cur[i + 1..])
            .filter(|r| r.contains('.'));
        Some(cur)
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn normalises() {
        assert_eq!(
            normalize("Ads.Example.COM.").as_deref(),
            Some("ads.example.com")
        );
        assert_eq!(normalize("*.tracker.net").as_deref(), Some("tracker.net"));
        assert_eq!(normalize("localhost"), None);
        assert_eq!(normalize("1.2.3.4"), None);
        assert_eq!(normalize("bad domain.com"), None);
        assert_eq!(normalize("a..b.com"), None);
    }

    #[test]
    fn walks_suffixes() {
        let v: Vec<_> = suffixes("a.b.example.co.uk").collect();
        assert_eq!(
            v,
            [
                "a.b.example.co.uk",
                "b.example.co.uk",
                "example.co.uk",
                "co.uk"
            ]
        );
        let v: Vec<_> = suffixes("example.com").collect();
        assert_eq!(v, ["example.com"]);
    }

    #[test]
    fn hash_is_stable() {
        // Pinned: changing this breaks every published bundle.
        assert_eq!(hash("doubleclick.net"), 0xdc8c_04cd_1277_75cd);
        assert_ne!(hash("a.com"), hash("b.com"));
    }
}
