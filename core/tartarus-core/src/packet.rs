//! IPv4 and IPv6 UDP framing for the Android VPN's tun device.
//!
//! The VPN only routes our virtual DNS server addresses, so everything that
//! arrives here should be a UDP packet to port 53. We pull out the DNS
//! payload, and later wrap the answer in a reply packet with source and
//! destination swapped.

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct UdpPacket<'a> {
    pub version: u8,
    pub src: &'a [u8],
    pub dst: &'a [u8],
    pub src_port: u16,
    pub dst_port: u16,
    pub payload: &'a [u8],
}

const PROTO_UDP: u8 = 17;

pub fn parse_udp(pkt: &[u8]) -> Option<UdpPacket<'_>> {
    let version = pkt.first()? >> 4;
    let (src, dst, l4) = match version {
        4 => {
            let ihl = ((pkt[0] & 0x0F) as usize) * 4;
            if ihl < 20 || pkt.len() < ihl + 8 || pkt[9] != PROTO_UDP {
                return None;
            }
            // Fragments can't be handled without reassembly; DNS queries never need it.
            let frag = u16::from_be_bytes([pkt[6], pkt[7]]);
            if frag & 0x3FFF != 0 {
                return None;
            }
            let total = u16::from_be_bytes([pkt[2], pkt[3]]) as usize;
            let end = total.min(pkt.len());
            (&pkt[12..16], &pkt[16..20], pkt.get(ihl..end)?)
        }
        6 => {
            // No extension header support: DNS queries don't use them.
            if pkt.len() < 48 || pkt[6] != PROTO_UDP {
                return None;
            }
            let plen = u16::from_be_bytes([pkt[4], pkt[5]]) as usize;
            let end = (40 + plen).min(pkt.len());
            (&pkt[8..24], &pkt[24..40], pkt.get(40..end)?)
        }
        _ => return None,
    };
    if l4.len() < 8 {
        return None;
    }
    let ulen = u16::from_be_bytes([l4[4], l4[5]]) as usize;
    let payload = l4.get(8..ulen.clamp(8, l4.len()))?;
    Some(UdpPacket {
        version,
        src,
        dst,
        src_port: u16::from_be_bytes([l4[0], l4[1]]),
        dst_port: u16::from_be_bytes([l4[2], l4[3]]),
        payload,
    })
}

fn sum16(data: &[u8], mut acc: u32) -> u32 {
    let (pairs, rest) = data.as_chunks::<2>();
    for c in pairs {
        acc += u32::from(u16::from_be_bytes(*c));
    }
    if let [last] = rest {
        acc += u32::from(*last) << 8;
    }
    acc
}

fn fold(mut acc: u32) -> u16 {
    while acc > 0xFFFF {
        acc = (acc & 0xFFFF) + (acc >> 16);
    }
    !(acc as u16)
}

/// Builds the reply to `query`: same addresses and ports, swapped.
pub fn build_reply(query: &UdpPacket<'_>, payload: &[u8]) -> Vec<u8> {
    let udp_len = 8 + payload.len();
    let mut udp = Vec::with_capacity(udp_len);
    udp.extend_from_slice(&query.dst_port.to_be_bytes());
    udp.extend_from_slice(&query.src_port.to_be_bytes());
    udp.extend_from_slice(&(udp_len as u16).to_be_bytes());
    udp.extend_from_slice(&[0, 0]);
    udp.extend_from_slice(payload);

    // Pseudo-header checksum (required for IPv6, good practice for IPv4).
    let mut acc = sum16(query.dst, 0);
    acc = sum16(query.src, acc);
    acc += u32::from(PROTO_UDP);
    acc += udp_len as u32;
    acc = sum16(&udp, acc);
    let mut csum = fold(acc);
    if csum == 0 {
        csum = 0xFFFF;
    }
    udp[6..8].copy_from_slice(&csum.to_be_bytes());

    let mut out;
    if query.version == 4 {
        out = Vec::with_capacity(20 + udp_len);
        let total = (20 + udp_len) as u16;
        out.extend_from_slice(&[0x45, 0x00]);
        out.extend_from_slice(&total.to_be_bytes());
        out.extend_from_slice(&[0, 0, 0x40, 0]); // id 0, don't fragment
        out.extend_from_slice(&[64, PROTO_UDP, 0, 0]); // TTL, proto, checksum
        out.extend_from_slice(query.dst);
        out.extend_from_slice(query.src);
        let c = fold(sum16(&out, 0));
        out[10..12].copy_from_slice(&c.to_be_bytes());
    } else {
        out = Vec::with_capacity(40 + udp_len);
        out.extend_from_slice(&[0x60, 0, 0, 0]);
        out.extend_from_slice(&(udp_len as u16).to_be_bytes());
        out.extend_from_slice(&[PROTO_UDP, 64]);
        out.extend_from_slice(query.dst);
        out.extend_from_slice(query.src);
    }
    out.extend_from_slice(&udp);
    out
}

/// Builds a UDP packet from `src` to `dst`. Both must be the same IP family.
pub fn build_udp(
    src: std::net::SocketAddr,
    dst: std::net::SocketAddr,
    payload: &[u8],
) -> Option<Vec<u8>> {
    use std::net::IpAddr;
    let (s, d): (Vec<u8>, Vec<u8>) = match (src.ip(), dst.ip()) {
        (IpAddr::V4(a), IpAddr::V4(b)) => (a.octets().to_vec(), b.octets().to_vec()),
        (IpAddr::V6(a), IpAddr::V6(b)) => (a.octets().to_vec(), b.octets().to_vec()),
        _ => return None,
    };
    let version = if src.is_ipv4() { 4 } else { 6 };
    // build_reply swaps direction, so describe the packet as if it came from dst.
    let fake = UdpPacket {
        version,
        src: &d,
        dst: &s,
        src_port: dst.port(),
        dst_port: src.port(),
        payload,
    };
    Some(build_reply(&fake, payload))
}

/// Source and destination of a UDP packet as socket addresses.
pub fn endpoints(p: &UdpPacket<'_>) -> Option<(std::net::SocketAddr, std::net::SocketAddr)> {
    use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr};
    let ip = |b: &[u8]| -> Option<IpAddr> {
        match b.len() {
            4 => Some(IpAddr::V4(Ipv4Addr::from(<[u8; 4]>::try_from(b).ok()?))),
            16 => Some(IpAddr::V6(Ipv6Addr::from(<[u8; 16]>::try_from(b).ok()?))),
            _ => None,
        }
    };
    Some((
        SocketAddr::new(ip(p.src)?, p.src_port),
        SocketAddr::new(ip(p.dst)?, p.dst_port),
    ))
}

#[cfg(test)]
pub(crate) mod tests {
    use super::*;

    pub fn ipv4_udp(src: [u8; 4], dst: [u8; 4], sport: u16, dport: u16, payload: &[u8]) -> Vec<u8> {
        let q = UdpPacket {
            version: 4,
            src: &dst,
            dst: &src,
            src_port: dport,
            dst_port: sport,
            payload,
        };
        // build_reply swaps, so swap first to get a packet from src to dst.
        build_reply(&q, payload)
    }

    #[test]
    fn ipv4_roundtrip_and_checksums() {
        let pkt = ipv4_udp([10, 0, 0, 2], [10, 111, 222, 1], 40000, 53, b"hello");
        // IP header checksum over a valid header folds to zero.
        assert_eq!(fold(sum16(&pkt[..20], 0)), 0);
        let p = parse_udp(&pkt).unwrap();
        assert_eq!(p.src, &[10, 0, 0, 2]);
        assert_eq!(p.dst_port, 53);
        assert_eq!(p.payload, b"hello");

        let reply = build_reply(&p, b"world!");
        let r = parse_udp(&reply).unwrap();
        assert_eq!(r.src, &[10, 111, 222, 1]);
        assert_eq!(r.dst, &[10, 0, 0, 2]);
        assert_eq!((r.src_port, r.dst_port), (53, 40000));
        assert_eq!(r.payload, b"world!");
        // UDP checksum including pseudo-header verifies to zero.
        let mut acc = sum16(r.src, 0);
        acc = sum16(r.dst, acc) + 17 + (reply.len() as u32 - 20);
        assert_eq!(fold(sum16(&reply[20..], acc)), 0);
    }

    #[test]
    fn ipv6_roundtrip() {
        let a = [0xfd, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 2];
        let b = [0xfd, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1];
        let fake = UdpPacket {
            version: 6,
            src: &b,
            dst: &a,
            src_port: 53,
            dst_port: 5555,
            payload: b"q",
        };
        let pkt = build_reply(&fake, b"query");
        let p = parse_udp(&pkt).unwrap();
        assert_eq!(p.version, 6);
        assert_eq!(p.src, &a);
        assert_eq!(p.dst_port, 53);
        assert_eq!(p.payload, b"query");
    }

    #[test]
    fn builds_outgoing_udp() {
        let src: std::net::SocketAddr = "10.2.0.2:61000".parse().unwrap();
        let dst: std::net::SocketAddr = "10.2.0.1:53".parse().unwrap();
        let pkt = build_udp(src, dst, b"q").unwrap();
        let p = parse_udp(&pkt).unwrap();
        assert_eq!(endpoints(&p), Some((src, dst)));
        assert!(build_udp(src, "[::1]:53".parse().unwrap(), b"q").is_none());
    }

    #[test]
    fn rejects_non_udp_and_junk() {
        assert!(parse_udp(&[]).is_none());
        let mut pkt = ipv4_udp([1, 1, 1, 1], [2, 2, 2, 2], 1, 53, b"x");
        pkt[9] = 6; // TCP
        assert!(parse_udp(&pkt).is_none());
        assert!(parse_udp(&[0x45; 10]).is_none());
    }
}
