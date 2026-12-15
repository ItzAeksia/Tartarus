//! End-to-end tests: packets go into an in-memory tun device, through each
//! tunnel mode, to fake upstream servers on localhost, and back.

use std::collections::HashMap;
use std::net::{IpAddr, SocketAddr};
use std::sync::{Arc, Mutex, RwLock};
use std::time::Duration;

use base64::Engine as _;
use boringtun::noise::{Tunn, TunnResult};
use boringtun::x25519::{PublicKey, StaticSecret};
use tartarus_core::domain::hash;
use tartarus_core::{packet, Bundle, Engine, Verdict};
use tartarus_tunnel::device::MemDevice;
use tartarus_tunnel::{direct, wg, Control, Firewall, Lookup, Network, Platform, BLOCK_WIFI};
use tokio::net::UdpSocket;
use tokio::time::timeout;

const APP_UID: u32 = 10100;

#[derive(Default)]
struct TestPlatform {
    lookups: Mutex<Vec<Lookup>>,
    allow: Mutex<Vec<(u32, String)>>,
}

impl Platform for TestPlatform {
    fn protect(&self, _fd: i32) -> bool {
        true
    }
    fn owner_uid(&self, _tcp: bool, _src: SocketAddr, _dst: SocketAddr) -> Option<u32> {
        Some(APP_UID)
    }
    fn allow_blocked(&self, uid: Option<u32>, domain: &str) -> bool {
        self.allow
            .lock()
            .unwrap()
            .iter()
            .any(|(u, d)| Some(*u) == uid && d == domain)
    }
    fn on_lookup(&self, l: &Lookup) {
        self.lookups.lock().unwrap().push(l.clone());
    }
}

fn engine() -> Arc<RwLock<Engine>> {
    let mut b = vec![hash("ads.example.com"), hash("tracker.adco.net")];
    b.sort_unstable();
    Arc::new(RwLock::new(Engine::new(Bundle {
        balanced: b,
        ..Default::default()
    })))
}

fn encode_name(name: &str, out: &mut Vec<u8>) {
    for label in name.split('.') {
        out.push(label.len() as u8);
        out.extend_from_slice(label.as_bytes());
    }
    out.push(0);
}

fn query(name: &str) -> Vec<u8> {
    let mut m = vec![0xAB, 0xCD, 0x01, 0x00, 0, 1, 0, 0, 0, 0, 0, 0];
    encode_name(name, &mut m);
    m.extend_from_slice(&[0, 1, 0, 1]);
    m
}

/// A reply to `q` with one A record (1.2.3.4), or a CNAME to `cname` first.
fn reply(q: &[u8], cname: Option<&str>) -> Vec<u8> {
    let mut m = q.to_vec();
    m[2] = 0x81;
    m[3] = 0x80;
    m[7] = if cname.is_some() { 2 } else { 1 };
    if let Some(target) = cname {
        m.extend_from_slice(&[0xC0, 0x0C, 0, 5, 0, 1, 0, 0, 0, 60]);
        let mut t = Vec::new();
        encode_name(target, &mut t);
        m.extend_from_slice(&(t.len() as u16).to_be_bytes());
        m.extend_from_slice(&t);
        m.extend_from_slice(&[0xC0, 0x0C]);
    } else {
        m.extend_from_slice(&[0xC0, 0x0C]);
    }
    m.extend_from_slice(&[0, 1, 0, 1, 0, 0, 0, 60, 0, 4, 1, 2, 3, 4]);
    m
}

/// Fake upstream resolver: CNAMEs metrics.site.com to a tracker, answers the rest.
async fn fake_resolver() -> SocketAddr {
    let sock = UdpSocket::bind("127.0.0.1:0").await.unwrap();
    let addr = sock.local_addr().unwrap();
    tokio::spawn(async move {
        let mut buf = [0u8; 1500];
        loop {
            let (n, from) = sock.recv_from(&mut buf).await.unwrap();
            let q = &buf[..n];
            let name = tartarus_core::dns::question(q).unwrap().name;
            let cname = (name == "metrics.site.com").then_some("tracker.adco.net");
            sock.send_to(&reply(q, cname), from).await.unwrap();
        }
    });
    addr
}

fn app_dns_packet(name: &str) -> Vec<u8> {
    let src: SocketAddr = "10.111.222.1:40000".parse().unwrap();
    let dst: SocketAddr = "10.111.222.53:53".parse().unwrap();
    packet::build_udp(src, dst, &query(name)).unwrap()
}

async fn next_reply(out: &mut tokio::sync::mpsc::UnboundedReceiver<Vec<u8>>) -> Option<Vec<u8>> {
    let pkt = timeout(Duration::from_secs(3), out.recv()).await.ok()??;
    Some(packet::parse_udp(&pkt)?.payload.to_vec())
}

fn is_null_answer(a: &[u8]) -> bool {
    a.ends_with(&[0, 0, 0, 0])
}

#[tokio::test]
async fn dns_mode_filters_forwards_and_uncloaks() {
    let upstream = fake_resolver().await;
    let ctl = Arc::new(Control::new(engine(), vec![upstream]));
    let platform = Arc::new(TestPlatform::default());
    let (dev, to_tun, mut from_tun) = MemDevice::new();
    tokio::spawn(direct::run_dns_only(
        Arc::new(dev),
        ctl.clone(),
        platform.clone(),
    ));

    to_tun.send(app_dns_packet("ads.example.com")).unwrap();
    assert!(is_null_answer(&next_reply(&mut from_tun).await.unwrap()));

    to_tun.send(app_dns_packet("news.site")).unwrap();
    assert!(next_reply(&mut from_tun)
        .await
        .unwrap()
        .ends_with(&[1, 2, 3, 4]));

    to_tun.send(app_dns_packet("metrics.site.com")).unwrap();
    assert!(is_null_answer(&next_reply(&mut from_tun).await.unwrap()));

    // A per-app exception lets the blocked domain through for that app only.
    platform
        .allow
        .lock()
        .unwrap()
        .push((APP_UID, "ads.example.com".into()));
    to_tun.send(app_dns_packet("ads.example.com")).unwrap();
    assert!(next_reply(&mut from_tun)
        .await
        .unwrap()
        .ends_with(&[1, 2, 3, 4]));

    let log = platform.lookups.lock().unwrap().clone();
    assert_eq!(log[0].verdict, Verdict::Blocked);
    assert_eq!(log[0].uid, Some(APP_UID));
    assert_eq!(log[2].cloaked_by.as_deref(), Some("tracker.adco.net"));
    assert!(log[3].app_exception);
}

#[tokio::test]
async fn captive_portal_pauses_filtering() {
    let upstream = fake_resolver().await;
    let ctl = Arc::new(Control::new(engine(), vec![upstream]));
    ctl.captive
        .store(true, std::sync::atomic::Ordering::Relaxed);
    let (dev, to_tun, mut from_tun) = MemDevice::new();
    tokio::spawn(direct::run_dns_only(
        Arc::new(dev),
        ctl,
        Arc::new(TestPlatform::default()),
    ));
    to_tun.send(app_dns_packet("ads.example.com")).unwrap();
    assert!(next_reply(&mut from_tun)
        .await
        .unwrap()
        .ends_with(&[1, 2, 3, 4]));
}

#[tokio::test]
async fn direct_mode_forwards_udp_and_firewall_blocks_it() {
    let echo = UdpSocket::bind("127.0.0.1:0").await.unwrap();
    let echo_addr = echo.local_addr().unwrap();
    tokio::spawn(async move {
        let mut buf = [0u8; 1500];
        loop {
            let (n, from) = echo.recv_from(&mut buf).await.unwrap();
            echo.send_to(&buf[..n], from).await.unwrap();
        }
    });
    let upstream = fake_resolver().await;
    let ctl = Arc::new(Control::new(engine(), vec![upstream]));
    ctl.set_network(Network::Wifi);
    let (dev, to_tun, mut from_tun) = MemDevice::new();
    tokio::spawn(direct::run_direct(
        Arc::new(dev),
        ctl.clone(),
        Arc::new(TestPlatform::default()),
    ));

    // DNS still works in Direct mode.
    to_tun.send(app_dns_packet("ads.example.com")).unwrap();
    assert!(is_null_answer(&next_reply(&mut from_tun).await.unwrap()));

    // An app's UDP packet goes out and the echo comes back.
    let app: SocketAddr = "10.111.222.1:41000".parse().unwrap();
    to_tun
        .send(packet::build_udp(app, echo_addr, b"hello").unwrap())
        .unwrap();
    assert_eq!(next_reply(&mut from_tun).await.unwrap(), b"hello");

    // Block the app on Wi-Fi: a new flow gets nothing back.
    *ctl.firewall.write().unwrap() = Firewall::new(HashMap::from([(APP_UID, BLOCK_WIFI)]));
    let app2: SocketAddr = "10.111.222.1:41001".parse().unwrap();
    to_tun
        .send(packet::build_udp(app2, echo_addr, b"blocked?").unwrap())
        .unwrap();
    assert!(timeout(Duration::from_millis(700), from_tun.recv())
        .await
        .is_err());

    // On mobile data the same app is allowed.
    ctl.set_network(Network::Mobile);
    let app3: SocketAddr = "10.111.222.1:41002".parse().unwrap();
    to_tun
        .send(packet::build_udp(app3, echo_addr, b"mobile").unwrap())
        .unwrap();
    assert_eq!(next_reply(&mut from_tun).await.unwrap(), b"mobile");
}

/// A minimal WireGuard server: answers DNS for 10.2.0.1 and echoes UDP to 10.2.0.1:7.
async fn fake_wg_server(server_key: [u8; 32], client_pub: [u8; 32]) -> SocketAddr {
    let sock = UdpSocket::bind("127.0.0.1:0").await.unwrap();
    let addr = sock.local_addr().unwrap();
    let mut tunn = Tunn::new(
        StaticSecret::from(server_key),
        PublicKey::from(client_pub),
        None,
        None,
        7,
        None,
    );
    tokio::spawn(async move {
        let mut buf = vec![0u8; 65535];
        let mut out = vec![0u8; 65535];
        loop {
            let (n, from) = sock.recv_from(&mut buf).await.unwrap();
            let mut input = buf[..n].to_vec();
            loop {
                let res = tunn.decapsulate(Some(from.ip()), &input, &mut out);
                input.clear();
                match res {
                    TunnResult::WriteToNetwork(d) => {
                        sock.send_to(d, from).await.unwrap();
                        continue; // flush queued packets
                    }
                    TunnResult::WriteToTunnelV4(p, _) => {
                        let p = p.to_vec();
                        let Some(udp) = packet::parse_udp(&p) else {
                            break;
                        };
                        let (src, dst) = packet::endpoints(&udp).unwrap();
                        let payload = if dst.port() == 53 {
                            reply(udp.payload, None)
                        } else {
                            udp.payload.to_vec()
                        };
                        let back = packet::build_udp(dst, src, &payload).unwrap();
                        let mut enc = vec![0u8; back.len() + 200];
                        if let TunnResult::WriteToNetwork(d) = tunn.encapsulate(&back, &mut enc) {
                            sock.send_to(d, from).await.unwrap();
                        }
                        break;
                    }
                    _ => break,
                }
            }
        }
    });
    addr
}

#[tokio::test]
async fn wireguard_mode_tunnels_traffic_and_dns() {
    let client_key = [7u8; 32];
    let server_key = [9u8; 32];
    let client_pub = PublicKey::from(&StaticSecret::from(client_key)).to_bytes();
    let server_pub = PublicKey::from(&StaticSecret::from(server_key)).to_bytes();
    let server = fake_wg_server(server_key, client_pub).await;

    let b64 = |k: &[u8]| base64::engine::general_purpose::STANDARD.encode(k);
    let conf = format!(
        "[Interface]\nPrivateKey = {}\nAddress = 10.2.0.2/32\nDNS = 10.2.0.1\n\n[Peer]\nPublicKey = {}\nAllowedIPs = 0.0.0.0/0\nEndpoint = {}\n",
        b64(&client_key),
        b64(&server_pub),
        server
    );
    let cfg = wg::WgConfig::parse(&conf).unwrap();
    let ctl = Arc::new(Control::new(engine(), vec![]));
    let platform = Arc::new(TestPlatform::default());
    let (dev, to_tun, mut from_tun) = MemDevice::new();
    tokio::spawn(wg::run_wg(
        Arc::new(dev),
        ctl,
        platform.clone(),
        cfg,
        server,
    ));

    // App traffic goes through the tunnel and back.
    let app: SocketAddr = "10.2.0.2:42000".parse().unwrap();
    let peer: SocketAddr = SocketAddr::new(IpAddr::from([10, 2, 0, 1]), 7);
    to_tun
        .send(packet::build_udp(app, peer, b"through wg").unwrap())
        .unwrap();
    assert_eq!(next_reply(&mut from_tun).await.unwrap(), b"through wg");

    // Lookups are filtered locally, and allowed ones resolve inside the VPN.
    to_tun.send(app_dns_packet("ads.example.com")).unwrap();
    assert!(is_null_answer(&next_reply(&mut from_tun).await.unwrap()));
    to_tun.send(app_dns_packet("news.site")).unwrap();
    assert!(next_reply(&mut from_tun)
        .await
        .unwrap()
        .ends_with(&[1, 2, 3, 4]));
}
