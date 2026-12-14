//! Minimal DNS message handling: read the question, build blocked answers,
//! and list every name in a response so CNAME cloaking can be caught.

pub const TYPE_A: u16 = 1;
pub const TYPE_CNAME: u16 = 5;
pub const TYPE_AAAA: u16 = 28;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Question {
    pub name: String,
    pub qtype: u16,
    pub qclass: u16,
    /// Byte offset just past the question section.
    pub end: usize,
}

fn u16_at(b: &[u8], i: usize) -> Option<u16> {
    Some(u16::from_be_bytes([*b.get(i)?, *b.get(i + 1)?]))
}

/// Reads a possibly compressed name starting at `pos`. Returns the name and
/// the offset just past it in the original position (not the jump target).
pub fn read_name(msg: &[u8], mut pos: usize) -> Option<(String, usize)> {
    let mut name = String::new();
    let mut end = None;
    let mut jumps = 0;
    loop {
        let len = *msg.get(pos)? as usize;
        if len == 0 {
            pos += 1;
            break;
        }
        if len & 0xC0 == 0xC0 {
            let ptr = (u16_at(msg, pos)? & 0x3FFF) as usize;
            if end.is_none() {
                end = Some(pos + 2);
            }
            jumps += 1;
            if jumps > 32 || ptr >= msg.len() {
                return None;
            }
            pos = ptr;
            continue;
        }
        if len > 63 {
            return None;
        }
        let label = msg.get(pos + 1..pos + 1 + len)?;
        if !name.is_empty() {
            name.push('.');
        }
        for &c in label {
            name.push((c as char).to_ascii_lowercase());
        }
        if name.len() > 255 {
            return None;
        }
        pos += 1 + len;
    }
    Some((name, end.unwrap_or(pos)))
}

/// Parses the first question of a query or response.
pub fn question(msg: &[u8]) -> Option<Question> {
    if msg.len() < 12 || u16_at(msg, 4)? == 0 {
        return None;
    }
    let (name, pos) = read_name(msg, 12)?;
    let qtype = u16_at(msg, pos)?;
    let qclass = u16_at(msg, pos + 2)?;
    Some(Question {
        name,
        qtype,
        qclass,
        end: pos + 4,
    })
}

/// True if the message is a standard query (QR=0, OPCODE=0).
pub fn is_query(msg: &[u8]) -> bool {
    msg.len() >= 12 && msg[2] & 0x80 == 0 && (msg[2] >> 3) & 0x0F == 0
}

/// Builds the answer for a blocked lookup. A and AAAA get the null address
/// (connections fail instantly instead of waiting on a timeout); every other
/// type (HTTPS, SVCB, TXT...) gets an empty NOERROR answer.
pub fn blocked_response(query: &[u8]) -> Option<Vec<u8>> {
    let q = question(query)?;
    let mut out = Vec::with_capacity(q.end + 32);
    out.extend_from_slice(&query[0..2]); // ID
    let rd = query[2] & 0x01;
    out.push(0x80 | rd); // QR=1, opcode 0, AA=0, TC=0, RD copied
    out.push(0x80); // RA=1, RCODE=0
    out.extend_from_slice(&1u16.to_be_bytes()); // QDCOUNT
    let answer: Option<&[u8]> = match q.qtype {
        TYPE_A => Some(&[0, 0, 0, 0]),
        TYPE_AAAA => Some(&[0; 16]),
        _ => None,
    };
    out.extend_from_slice(&(answer.is_some() as u16).to_be_bytes()); // ANCOUNT
    out.extend_from_slice(&[0, 0, 0, 0]); // NSCOUNT, ARCOUNT
    out.extend_from_slice(&query[12..q.end]);
    if let Some(rdata) = answer {
        out.extend_from_slice(&[0xC0, 0x0C]); // pointer to question name
        out.extend_from_slice(&q.qtype.to_be_bytes());
        out.extend_from_slice(&q.qclass.to_be_bytes());
        out.extend_from_slice(&60u32.to_be_bytes()); // TTL
        out.extend_from_slice(&(rdata.len() as u16).to_be_bytes());
        out.extend_from_slice(rdata);
    }
    Some(out)
}

/// Every name that appears in the answer section of a response: owner names
/// and CNAME targets. If any of them is blocked, the whole lookup is blocked,
/// which uncloaks `ads.site.com CNAME tracker.adcompany.com`.
pub fn answer_names(msg: &[u8]) -> Vec<String> {
    let mut names = Vec::new();
    let Some(q) = question(msg) else { return names };
    let Some(ancount) = u16_at(msg, 6) else {
        return names;
    };
    let mut pos = q.end;
    for _ in 0..ancount {
        let Some((owner, p)) = read_name(msg, pos) else {
            break;
        };
        let (Some(rtype), Some(rdlen)) = (u16_at(msg, p), u16_at(msg, p + 8)) else {
            break;
        };
        let rdata = p + 10;
        if rtype == TYPE_CNAME {
            if let Some((target, _)) = read_name(msg, rdata) {
                names.push(target);
            }
        }
        if owner != q.name && !names.contains(&owner) {
            names.push(owner);
        }
        pos = rdata + rdlen as usize;
        if pos > msg.len() {
            break;
        }
    }
    names
}

#[cfg(test)]
pub(crate) mod tests {
    use super::*;

    pub fn encode_name(name: &str, out: &mut Vec<u8>) {
        for label in name.split('.') {
            out.push(label.len() as u8);
            out.extend_from_slice(label.as_bytes());
        }
        out.push(0);
    }

    pub fn query(name: &str, qtype: u16) -> Vec<u8> {
        let mut m = vec![0x12, 0x34, 0x01, 0x00, 0, 1, 0, 0, 0, 0, 0, 0];
        encode_name(name, &mut m);
        m.extend_from_slice(&qtype.to_be_bytes());
        m.extend_from_slice(&1u16.to_be_bytes());
        m
    }

    /// Response with `name CNAME target` then `target A 1.2.3.4`.
    pub fn cname_response(name: &str, target: &str) -> Vec<u8> {
        let mut m = vec![0x12, 0x34, 0x81, 0x80, 0, 1, 0, 2, 0, 0, 0, 0];
        encode_name(name, &mut m);
        m.extend_from_slice(&[0, 1, 0, 1]);
        // CNAME record, owner = pointer to question name
        m.extend_from_slice(&[0xC0, 0x0C, 0, 5, 0, 1, 0, 0, 0, 60]);
        let mut t = Vec::new();
        encode_name(target, &mut t);
        let target_off = m.len() + 2;
        m.extend_from_slice(&(t.len() as u16).to_be_bytes());
        m.extend_from_slice(&t);
        // A record, owner = pointer to target
        m.extend_from_slice(&[0xC0 | (target_off >> 8) as u8, target_off as u8]);
        m.extend_from_slice(&[0, 1, 0, 1, 0, 0, 0, 60, 0, 4, 1, 2, 3, 4]);
        m
    }

    #[test]
    fn parses_question() {
        let q = question(&query("Ads.Example.com", TYPE_A)).unwrap();
        assert_eq!(q.name, "ads.example.com");
        assert_eq!(q.qtype, TYPE_A);
        assert!(is_query(&query("a.com", TYPE_A)));
    }

    #[test]
    fn blocked_answers() {
        let r = blocked_response(&query("ads.example.com", TYPE_A)).unwrap();
        assert_eq!(&r[0..2], &[0x12, 0x34]);
        assert_eq!(r[2] & 0x80, 0x80);
        assert_eq!(u16_at(&r, 6), Some(1));
        assert_eq!(&r[r.len() - 4..], &[0, 0, 0, 0]);
        assert_eq!(question(&r).unwrap().name, "ads.example.com");

        let r = blocked_response(&query("ads.example.com", TYPE_AAAA)).unwrap();
        assert_eq!(&r[r.len() - 16..], &[0; 16]);

        let r = blocked_response(&query("ads.example.com", 65)).unwrap();
        assert_eq!(u16_at(&r, 6), Some(0));
    }

    #[test]
    fn finds_cname_chain() {
        let r = cname_response("metrics.site.com", "collector.adco.net");
        assert_eq!(answer_names(&r), vec!["collector.adco.net".to_string()]);
    }

    #[test]
    fn survives_pointer_loops() {
        let mut m = query("a.com", TYPE_A);
        m[12] = 0xC0;
        m[13] = 0x0C; // points at itself
        assert!(question(&m).is_none());
    }
}
