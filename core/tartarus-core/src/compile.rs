//! Compiles filter list text into a bundle, with the safety checks from the
//! spec's breakage-protection section:
//!
//! - Every allow rule from a third-party list is logged in the report.
//! - Allow rules that touch a never-allow (core ad/tracker) domain are dropped,
//!   so no list can sneak a paid exception in.
//! - Any block rule that would break a must-resolve domain (banking, maps,
//!   app stores...) is held back and listed; the rest of the bundle ships.

use std::collections::{BTreeMap, BTreeSet};

use crate::bundle::Bundle;
use crate::domain::{hash, normalize, suffixes};
#[cfg(test)]
use crate::engine::{Engine, Preset, Verdict};
use crate::rules::{parse_line, Rule};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Tier {
    Balanced,
    Strict,
}

pub struct Source<'a> {
    pub name: &'a str,
    pub tier: Tier,
    pub text: &'a str,
}

#[derive(Debug, Default)]
pub struct Report {
    pub per_source: BTreeMap<String, (usize, usize)>,
    pub third_party_allows: Vec<(String, String)>,
    pub rejected_allows: Vec<(String, String)>,
    pub held_back: Vec<(String, String)>,
    pub errors: Vec<String>,
}

impl Report {
    pub fn render(&self, bundle: &Bundle) -> String {
        let mut s = String::new();
        s.push_str("# Tartarus filter bundle report\n\n");
        s.push_str(&format!(
            "Balanced: {} domains, Strict extra: {}, allow: {}, never-allow: {}\n\n",
            bundle.balanced.len(),
            bundle.strict.len(),
            bundle.allow.len(),
            bundle.never_allow.len()
        ));
        s.push_str("## Sources (block rules, allow rules)\n\n");
        for (name, (b, a)) in &self.per_source {
            s.push_str(&format!("- {name}: {b}, {a}\n"));
        }
        let section = |s: &mut String, title: &str, rows: &[(String, String)]| {
            s.push_str(&format!("\n## {title} ({})\n\n", rows.len()));
            for (a, b) in rows {
                s.push_str(&format!("- {a} ({b})\n"));
            }
        };
        section(
            &mut s,
            "Held back: would break a must-resolve domain",
            &self.held_back,
        );
        section(
            &mut s,
            "Rejected allow rules: touch a never-allow domain",
            &self.rejected_allows,
        );
        section(
            &mut s,
            "Allow rules from third-party lists",
            &self.third_party_allows,
        );
        if !self.errors.is_empty() {
            s.push_str("\n## Errors\n\n");
            for e in &self.errors {
                s.push_str(&format!("- {e}\n"));
            }
        }
        s
    }
}

fn domains(text: &str) -> BTreeSet<String> {
    text.lines()
        .map(|l| l.split('#').next().unwrap_or("").trim())
        .filter_map(normalize)
        .collect()
}

fn touches(domain: &str, guarded: &BTreeSet<String>) -> bool {
    // The allow domain is a guarded domain, sits under one, or sits above one.
    suffixes(domain).any(|s| guarded.contains(s))
        || guarded.iter().any(|g| g.ends_with(&format!(".{domain}")))
}

pub fn compile(
    sources: &[Source<'_>],
    unbreak: &str,
    never_allow: &str,
    must_resolve: &str,
    created: u64,
) -> (Bundle, Report) {
    let mut report = Report::default();
    let never: BTreeSet<String> = domains(never_allow);
    let mut balanced: BTreeSet<String> = BTreeSet::new();
    let mut strict: BTreeSet<String> = BTreeSet::new();
    let mut allow: BTreeSet<String> = BTreeSet::new();

    for src in sources {
        let (mut nb, mut na) = (0, 0);
        for line in src.text.lines() {
            match parse_line(line) {
                Some(Rule::Block(d)) => {
                    nb += 1;
                    match src.tier {
                        Tier::Balanced => balanced.insert(d),
                        Tier::Strict => strict.insert(d),
                    };
                }
                Some(Rule::Allow(d)) => {
                    na += 1;
                    if touches(&d, &never) {
                        report.rejected_allows.push((d, src.name.to_string()));
                    } else {
                        report
                            .third_party_allows
                            .push((d.clone(), src.name.to_string()));
                        allow.insert(d);
                    }
                }
                None => {}
            }
        }
        report.per_source.insert(src.name.to_string(), (nb, na));
    }

    for d in domains(unbreak) {
        if touches(&d, &never) {
            report.errors.push(format!(
                "unbreak.txt allows {d}, which touches a never-allow domain"
            ));
        } else {
            allow.insert(d);
        }
    }

    // Never-allow domains are always blocked; no need to repeat them.
    strict.retain(|d| !balanced.contains(d));

    let to_vec = |set: &BTreeSet<String>| -> Vec<u64> {
        let mut v: Vec<u64> = set.iter().map(|d| hash(d)).collect();
        v.sort_unstable();
        v.dedup();
        v
    };

    // Breakage check against the strictest preset.
    for site in domains(must_resolve) {
        for s in suffixes(&site) {
            if never.contains(s) {
                report.errors.push(format!(
                    "must-resolve domain {site} is under never-allow domain {s}"
                ));
            }
        }
        // Same precedence as Engine::check in Strict: most specific hit wins.
        let blocked = suffixes(&site)
            .find(|s| allow.contains(*s) || balanced.contains(*s) || strict.contains(*s))
            .is_some_and(|s| !allow.contains(s));
        if blocked {
            for s in suffixes(&site) {
                if balanced.remove(s) || strict.remove(s) {
                    report
                        .held_back
                        .push((s.to_string(), format!("breaks {site}")));
                }
            }
        }
    }

    let bundle = Bundle {
        created,
        balanced: to_vec(&balanced),
        strict: to_vec(&strict),
        allow: to_vec(&allow),
        never_allow: to_vec(&never),
    };
    (bundle, report)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn compiles_with_guards() {
        let list = "||ads.example.com^\n||bank-cdn.net^\n@@||doubleclick.net^\n@@||ok-cdn.com^\n0.0.0.0 tracker.io\n";
        let strict = "||widget.social^\n||ads.example.com^\n";
        let sources = [
            Source {
                name: "list",
                tier: Tier::Balanced,
                text: list,
            },
            Source {
                name: "strict",
                tier: Tier::Strict,
                text: strict,
            },
        ];
        let (bundle, report) = compile(
            &sources,
            "login.mybank.com\n",
            "doubleclick.net\n",
            "app.bank-cdn.net\n",
            42,
        );
        assert!(report.errors.is_empty(), "{:?}", report.errors);
        assert_eq!(
            report.rejected_allows,
            vec![("doubleclick.net".into(), "list".into())]
        );
        assert_eq!(
            report.held_back,
            vec![("bank-cdn.net".into(), "breaks app.bank-cdn.net".into())]
        );
        // ads.example.com dedup'd out of strict.
        assert_eq!(bundle.strict.len(), 1);

        let mut e = Engine::new(bundle);
        assert_eq!(e.check("ads.example.com"), Verdict::Blocked);
        assert_eq!(e.check("app.bank-cdn.net"), Verdict::Pass);
        assert_eq!(e.check("x.doubleclick.net"), Verdict::BlockedCore);
        assert_eq!(e.check("login.mybank.com"), Verdict::Allowed);
        assert_eq!(e.check("widget.social"), Verdict::Pass);
        e.preset = Preset::Strict;
        assert_eq!(e.check("widget.social"), Verdict::Blocked);
    }

    #[test]
    fn unbreak_cannot_touch_core_domains() {
        let (_, report) = compile(
            &[],
            "googleadservices.com\n",
            "googleadservices.com\n",
            "",
            0,
        );
        assert_eq!(report.errors.len(), 1);
    }
}
