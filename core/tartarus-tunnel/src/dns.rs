//! DNS filtering: decide, forward, check the answer for cloaked trackers, log.

use std::net::SocketAddr;
use std::os::fd::AsRawFd;
use std::sync::Arc;
use std::time::Duration;

use tartarus_core::{dns, packet, Verdict};
use tokio::net::UdpSocket;
use tokio::time::timeout;

use crate::{is_our_dns, wg, Control, Lookup, Platform};

const UPSTREAM_TIMEOUT: Duration = Duration::from_secs(4);

/// Where allowed lookups get answered.
pub enum Resolver {
    /// The user's chosen resolver, reached directly through a protected socket.
    Direct,
    /// Through the user's WireGuard VPN, so lookups don't leak outside it.
    Wg(Arc<wg::WgDns>),
}

impl Resolver {
    pub async fn resolve(
        &self,
        ctl: &Control,
        platform: &dyn Platform,
        query: &[u8],
    ) -> Option<Vec<u8>> {
        match self {
            Resolver::Direct => {
                for server in ctl.upstreams() {
                    if let Some(a) = query_udp(platform, server, query).await {
                        return Some(a);
                    }
                }
                None
            }
            Resolver::Wg(w) => w.query(query).await,
        }
    }
}

/// One query to one server through a socket that bypasses the VPN.
pub async fn query_udp(
    platform: &dyn Platform,
    server: SocketAddr,
    query: &[u8],
) -> Option<Vec<u8>> {
    let bind: SocketAddr = if server.is_ipv4() {
        ([0, 0, 0, 0], 0).into()
    } else {
        ([0u16; 8], 0).into()
    };
    let std = std::net::UdpSocket::bind(bind).ok()?;
    if !platform.protect(std.as_raw_fd()) {
        return None;
    }
    std.set_nonblocking(true).ok()?;
    let sock = UdpSocket::from_std(std).ok()?;
    sock.connect(server).await.ok()?;
    sock.send(query).await.ok()?;
    let mut buf = vec![0u8; 4096];
    loop {
        let n = timeout(UPSTREAM_TIMEOUT, sock.recv(&mut buf))
            .await
            .ok()?
            .ok()?;
        if n >= 12 && query.len() >= 2 && buf[..2] == query[..2] {
            buf.truncate(n);
            return Some(buf);
        }
    }
}

/// Filters one DNS query from the app at `src` and returns the answer to send back.
pub async fn answer(
    ctl: &Control,
    platform: &dyn Platform,
    resolver: &Resolver,
    query: &[u8],
    src: SocketAddr,
    dst: SocketAddr,
) -> Option<Vec<u8>> {
    if !dns::is_query(query) {
        return None;
    }
    let q = dns::question(query)?;
    let captive = ctl.captive.load(std::sync::atomic::Ordering::Relaxed);
    let verdict = if captive {
        Verdict::Pass
    } else {
        ctl.engine.read().ok()?.check(&q.name)
    };

    if verdict.is_blocked() {
        let uid = platform.owner_uid(false, src, dst);
        if platform.allow_blocked(uid, &q.name) {
            let a = resolver.resolve(ctl, platform, query).await?;
            platform.on_lookup(&Lookup {
                name: q.name,
                verdict,
                uid,
                cloaked_by: None,
                app_exception: true,
            });
            return Some(a);
        }
        platform.on_lookup(&Lookup {
            name: q.name,
            verdict,
            uid,
            cloaked_by: None,
            app_exception: false,
        });
        return dns::blocked_response(query);
    }

    let a = resolver.resolve(ctl, platform, query).await?;
    // Names the user or a list explicitly allowed aren't re-checked.
    if !captive && verdict != Verdict::Allowed {
        let cloaked = {
            let engine = ctl.engine.read().ok()?;
            dns::answer_names(&a)
                .into_iter()
                .find(|n| engine.check(n).is_blocked())
        };
        if let Some(target) = cloaked {
            let uid = platform.owner_uid(false, src, dst);
            if !platform.allow_blocked(uid, &target) {
                platform.on_lookup(&Lookup {
                    name: q.name,
                    verdict: Verdict::Blocked,
                    uid,
                    cloaked_by: Some(target),
                    app_exception: false,
                });
                return dns::blocked_response(query);
            }
        }
    }
    platform.on_lookup(&Lookup {
        name: q.name,
        verdict,
        uid: None,
        cloaked_by: None,
        app_exception: false,
    });
    Some(a)
}

/// If `pkt` is a UDP query to our DNS server, answers it and returns the
/// reply packet. Returns None for anything else.
pub fn is_dns_packet(pkt: &[u8]) -> bool {
    packet::parse_udp(pkt)
        .and_then(|u| packet::endpoints(&u))
        .is_some_and(|(_, dst)| is_our_dns(dst))
}

pub async fn handle_packet(
    ctl: &Control,
    platform: &dyn Platform,
    resolver: &Resolver,
    pkt: &[u8],
) -> Option<Vec<u8>> {
    let udp = packet::parse_udp(pkt)?;
    let (src, dst) = packet::endpoints(&udp)?;
    if !is_our_dns(dst) {
        return None;
    }
    let reply = answer(ctl, platform, resolver, udp.payload, src, dst).await?;
    Some(packet::build_reply(&udp, &reply))
}
