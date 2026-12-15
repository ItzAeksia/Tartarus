//! WireGuard pass-through: Tartarus filters first, then sends everything on
//! through the user's own VPN. Works with any provider that hands out a
//! standard WireGuard config (Proton, Mullvad, IVPN, Windscribe, AirVPN, a
//! home server...). Lookups go through the VPN too, so nothing leaks outside it.

use std::collections::HashMap;
use std::io;
use std::net::{IpAddr, SocketAddr};
use std::sync::atomic::{AtomicU16, Ordering};
use std::sync::{Arc, Mutex, RwLock};
use std::time::Duration;

use base64::Engine as _;
use boringtun::noise::{Tunn, TunnResult};
use boringtun::x25519::{PublicKey, StaticSecret};
use tartarus_core::packet;
use tokio::net::UdpSocket;
use tokio::sync::oneshot;
use tokio::time::timeout;

use crate::device::PacketIo;
use crate::direct::protected_udp;
use crate::dns::{self, Resolver};
use crate::{Control, Platform};

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct WgConfig {
    pub private_key: [u8; 32],
    pub addresses: Vec<(IpAddr, u8)>,
    pub dns: Vec<IpAddr>,
    pub mtu: Option<u16>,
    pub peer_public: [u8; 32],
    pub preshared: Option<[u8; 32]>,
    pub endpoint_host: String,
    pub endpoint_port: u16,
    pub allowed_ips: Vec<(IpAddr, u8)>,
    pub keepalive: Option<u16>,
}

fn key(v: &str) -> Result<[u8; 32], String> {
    let b = base64::engine::general_purpose::STANDARD
        .decode(v.trim())
        .map_err(|_| "a key isn't valid base64".to_string())?;
    b.try_into().map_err(|_| "a key isn't 32 bytes".to_string())
}

fn cidr(v: &str) -> Option<(IpAddr, u8)> {
    let v = v.trim();
    let (ip, len) = match v.split_once('/') {
        Some((ip, len)) => (ip.parse::<IpAddr>().ok()?, len.parse::<u8>().ok()?),
        None => {
            let ip = v.parse::<IpAddr>().ok()?;
            (ip, if ip.is_ipv4() { 32 } else { 128 })
        }
    };
    Some((ip, len))
}

impl WgConfig {
    /// Parses a standard wg-quick config (one peer).
    pub fn parse(text: &str) -> Result<Self, String> {
        let mut section = "";
        let mut private_key = None;
        let mut peer_public = None;
        let mut cfg = WgConfig {
            private_key: [0; 32],
            addresses: vec![],
            dns: vec![],
            mtu: None,
            peer_public: [0; 32],
            preshared: None,
            endpoint_host: String::new(),
            endpoint_port: 0,
            allowed_ips: vec![],
            keepalive: None,
        };
        let mut peers = 0;
        for raw in text.lines() {
            let line = raw.split('#').next().unwrap_or("").trim();
            if line.is_empty() {
                continue;
            }
            if line.starts_with('[') {
                section = if line.eq_ignore_ascii_case("[interface]") {
                    "i"
                } else if line.eq_ignore_ascii_case("[peer]") {
                    peers += 1;
                    "p"
                } else {
                    ""
                };
                continue;
            }
            let Some((k, v)) = line.split_once('=') else {
                continue;
            };
            let (k, v) = (k.trim().to_ascii_lowercase(), v.trim());
            match (section, k.as_str()) {
                ("i", "privatekey") => private_key = Some(key(v)?),
                ("i", "address") => cfg.addresses.extend(v.split(',').filter_map(cidr)),
                // DNS may also list search domains; keep only addresses.
                ("i", "dns") => cfg
                    .dns
                    .extend(v.split(',').filter_map(|s| s.trim().parse::<IpAddr>().ok())),
                ("i", "mtu") => cfg.mtu = v.parse().ok(),
                ("p", "publickey") if peers == 1 => peer_public = Some(key(v)?),
                ("p", "presharedkey") if peers == 1 => cfg.preshared = Some(key(v)?),
                ("p", "allowedips") if peers == 1 => {
                    cfg.allowed_ips.extend(v.split(',').filter_map(cidr))
                }
                ("p", "persistentkeepalive") if peers == 1 => cfg.keepalive = v.parse().ok(),
                ("p", "endpoint") if peers == 1 => {
                    let (host, port) = v.rsplit_once(':').ok_or("Endpoint needs host:port")?;
                    cfg.endpoint_host = host
                        .trim_start_matches('[')
                        .trim_end_matches(']')
                        .to_string();
                    cfg.endpoint_port = port.parse().map_err(|_| "Endpoint port isn't a number")?;
                }
                _ => {}
            }
        }
        cfg.private_key = private_key.ok_or("missing [Interface] PrivateKey")?;
        cfg.peer_public = peer_public.ok_or("missing [Peer] PublicKey")?;
        if cfg.addresses.is_empty() {
            return Err("missing [Interface] Address".into());
        }
        if cfg.endpoint_host.is_empty() {
            return Err("missing [Peer] Endpoint".into());
        }
        if cfg.allowed_ips.is_empty() {
            return Err("missing [Peer] AllowedIPs".into());
        }
        if peers > 1 {
            return Err("only configs with one [Peer] are supported".into());
        }
        Ok(cfg)
    }

    /// Our address inside the VPN, used as the source of our own lookups.
    pub fn iface_addr(&self) -> IpAddr {
        self.addresses
            .iter()
            .map(|(ip, _)| *ip)
            .find(IpAddr::is_ipv4)
            .unwrap_or(self.addresses[0].0)
    }
}

/// Encrypts packets and sends them to the VPN server.
pub struct WgOut {
    tunn: Mutex<Tunn>,
    sock: RwLock<Option<Arc<UdpSocket>>>,
    endpoint: SocketAddr,
}

impl WgOut {
    fn socket(&self) -> Option<Arc<UdpSocket>> {
        self.sock.read().ok().and_then(|s| s.clone())
    }

    fn rebind(&self, platform: &dyn Platform) {
        if let (Ok(s), Ok(mut slot)) = (protected_udp(platform, self.endpoint), self.sock.write()) {
            *slot = Some(Arc::new(s));
        }
    }

    async fn send_raw(&self, data: &[u8]) {
        if let Some(s) = self.socket() {
            let _ = s.send(data).await;
        }
    }

    /// Sends one IP packet through the VPN.
    pub async fn send_packet(&self, pkt: &[u8]) {
        let out = {
            let mut buf = vec![0u8; (pkt.len() + 32).max(148)];
            let Ok(mut t) = self.tunn.lock() else { return };
            match t.encapsulate(pkt, &mut buf) {
                TunnResult::WriteToNetwork(d) => Some(d.to_vec()),
                _ => None,
            }
        };
        if let Some(d) = out {
            self.send_raw(&d).await;
        }
    }
}

/// Our own DNS client inside the VPN.
pub struct WgDns {
    out: Arc<WgOut>,
    iface: IpAddr,
    servers: Vec<IpAddr>,
    pending: Mutex<HashMap<u16, oneshot::Sender<Vec<u8>>>>,
    next_port: AtomicU16,
}

/// Ports above Linux's ephemeral range, so they never clash with apps.
const PORT_LO: u16 = 61_000;

impl WgDns {
    fn port(&self) -> u16 {
        let n = self.next_port.fetch_add(1, Ordering::Relaxed);
        PORT_LO + n % (u16::MAX - PORT_LO)
    }

    pub async fn query(&self, q: &[u8]) -> Option<Vec<u8>> {
        for server in self
            .servers
            .iter()
            .filter(|s| s.is_ipv4() == self.iface.is_ipv4())
        {
            let port = self.port();
            let (tx, rx) = oneshot::channel();
            self.pending.lock().ok()?.insert(port, tx);
            let pkt = packet::build_udp(
                SocketAddr::new(self.iface, port),
                SocketAddr::new(*server, 53),
                q,
            )?;
            self.out.send_packet(&pkt).await;
            let got = timeout(Duration::from_secs(4), rx).await;
            if let Ok(mut p) = self.pending.lock() {
                p.remove(&port);
            }
            if let Ok(Ok(a)) = got {
                if a.len() >= 12 && q.len() >= 2 && a[..2] == q[..2] {
                    return Some(a);
                }
            }
        }
        None
    }

    /// Takes a decrypted packet if it answers one of our lookups.
    fn try_deliver(&self, pkt: &[u8]) -> bool {
        let Some(udp) = packet::parse_udp(pkt) else {
            return false;
        };
        let Some((_, dst)) = packet::endpoints(&udp) else {
            return false;
        };
        if dst.ip() != self.iface || dst.port() < PORT_LO {
            return false;
        }
        match self
            .pending
            .lock()
            .ok()
            .and_then(|mut p| p.remove(&dst.port()))
        {
            Some(tx) => {
                let _ = tx.send(udp.payload.to_vec());
                true
            }
            None => false,
        }
    }
}

fn now_index() -> u32 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.subsec_nanos() ^ d.as_secs() as u32)
        .unwrap_or(1)
        & 0x00FF_FFFF
}

pub async fn run_wg<D: PacketIo>(
    dev: Arc<D>,
    ctl: Arc<Control>,
    platform: Arc<dyn Platform>,
    cfg: WgConfig,
    endpoint: SocketAddr,
) -> io::Result<()> {
    let tunn = Tunn::new(
        StaticSecret::from(cfg.private_key),
        PublicKey::from(cfg.peer_public),
        cfg.preshared,
        // Mobile networks drop idle NAT mappings; keep the tunnel alive.
        Some(cfg.keepalive.unwrap_or(25)),
        now_index(),
        None,
    );
    let out = Arc::new(WgOut {
        tunn: Mutex::new(tunn),
        sock: RwLock::new(None),
        endpoint,
    });
    out.rebind(&*platform);

    let servers = if cfg.dns.is_empty() {
        ctl.upstreams().iter().map(|s| s.ip()).collect()
    } else {
        cfg.dns.clone()
    };
    let wgdns = Arc::new(WgDns {
        out: out.clone(),
        iface: cfg.iface_addr(),
        servers,
        pending: Mutex::new(HashMap::new()),
        next_port: AtomicU16::new(0),
    });
    let resolver = Arc::new(Resolver::Wg(wgdns.clone()));

    // Network -> tunnel.
    {
        let (dev, out, wgdns, platform, ctl) = (
            dev.clone(),
            out.clone(),
            wgdns.clone(),
            platform.clone(),
            ctl.clone(),
        );
        tokio::spawn(async move {
            let mut buf = vec![0u8; 65535];
            let mut plain = vec![0u8; 65535];
            while !ctl.stopped.load(Ordering::Relaxed) {
                let Some(sock) = out.socket() else {
                    tokio::time::sleep(Duration::from_secs(1)).await;
                    out.rebind(&*platform);
                    continue;
                };
                let n = match timeout(Duration::from_secs(1), sock.recv(&mut buf)).await {
                    Ok(Ok(n)) => n,
                    _ => continue, // timeout: re-check the socket (it may have been rebound)
                };
                let mut to_net = Vec::new();
                let mut to_tun = Vec::new();
                if let Ok(mut t) = out.tunn.lock() {
                    let mut first = true;
                    loop {
                        let input: &[u8] = if first { &buf[..n] } else { &[] };
                        first = false;
                        match t.decapsulate(None, input, &mut plain) {
                            TunnResult::WriteToNetwork(d) => to_net.push(d.to_vec()),
                            TunnResult::WriteToTunnelV4(p, _)
                            | TunnResult::WriteToTunnelV6(p, _) => {
                                to_tun.push(p.to_vec());
                                break;
                            }
                            _ => break,
                        }
                    }
                }
                for d in to_net {
                    out.send_raw(&d).await;
                }
                for p in to_tun {
                    if !wgdns.try_deliver(&p) {
                        let _ = dev.send(&p).await;
                    }
                }
            }
        });
    }

    // Timers: handshakes, keepalives, and rebinding after network changes.
    {
        let (out, platform, ctl) = (out.clone(), platform.clone(), ctl.clone());
        tokio::spawn(async move {
            let mut buf = vec![0u8; 256];
            let mut epoch = ctl.network_epoch.load(Ordering::Relaxed);
            let mut tick = tokio::time::interval(Duration::from_millis(250));
            while !ctl.stopped.load(Ordering::Relaxed) {
                tick.tick().await;
                let now_epoch = ctl.network_epoch.load(Ordering::Relaxed);
                if now_epoch != epoch {
                    epoch = now_epoch;
                    out.rebind(&*platform);
                }
                let d = match out.tunn.lock() {
                    Ok(mut t) => match t.update_timers(&mut buf) {
                        TunnResult::WriteToNetwork(d) => Some(d.to_vec()),
                        _ => None,
                    },
                    Err(_) => None,
                };
                if let Some(d) = d {
                    out.send_raw(&d).await;
                }
            }
        });
    }

    // Tunnel -> network.
    let mut flows = crate::flow::FlowCache::default();
    let mut buf = vec![0u8; 65535];
    while !ctl.stopped.load(Ordering::Relaxed) {
        let n = dev.recv(&mut buf).await?;
        if n == 0 {
            continue;
        }
        let pkt = &buf[..n];
        if dns::is_dns_packet(pkt) {
            let (dev, ctl, platform, resolver, pkt) = (
                dev.clone(),
                ctl.clone(),
                platform.clone(),
                resolver.clone(),
                pkt.to_vec(),
            );
            tokio::spawn(async move {
                if let Some(reply) = dns::handle_packet(&ctl, &*platform, &resolver, &pkt).await {
                    let _ = dev.send(&reply).await;
                }
            });
            continue;
        }
        if flows.blocked(&ctl, &*platform, pkt) {
            if let Some(rst) = crate::flow::reset_for(pkt) {
                let _ = dev.send(&rst).await;
            }
            continue;
        }
        out.send_packet(pkt).await;
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    const CONF: &str = "
[Interface]
# Example
PrivateKey = yAnz5TF+lXXJte14tji3zlMNq+hd2rYUIgJBgB3fBmk=
Address = 10.2.0.2/32, fd00::2/128
DNS = 10.2.0.1, search.lan

[Peer]
PublicKey = xTIBA5rboUvnH4htodjb6e697QjLERt1NAB4mZqp8Dg=
AllowedIPs = 0.0.0.0/0, ::/0
Endpoint = vpn.example.com:51820
PersistentKeepalive = 21
";

    #[test]
    fn parses_wg_quick_config() {
        let c = WgConfig::parse(CONF).unwrap();
        assert_eq!(c.addresses.len(), 2);
        assert_eq!(c.iface_addr(), "10.2.0.2".parse::<IpAddr>().unwrap());
        assert_eq!(c.dns, vec!["10.2.0.1".parse::<IpAddr>().unwrap()]);
        assert_eq!(c.endpoint_host, "vpn.example.com");
        assert_eq!(c.endpoint_port, 51820);
        assert_eq!(c.allowed_ips.len(), 2);
        assert_eq!(c.keepalive, Some(21));
    }

    #[test]
    fn rejects_bad_configs() {
        assert!(WgConfig::parse("[Interface]\nAddress = 10.0.0.2/32\n").is_err());
        assert!(WgConfig::parse(&CONF.replace("PrivateKey = yAnz", "PrivateKey = !!")).is_err());
        let ipv6_endpoint = CONF.replace("vpn.example.com:51820", "[2001:db8::1]:51820");
        assert_eq!(
            WgConfig::parse(&ipv6_endpoint).unwrap().endpoint_host,
            "2001:db8::1"
        );
    }
}
