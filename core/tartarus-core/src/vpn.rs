//! What the Android VPN loop calls for each packet.
//!
//! 1. `inbound` on every packet read from the tun device. Either it's not a
//!    DNS query (ignore), the domain is blocked (write the reply straight
//!    back), or it needs forwarding upstream.
//! 2. `outbound` on the upstream answer. It checks every CNAME in the answer
//!    (uncloaking) and wraps the result in a reply packet for the tun device.

use crate::dns;
use crate::engine::{Engine, Verdict};
use crate::packet::{build_reply, parse_udp};

#[derive(Debug, PartialEq, Eq)]
pub enum Inbound {
    Ignore,
    Blocked {
        name: String,
        verdict: Verdict,
        dns: Vec<u8>,
        reply: Vec<u8>,
    },
    Forward {
        name: String,
        dns: Vec<u8>,
    },
}

#[derive(Debug, PartialEq, Eq)]
pub struct Outbound {
    /// The CNAME target that got the lookup blocked, if any.
    pub cloaked_by: Option<String>,
    pub packet: Vec<u8>,
}

pub fn inbound(engine: &Engine, pkt: &[u8]) -> Inbound {
    let Some(udp) = parse_udp(pkt) else {
        return Inbound::Ignore;
    };
    if udp.dst_port != 53 || !dns::is_query(udp.payload) {
        return Inbound::Ignore;
    }
    let Some(q) = dns::question(udp.payload) else {
        return Inbound::Ignore;
    };
    let verdict = engine.check(&q.name);
    if verdict.is_blocked() {
        if let Some(answer) = dns::blocked_response(udp.payload) {
            return Inbound::Blocked {
                name: q.name,
                verdict,
                dns: udp.payload.to_vec(),
                reply: build_reply(&udp, &answer),
            };
        }
    }
    Inbound::Forward {
        name: q.name,
        dns: udp.payload.to_vec(),
    }
}

/// Wraps an answer for `query_pkt` without any checks (used when the user
/// allowed a blocked domain for one app and we forwarded it anyway).
pub fn wrap(query_pkt: &[u8], answer: &[u8]) -> Option<Vec<u8>> {
    let udp = parse_udp(query_pkt)?;
    Some(build_reply(&udp, answer))
}

/// Builds the blocked reply for `query_pkt` regardless of the engine.
pub fn blocked_reply(query_pkt: &[u8]) -> Option<Vec<u8>> {
    let udp = parse_udp(query_pkt)?;
    Some(build_reply(&udp, &dns::blocked_response(udp.payload)?))
}

pub fn outbound(engine: &Engine, query_pkt: &[u8], upstream: &[u8]) -> Option<Outbound> {
    let udp = parse_udp(query_pkt)?;
    // Reject answers that don't belong to this query.
    if upstream.len() < 12 || upstream[0..2] != *udp.payload.get(0..2)? {
        return None;
    }
    for name in dns::answer_names(upstream) {
        if engine.check(&name).is_blocked() {
            let answer = dns::blocked_response(udp.payload)?;
            return Some(Outbound {
                cloaked_by: Some(name),
                packet: build_reply(&udp, &answer),
            });
        }
    }
    Some(Outbound {
        cloaked_by: None,
        packet: build_reply(&udp, upstream),
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::bundle::Bundle;
    use crate::dns::tests::{cname_response, query};
    use crate::domain::hash;
    use crate::packet::tests::ipv4_udp;

    fn engine() -> Engine {
        let mut b = vec![hash("ads.example.com"), hash("adco.net")];
        b.sort_unstable();
        Engine::new(Bundle {
            balanced: b,
            ..Default::default()
        })
    }

    fn pkt(name: &str) -> Vec<u8> {
        ipv4_udp(
            [10, 0, 0, 2],
            [10, 111, 222, 1],
            40000,
            53,
            &query(name, dns::TYPE_A),
        )
    }

    #[test]
    fn blocks_and_forwards() {
        let e = engine();
        match inbound(&e, &pkt("ads.example.com")) {
            Inbound::Blocked { name, reply, .. } => {
                assert_eq!(name, "ads.example.com");
                let r = parse_udp(&reply).unwrap();
                assert_eq!(r.src_port, 53);
                assert_eq!(&r.payload[r.payload.len() - 4..], &[0, 0, 0, 0]);
            }
            other => panic!("expected block, got {other:?}"),
        }
        assert!(matches!(
            inbound(&e, &pkt("news.site")),
            Inbound::Forward { .. }
        ));
        assert_eq!(inbound(&e, &[1, 2, 3]), Inbound::Ignore);
    }

    #[test]
    fn uncloaks_cnames() {
        let e = engine();
        let q = pkt("metrics.site.com");
        let resp = cname_response("metrics.site.com", "collector.adco.net");
        let out = outbound(&e, &q, &resp).unwrap();
        assert_eq!(out.cloaked_by.as_deref(), Some("collector.adco.net"));

        let clean = cname_response("www.site.com", "cdn.fastly.net");
        let out = outbound(&e, &pkt("www.site.com"), &clean).unwrap();
        assert_eq!(out.cloaked_by, None);
        assert_eq!(parse_udp(&out.packet).unwrap().payload, clean.as_slice());

        // Mismatched transaction ID is dropped.
        let mut wrong = clean.clone();
        wrong[0] ^= 0xFF;
        assert!(outbound(&e, &pkt("www.site.com"), &wrong).is_none());
    }
}
