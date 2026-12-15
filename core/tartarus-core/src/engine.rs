//! Decides whether a domain is blocked.
//!
//! Order of precedence, highest first:
//! 1. The user's own allow rules (their choice always wins).
//! 2. The user's own block rules.
//! 3. Never-allow: core ad and tracker domains. List allow rules can't touch these.
//! 4. List rules: the most specific match wins, and an allow rule wins a tie.
//!    So `@@||cdn.shop.com^` beats `||shop.com^`, but `||ads.cdn.shop.com^`
//!    still beats `@@||cdn.shop.com^`.

use std::collections::HashSet;

use crate::bundle::Bundle;
use crate::domain::{hash, normalize, suffixes};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Verdict {
    /// No rule matched.
    Pass,
    /// An allow rule matched and won.
    Allowed,
    /// Blocked by a filter list.
    Blocked,
    /// Blocked by a core ad/tracker rule that no list can unblock.
    BlockedCore,
    /// Blocked by the user's own rule.
    BlockedUser,
}

impl Verdict {
    pub fn is_blocked(self) -> bool {
        matches!(self, Self::Blocked | Self::BlockedCore | Self::BlockedUser)
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum Preset {
    #[default]
    Balanced,
    Strict,
}

#[derive(Debug, Default)]
pub struct Engine {
    bundle: Bundle,
    pub preset: Preset,
    user_allow: HashSet<u64>,
    user_block: HashSet<u64>,
}

fn contains(set: &[u64], h: u64) -> bool {
    set.binary_search(&h).is_ok()
}

impl Engine {
    pub fn new(bundle: Bundle) -> Self {
        Self {
            bundle,
            ..Default::default()
        }
    }

    pub fn bundle(&self) -> &Bundle {
        &self.bundle
    }

    pub fn replace_bundle(&mut self, bundle: Bundle) {
        self.bundle = bundle;
    }

    /// Replaces the user's rules. Each list is newline-separated domains.
    pub fn set_user_rules(&mut self, allow: &str, block: &str) {
        let parse = |s: &str| -> HashSet<u64> {
            s.lines().filter_map(normalize).map(|d| hash(&d)).collect()
        };
        self.user_allow = parse(allow);
        self.user_block = parse(block);
    }

    pub fn check(&self, domain: &str) -> Verdict {
        let Some(domain) = normalize(domain) else {
            return Verdict::Pass;
        };
        let hashes: Vec<u64> = suffixes(&domain).map(hash).collect();

        if hashes.iter().any(|h| self.user_allow.contains(h)) {
            return Verdict::Allowed;
        }
        if hashes.iter().any(|h| self.user_block.contains(h)) {
            return Verdict::BlockedUser;
        }
        if hashes
            .iter()
            .any(|h| contains(&self.bundle.never_allow, *h))
        {
            return Verdict::BlockedCore;
        }

        let strict = self.preset == Preset::Strict;
        // `hashes` runs most specific first, so the first hit decides.
        for h in &hashes {
            if contains(&self.bundle.allow, *h) {
                return Verdict::Allowed;
            }
            if contains(&self.bundle.balanced, *h) || (strict && contains(&self.bundle.strict, *h))
            {
                return Verdict::Blocked;
            }
        }
        Verdict::Pass
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn set(domains: &[&str]) -> Vec<u64> {
        let mut v: Vec<u64> = domains.iter().map(|d| hash(d)).collect();
        v.sort_unstable();
        v
    }

    fn engine() -> Engine {
        Engine::new(Bundle {
            created: 0,
            balanced: set(&["shop.com", "ads.example.com", "tracker.net"]),
            strict: set(&["social-widget.com"]),
            allow: set(&["cdn.shop.com", "tracker.net"]),
            never_allow: set(&["doubleclick.net"]),
        })
    }

    #[test]
    fn specificity() {
        let e = engine();
        assert_eq!(e.check("shop.com"), Verdict::Blocked);
        assert_eq!(e.check("www.shop.com"), Verdict::Blocked);
        assert_eq!(e.check("cdn.shop.com"), Verdict::Allowed);
        assert_eq!(e.check("img.cdn.shop.com"), Verdict::Allowed);
        assert_eq!(e.check("x.ads.example.com"), Verdict::Blocked);
        assert_eq!(e.check("example.com"), Verdict::Pass);
        // Allow wins a tie at the same level.
        assert_eq!(e.check("tracker.net"), Verdict::Allowed);
    }

    #[test]
    fn presets() {
        let mut e = engine();
        assert_eq!(e.check("social-widget.com"), Verdict::Pass);
        e.preset = Preset::Strict;
        assert_eq!(e.check("social-widget.com"), Verdict::Blocked);
    }

    #[test]
    fn never_allow_and_user_rules() {
        let mut e = engine();
        assert_eq!(e.check("ad.doubleclick.net"), Verdict::BlockedCore);
        e.set_user_rules("ad.doubleclick.net\n", "example.com\n");
        assert_eq!(e.check("ad.doubleclick.net"), Verdict::Allowed);
        assert_eq!(e.check("www.example.com"), Verdict::BlockedUser);
        assert!(e.check("www.example.com").is_blocked());
    }
}
