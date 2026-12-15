//! The packet engine behind the Tartarus VPN on Android.
//!
//! Three modes, picked by the app when the tunnel starts:
//!
//! - **Dns**: only our virtual DNS server is routed into the tunnel. Lookups
//!   are filtered and forwarded; everything else goes straight to the network.
//! - **Direct**: everything is routed into the tunnel so the per-app firewall
//!   can cut apps off Wi-Fi or mobile data. Allowed connections are re-made
//!   from protected sockets by a userspace TCP/IP stack.
//! - **WireGuard**: everything is filtered, then sent on through the user's
//!   own WireGuard VPN (any provider that gives out a WireGuard config), so
//!   Tartarus and their VPN work at the same time.

use std::collections::HashMap;
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr};
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicU8, Ordering};
use std::sync::{Arc, RwLock};

use tartarus_core::Engine;

pub mod device;
pub mod direct;
pub mod dns;
pub mod flow;
pub mod wg;

pub use wg::WgConfig;

/// Our virtual DNS server addresses (the VPN hands these to Android).
pub const DNS_V4: Ipv4Addr = Ipv4Addr::new(10, 111, 222, 53);
pub const DNS_V6: Ipv6Addr = Ipv6Addr::new(0xfd00, 0x7a7a, 0x7a7a, 0, 0, 0, 0, 0x53);

pub fn is_our_dns(addr: SocketAddr) -> bool {
    addr.port() == 53
        && match addr.ip() {
            IpAddr::V4(a) => a == DNS_V4,
            IpAddr::V6(a) => a == DNS_V6,
        }
}

/// Calls back into the app for things only Android can do.
pub trait Platform: Send + Sync + 'static {
    /// Excludes a socket from the VPN so our own traffic doesn't loop.
    fn protect(&self, fd: i32) -> bool;
    /// Which app (Linux uid) owns a connection. None if unknown.
    fn owner_uid(&self, tcp: bool, src: SocketAddr, dst: SocketAddr) -> Option<u32>;
    /// Whether the user allowed this blocked domain for this app.
    fn allow_blocked(&self, uid: Option<u32>, domain: &str) -> bool;
    /// Reports a lookup for stats and the activity log.
    fn on_lookup(&self, lookup: &Lookup);
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Lookup {
    pub name: String,
    pub verdict: tartarus_core::Verdict,
    pub uid: Option<u32>,
    pub cloaked_by: Option<String>,
    pub app_exception: bool,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum Network {
    Unknown = 0,
    Wifi = 1,
    Mobile = 2,
}

/// Per-app network blocking. Flags: 1 = block on Wi-Fi, 2 = block on mobile data.
#[derive(Debug, Default, Clone)]
pub struct Firewall {
    rules: HashMap<u32, u8>,
}

pub const BLOCK_WIFI: u8 = 1;
pub const BLOCK_MOBILE: u8 = 2;

impl Firewall {
    pub fn new(rules: HashMap<u32, u8>) -> Self {
        Self { rules }
    }

    pub fn is_empty(&self) -> bool {
        self.rules.values().all(|f| *f == 0)
    }

    fn flag(net: Network) -> u8 {
        match net {
            Network::Wifi => BLOCK_WIFI,
            Network::Mobile => BLOCK_MOBILE,
            // Unknown network: only block apps cut off from both.
            Network::Unknown => BLOCK_WIFI | BLOCK_MOBILE,
        }
    }

    /// True if any app is blocked on this network, so uid lookups are needed.
    pub fn active_on(&self, net: Network) -> bool {
        let f = Self::flag(net);
        self.rules.values().any(|r| r & f == f)
    }

    pub fn blocks(&self, uid: u32, net: Network) -> bool {
        let f = Self::flag(net);
        self.rules.get(&uid).is_some_and(|r| r & f == f)
    }
}

/// State shared between the app and the running tunnel.
pub struct Control {
    pub engine: Arc<RwLock<Engine>>,
    pub upstreams: RwLock<Vec<SocketAddr>>,
    pub firewall: RwLock<Firewall>,
    network: AtomicU8,
    /// Set while the real network is behind a login page: filtering pauses.
    pub captive: AtomicBool,
    /// Bumped when the underlying network changes (WireGuard rebinds).
    pub network_epoch: AtomicU64,
    pub stopped: AtomicBool,
}

impl Control {
    pub fn new(engine: Arc<RwLock<Engine>>, upstreams: Vec<SocketAddr>) -> Self {
        Self {
            engine,
            upstreams: RwLock::new(upstreams),
            firewall: RwLock::new(Firewall::default()),
            network: AtomicU8::new(Network::Unknown as u8),
            captive: AtomicBool::new(false),
            network_epoch: AtomicU64::new(0),
            stopped: AtomicBool::new(false),
        }
    }

    pub fn network(&self) -> Network {
        match self.network.load(Ordering::Relaxed) {
            1 => Network::Wifi,
            2 => Network::Mobile,
            _ => Network::Unknown,
        }
    }

    pub fn set_network(&self, net: Network) {
        self.network.store(net as u8, Ordering::Relaxed);
        self.network_epoch.fetch_add(1, Ordering::Relaxed);
    }

    /// Whether this connection is cut off by the firewall. Only asks Android
    /// for the owner when some app is actually blocked on this network.
    pub fn firewall_blocks(
        &self,
        platform: &dyn Platform,
        tcp: bool,
        src: SocketAddr,
        dst: SocketAddr,
    ) -> bool {
        let net = self.network();
        let fw = match self.firewall.read() {
            Ok(f) => f,
            Err(_) => return false,
        };
        if !fw.active_on(net) {
            return false;
        }
        match platform.owner_uid(tcp, src, dst) {
            Some(uid) => fw.blocks(uid, net),
            None => false,
        }
    }

    pub fn upstreams(&self) -> Vec<SocketAddr> {
        self.upstreams.read().map(|u| u.clone()).unwrap_or_default()
    }
}

/// Parses "9.9.9.9,149.112.112.112" style lists into port-53 addresses.
pub fn parse_servers(list: &str) -> Vec<SocketAddr> {
    list.split([',', ' ', '\n'])
        .filter_map(|s| s.trim().parse::<IpAddr>().ok())
        .map(|ip| SocketAddr::new(ip, 53))
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn firewall_rules() {
        let fw = Firewall::new(HashMap::from([
            (10100, BLOCK_WIFI),
            (10200, BLOCK_WIFI | BLOCK_MOBILE),
        ]));
        assert!(fw.blocks(10100, Network::Wifi));
        assert!(!fw.blocks(10100, Network::Mobile));
        assert!(!fw.blocks(10100, Network::Unknown));
        assert!(fw.blocks(10200, Network::Mobile));
        assert!(fw.blocks(10200, Network::Unknown));
        assert!(!fw.blocks(1, Network::Wifi));
        assert!(fw.active_on(Network::Mobile));
        assert!(!Firewall::default().active_on(Network::Wifi));
    }

    #[test]
    fn our_dns() {
        assert!(is_our_dns("10.111.222.53:53".parse().unwrap()));
        assert!(is_our_dns("[fd00:7a7a:7a7a::53]:53".parse().unwrap()));
        assert!(!is_our_dns("10.111.222.53:853".parse().unwrap()));
        assert_eq!(
            parse_servers("9.9.9.9, 2620:fe::fe"),
            vec![
                "9.9.9.9:53".parse().unwrap(),
                "[2620:fe::fe]:53".parse().unwrap()
            ]
        );
    }
}
