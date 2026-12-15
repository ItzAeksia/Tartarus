//! Tartarus core: the shared filtering engine used by every Tartarus app.
//!
//! Phase 0 covers DNS-level blocking (L1), domain-level request blocking
//! (L2), CNAME uncloaking, signed filter bundles and link cleaning.

pub mod bundle;
pub mod cleaner;
pub mod compile;
pub mod dns;
pub mod domain;
pub mod engine;
pub mod packet;
pub mod rules;
pub mod vpn;

pub use bundle::Bundle;
pub use engine::{Engine, Preset, Verdict};
