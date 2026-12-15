//! DNS-only and Direct modes.
//!
//! In Direct mode every packet comes into the tunnel. DNS is answered by us;
//! everything else goes through a userspace TCP/IP stack, and each allowed
//! connection is re-made from a protected socket. That's what lets the
//! firewall cut a single app off Wi-Fi or mobile data without root.

use std::io;
use std::net::SocketAddr;
use std::os::fd::AsRawFd;
use std::sync::atomic::Ordering;
use std::sync::Arc;
use std::time::Duration;

use ipstack::{IpStack, IpStackConfig, IpStackStream, IpStackTcpStream, IpStackUdpStream};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpSocket, UdpSocket};
use tokio::time::timeout;

use crate::device::{ChanDevice, PacketIo};
use crate::dns::{self, Resolver};
use crate::{is_our_dns, Control, Platform};

pub const MTU: u16 = 1500;
const CONNECT_TIMEOUT: Duration = Duration::from_secs(15);
const UDP_IDLE: Duration = Duration::from_secs(60);

/// Answers DNS packets and drops everything else (only DNS is routed in).
pub async fn run_dns_only<D: PacketIo>(
    dev: Arc<D>,
    ctl: Arc<Control>,
    platform: Arc<dyn Platform>,
) -> io::Result<()> {
    let resolver = Arc::new(Resolver::Direct);
    let mut buf = vec![0u8; 65535];
    while !ctl.stopped.load(Ordering::Relaxed) {
        let n = dev.recv(&mut buf).await?;
        if n == 0 {
            continue;
        }
        spawn_dns(&dev, &ctl, &platform, &resolver, buf[..n].to_vec());
    }
    Ok(())
}

fn spawn_dns<D: PacketIo>(
    dev: &Arc<D>,
    ctl: &Arc<Control>,
    platform: &Arc<dyn Platform>,
    resolver: &Arc<Resolver>,
    pkt: Vec<u8>,
) {
    let (dev, ctl, platform, resolver) =
        (dev.clone(), ctl.clone(), platform.clone(), resolver.clone());
    tokio::spawn(async move {
        if let Some(reply) = dns::handle_packet(&ctl, &*platform, &resolver, &pkt).await {
            let _ = dev.send(&reply).await;
        }
    });
}

/// Full-route mode with the per-app firewall.
pub async fn run_direct<D: PacketIo>(
    dev: Arc<D>,
    ctl: Arc<Control>,
    platform: Arc<dyn Platform>,
) -> io::Result<()> {
    let resolver = Arc::new(Resolver::Direct);
    let (chan, to_stack, mut from_stack) = ChanDevice::new();
    let mut cfg = IpStackConfig::default();
    cfg.mtu_unchecked(MTU);
    cfg.udp_timeout(UDP_IDLE);
    let mut stack = IpStack::new(cfg, chan);

    let out = dev.clone();
    tokio::spawn(async move {
        while let Some(p) = from_stack.recv().await {
            if out.send(&p).await.is_err() {
                break;
            }
        }
    });

    {
        let (ctl, platform, resolver) = (ctl.clone(), platform.clone(), resolver.clone());
        tokio::spawn(async move {
            while let Ok(stream) = stack.accept().await {
                let (ctl, platform, resolver) = (ctl.clone(), platform.clone(), resolver.clone());
                match stream {
                    IpStackStream::Tcp(t) => {
                        tokio::spawn(async move { tcp(t, ctl, platform, resolver).await });
                    }
                    IpStackStream::Udp(u) => {
                        tokio::spawn(async move { udp(u, platform).await });
                    }
                    // ICMP and other protocols aren't forwarded.
                    _ => {}
                }
            }
        });
    }

    // Firewall decisions happen here, before the stack answers a SYN, so a
    // blocked app's connection fails instead of appearing to succeed.
    let mut flows = crate::flow::FlowCache::default();
    let mut buf = vec![0u8; 65535];
    while !ctl.stopped.load(Ordering::Relaxed) {
        let n = dev.recv(&mut buf).await?;
        if n == 0 {
            continue;
        }
        let pkt = buf[..n].to_vec();
        if dns::is_dns_packet(&pkt) {
            spawn_dns(&dev, &ctl, &platform, &resolver, pkt);
        } else if flows.blocked(&ctl, &*platform, &pkt) {
            if let Some(rst) = crate::flow::reset_for(&pkt) {
                let _ = dev.send(&rst).await;
            }
        } else if to_stack.send(pkt).is_err() {
            break;
        }
    }
    Ok(())
}

/// A TCP socket that bypasses the VPN, connected to `dst`.
pub async fn protected_tcp(
    platform: &dyn Platform,
    dst: SocketAddr,
) -> io::Result<tokio::net::TcpStream> {
    let sock = if dst.is_ipv4() {
        TcpSocket::new_v4()?
    } else {
        TcpSocket::new_v6()?
    };
    if !platform.protect(sock.as_raw_fd()) {
        return Err(io::Error::other("protect failed"));
    }
    timeout(CONNECT_TIMEOUT, sock.connect(dst))
        .await
        .map_err(|_| io::Error::from(io::ErrorKind::TimedOut))?
}

/// A UDP socket that bypasses the VPN, connected to `dst`.
pub fn protected_udp(platform: &dyn Platform, dst: SocketAddr) -> io::Result<UdpSocket> {
    let bind: SocketAddr = if dst.is_ipv4() {
        ([0, 0, 0, 0], 0).into()
    } else {
        ([0u16; 8], 0).into()
    };
    let std = std::net::UdpSocket::bind(bind)?;
    if !platform.protect(std.as_raw_fd()) {
        return Err(io::Error::other("protect failed"));
    }
    std.set_nonblocking(true)?;
    std.connect(dst)?;
    UdpSocket::from_std(std)
}

async fn tcp(
    mut t: IpStackTcpStream,
    ctl: Arc<Control>,
    platform: Arc<dyn Platform>,
    resolver: Arc<Resolver>,
) {
    let dst = t.peer_addr();
    if is_our_dns(dst) {
        tcp_dns(t, &ctl, &*platform, &resolver).await;
        return;
    }
    let Ok(mut up) = protected_tcp(&*platform, dst).await else {
        return;
    };
    let _ = tokio::io::copy_bidirectional(&mut t, &mut up).await;
    let _ = up.shutdown().await;
    let _ = t.shutdown().await;
}

/// DNS over TCP (used for large answers): 2-byte length, then the message.
async fn tcp_dns(
    mut t: IpStackTcpStream,
    ctl: &Control,
    platform: &dyn Platform,
    resolver: &Resolver,
) {
    let (src, dst) = (t.local_addr(), t.peer_addr());
    loop {
        let Ok(len) = t.read_u16().await else { return };
        let mut q = vec![0u8; len as usize];
        if t.read_exact(&mut q).await.is_err() {
            return;
        }
        let Some(a) = dns::answer(ctl, platform, resolver, &q, src, dst).await else {
            return;
        };
        let mut framed = (a.len() as u16).to_be_bytes().to_vec();
        framed.extend_from_slice(&a);
        if t.write_all(&framed).await.is_err() {
            return;
        }
    }
}

async fn udp(mut u: IpStackUdpStream, platform: Arc<dyn Platform>) {
    let dst = u.peer_addr();
    let Ok(up) = protected_udp(&*platform, dst) else {
        return;
    };
    let mut a = vec![0u8; 65535];
    let mut b = vec![0u8; 65535];
    loop {
        tokio::select! {
            r = u.read(&mut a) => match r {
                Ok(n) if n > 0 => { if up.send(&a[..n]).await.is_err() { return; } }
                _ => return, // idle timeout or closed
            },
            r = timeout(UDP_IDLE, up.recv(&mut b)) => match r {
                Ok(Ok(n)) => { if u.write_all(&b[..n]).await.is_err() { return; } }
                _ => return,
            },
        }
    }
}
