//! Per-flow firewall decisions at packet level, before anything is forwarded.

use std::collections::HashMap;
use std::net::{IpAddr, SocketAddr};
use std::time::{Duration, Instant};

use etherparse::PacketBuilder;

use crate::{Control, Platform};

/// Protocol, source and destination of a packet, plus whether it starts a
/// new TCP connection (SYN without ACK).
pub fn flow(pkt: &[u8]) -> Option<(bool, SocketAddr, SocketAddr, bool)> {
    let v = pkt.first()? >> 4;
    let (proto, src, dst, l4) = match v {
        4 => {
            let ihl = ((pkt[0] & 0x0F) as usize) * 4;
            let s: [u8; 4] = pkt.get(12..16)?.try_into().ok()?;
            let d: [u8; 4] = pkt.get(16..20)?.try_into().ok()?;
            (*pkt.get(9)?, IpAddr::from(s), IpAddr::from(d), ihl)
        }
        6 => {
            let s: [u8; 16] = pkt.get(8..24)?.try_into().ok()?;
            let d: [u8; 16] = pkt.get(24..40)?.try_into().ok()?;
            (*pkt.get(6)?, IpAddr::from(s), IpAddr::from(d), 40)
        }
        _ => return None,
    };
    let sp = u16::from_be_bytes([*pkt.get(l4)?, *pkt.get(l4 + 1)?]);
    let dp = u16::from_be_bytes([*pkt.get(l4 + 2)?, *pkt.get(l4 + 3)?]);
    let (tcp, syn) = match proto {
        6 => {
            let flags = *pkt.get(l4 + 13)?;
            (true, flags & 0x02 != 0 && flags & 0x10 == 0)
        }
        17 => (false, false),
        _ => return None,
    };
    Some((tcp, SocketAddr::new(src, sp), SocketAddr::new(dst, dp), syn))
}

/// Remembers firewall decisions for UDP flows (TCP is checked on SYN only).
#[derive(Default)]
pub struct FlowCache {
    udp: HashMap<(SocketAddr, SocketAddr), (bool, Instant)>,
}

impl FlowCache {
    pub fn blocked(&mut self, ctl: &Control, platform: &dyn Platform, pkt: &[u8]) -> bool {
        let Some((tcp, src, dst, syn)) = flow(pkt) else {
            return false;
        };
        if tcp {
            return syn && ctl.firewall_blocks(platform, true, src, dst);
        }
        let now = Instant::now();
        if let Some((b, t)) = self.udp.get(&(src, dst)) {
            if now.duration_since(*t) < Duration::from_secs(30) {
                return *b;
            }
        }
        if self.udp.len() > 4096 {
            self.udp
                .retain(|_, (_, t)| now.duration_since(*t) < Duration::from_secs(30));
        }
        let b = ctl.firewall_blocks(platform, false, src, dst);
        self.udp.insert((src, dst), (b, now));
        b
    }
}

/// A TCP reset answering a SYN, so a blocked app fails at once instead of
/// waiting for a timeout.
pub fn reset_for(syn: &[u8]) -> Option<Vec<u8>> {
    let (tcp, src, dst, is_syn) = flow(syn)?;
    if !tcp || !is_syn {
        return None;
    }
    let l4 = match src {
        SocketAddr::V4(_) => ((syn[0] & 0x0F) as usize) * 4,
        SocketAddr::V6(_) => 40,
    };
    let seq = u32::from_be_bytes(syn.get(l4 + 4..l4 + 8)?.try_into().ok()?);
    let builder = match (dst.ip(), src.ip()) {
        (IpAddr::V4(d), IpAddr::V4(s)) => PacketBuilder::ipv4(d.octets(), s.octets(), 64),
        (IpAddr::V6(d), IpAddr::V6(s)) => PacketBuilder::ipv6(d.octets(), s.octets(), 64),
        _ => return None,
    };
    let b = builder
        .tcp(dst.port(), src.port(), 0, 0)
        .rst()
        .ack(seq.wrapping_add(1));
    let mut out = Vec::with_capacity(b.size(0));
    b.write(&mut out, &[]).ok()?;
    Some(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn syn_packet() -> Vec<u8> {
        let mut p = vec![
            0x45, 0, 0, 40, 0, 0, 0x40, 0, 64, 6, 0, 0, 10, 2, 0, 2, 1, 1, 1, 1,
        ];
        p.extend_from_slice(&[
            0xC3, 0x50, 0x01, 0xBB, 0, 0, 0, 9, 0, 0, 0, 0, 0x50, 0x02, 0xFF, 0xFF, 0, 0, 0, 0,
        ]);
        p
    }

    #[test]
    fn reads_flows() {
        let syn = {
            let mut p = vec![
                0x45, 0, 0, 40, 0, 0, 0x40, 0, 64, 6, 0, 0, 10, 2, 0, 2, 1, 1, 1, 1,
            ];
            p.extend_from_slice(&[
                0xC3, 0x50, 0x01, 0xBB, 0, 0, 0, 0, 0, 0, 0, 0, 0x50, 0x02, 0xFF, 0xFF, 0, 0, 0, 0,
            ]);
            p
        };
        let (tcp, src, dst, is_syn) = flow(&syn).unwrap();
        assert!(tcp && is_syn);
        assert_eq!(src, "10.2.0.2:50000".parse().unwrap());
        assert_eq!(dst, "1.1.1.1:443".parse().unwrap());
    }

    #[test]
    fn resets_blocked_syns() {
        let rst = reset_for(&syn_packet()).unwrap();
        let (tcp, src, dst, is_syn) = flow(&rst).unwrap();
        assert!(tcp && !is_syn);
        assert_eq!(src, "1.1.1.1:443".parse().unwrap());
        assert_eq!(dst, "10.2.0.2:50000".parse().unwrap());
        assert_eq!(rst[20 + 13] & 0x14, 0x14); // RST + ACK
        assert_eq!(u32::from_be_bytes(rst[28..32].try_into().unwrap()), 10); // ack = seq + 1
    }
}
