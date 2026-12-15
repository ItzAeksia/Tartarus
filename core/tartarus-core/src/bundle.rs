//! The filter bundle: compiled domain sets plus a signature.
//!
//! Layout (all integers little-endian):
//!
//! ```text
//! magic     4 bytes  "TRTB"
//! version   u32      FORMAT_VERSION
//! created   u64      unix seconds
//! count     u32      number of sets
//! for each set:
//!   id      u8       SetId
//!   len     u32      number of hashes
//!   hashes  len * u64, sorted ascending
//! signature 64 bytes ed25519 over every byte before it
//! ```
//!
//! The bundle shipped inside the APK is trusted because the APK itself is
//! signed. Bundles downloaded later must carry a valid signature from the key
//! in `keys/bundle_signing.pub`, so a hijacked mirror can't push rules.

use ed25519_dalek::{Signature, Signer, SigningKey, Verifier, VerifyingKey};

pub const MAGIC: &[u8; 4] = b"TRTB";
pub const FORMAT_VERSION: u32 = 1;
const SIG_LEN: usize = 64;

/// Public key that downloaded bundles must be signed with. Hex in the file.
pub const BUNDLE_PUBLIC_KEY_HEX: &str = include_str!("../keys/bundle_signing.pub");

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum SetId {
    /// Blocked in every preset.
    Balanced = 1,
    /// Extra domains blocked only in Strict.
    Strict = 2,
    /// Allow rules from upstream lists and our unbreak list.
    Allow = 3,
    /// Core ad and tracker domains no list allow rule can unblock.
    NeverAllow = 4,
}

impl SetId {
    fn from_u8(v: u8) -> Option<Self> {
        Some(match v {
            1 => Self::Balanced,
            2 => Self::Strict,
            3 => Self::Allow,
            4 => Self::NeverAllow,
            _ => return None,
        })
    }
}

#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct Bundle {
    pub created: u64,
    pub balanced: Vec<u64>,
    pub strict: Vec<u64>,
    pub allow: Vec<u64>,
    pub never_allow: Vec<u64>,
}

#[derive(Debug, PartialEq, Eq)]
pub enum BundleError {
    TooShort,
    BadMagic,
    UnsupportedVersion(u32),
    Truncated,
    BadSignature,
    BadKey,
}

impl std::fmt::Display for BundleError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{self:?}")
    }
}

impl std::error::Error for BundleError {}

impl Bundle {
    pub fn total(&self) -> usize {
        self.balanced.len() + self.strict.len() + self.allow.len() + self.never_allow.len()
    }

    /// Serialises without a signature (used inside the APK).
    pub fn encode_unsigned(&self) -> Vec<u8> {
        let mut out = Vec::with_capacity(24 + self.total() * 8 + 4 * 5);
        out.extend_from_slice(MAGIC);
        out.extend_from_slice(&FORMAT_VERSION.to_le_bytes());
        out.extend_from_slice(&self.created.to_le_bytes());
        let sets: [(SetId, &Vec<u64>); 4] = [
            (SetId::Balanced, &self.balanced),
            (SetId::Strict, &self.strict),
            (SetId::Allow, &self.allow),
            (SetId::NeverAllow, &self.never_allow),
        ];
        out.extend_from_slice(&(sets.len() as u32).to_le_bytes());
        for (id, hashes) in sets {
            out.push(id as u8);
            out.extend_from_slice(&(hashes.len() as u32).to_le_bytes());
            for h in hashes {
                out.extend_from_slice(&h.to_le_bytes());
            }
        }
        out
    }

    pub fn encode_signed(&self, key: &SigningKey) -> Vec<u8> {
        let mut out = self.encode_unsigned();
        let sig = key.sign(&out);
        out.extend_from_slice(&sig.to_bytes());
        out
    }

    /// Parses a bundle. With `verify` set, the trailing signature must match
    /// `key` (or the built-in public key when `key` is `None`).
    pub fn decode(
        bytes: &[u8],
        verify: bool,
        key: Option<&VerifyingKey>,
    ) -> Result<Self, BundleError> {
        if verify {
            if bytes.len() < SIG_LEN + 20 {
                return Err(BundleError::TooShort);
            }
            let (body, sig) = bytes.split_at(bytes.len() - SIG_LEN);
            let sig = Signature::from_slice(sig).map_err(|_| BundleError::BadSignature)?;
            let builtin;
            let key = match key {
                Some(k) => k,
                None => {
                    builtin = builtin_key()?;
                    &builtin
                }
            };
            key.verify(body, &sig)
                .map_err(|_| BundleError::BadSignature)?;
            Self::parse_body(body)
        } else {
            Self::parse_body(bytes)
        }
    }

    fn parse_body(b: &[u8]) -> Result<Self, BundleError> {
        if b.len() < 20 {
            return Err(BundleError::TooShort);
        }
        if &b[0..4] != MAGIC {
            return Err(BundleError::BadMagic);
        }
        let version = u32::from_le_bytes(b[4..8].try_into().unwrap());
        if version != FORMAT_VERSION {
            return Err(BundleError::UnsupportedVersion(version));
        }
        let created = u64::from_le_bytes(b[8..16].try_into().unwrap());
        let count = u32::from_le_bytes(b[16..20].try_into().unwrap());
        let mut pos = 20;
        let mut bundle = Bundle {
            created,
            ..Default::default()
        };
        for _ in 0..count {
            let id = *b.get(pos).ok_or(BundleError::Truncated)?;
            let len_bytes = b.get(pos + 1..pos + 5).ok_or(BundleError::Truncated)?;
            let len = u32::from_le_bytes(len_bytes.try_into().unwrap()) as usize;
            pos += 5;
            let end = pos.checked_add(len * 8).ok_or(BundleError::Truncated)?;
            let raw = b.get(pos..end).ok_or(BundleError::Truncated)?;
            let mut hashes: Vec<u64> = raw
                .as_chunks::<8>()
                .0
                .iter()
                .map(|c| u64::from_le_bytes(*c))
                .collect();
            // Defend against unsorted input: binary search depends on order.
            if !hashes.windows(2).all(|w| w[0] <= w[1]) {
                hashes.sort_unstable();
            }
            pos = end;
            match SetId::from_u8(id) {
                Some(SetId::Balanced) => bundle.balanced = hashes,
                Some(SetId::Strict) => bundle.strict = hashes,
                Some(SetId::Allow) => bundle.allow = hashes,
                Some(SetId::NeverAllow) => bundle.never_allow = hashes,
                None => {} // Unknown set from a newer compiler: ignore.
            }
        }
        Ok(bundle)
    }
}

pub fn builtin_key() -> Result<VerifyingKey, BundleError> {
    parse_public_key(BUNDLE_PUBLIC_KEY_HEX)
}

pub fn parse_public_key(hex_str: &str) -> Result<VerifyingKey, BundleError> {
    let bytes = hex_decode(hex_str.trim()).ok_or(BundleError::BadKey)?;
    let arr: [u8; 32] = bytes.try_into().map_err(|_| BundleError::BadKey)?;
    VerifyingKey::from_bytes(&arr).map_err(|_| BundleError::BadKey)
}

pub fn hex_decode(s: &str) -> Option<Vec<u8>> {
    if !s.len().is_multiple_of(2) {
        return None;
    }
    (0..s.len())
        .step_by(2)
        .map(|i| u8::from_str_radix(s.get(i..i + 2)?, 16).ok())
        .collect()
}

pub fn hex_encode(b: &[u8]) -> String {
    b.iter().map(|x| format!("{x:02x}")).collect()
}

#[cfg(test)]
mod tests {
    use super::*;
    use rand::rngs::OsRng;

    fn sample() -> Bundle {
        Bundle {
            created: 1_700_000_000,
            balanced: vec![1, 5, 9],
            strict: vec![2],
            allow: vec![],
            never_allow: vec![7, 8],
        }
    }

    #[test]
    fn roundtrip_unsigned() {
        let b = sample();
        assert_eq!(
            Bundle::decode(&b.encode_unsigned(), false, None).unwrap(),
            b
        );
    }

    #[test]
    fn signature_checked() {
        let key = SigningKey::generate(&mut OsRng);
        let other = SigningKey::generate(&mut OsRng);
        let b = sample();
        let signed = b.encode_signed(&key);
        assert_eq!(
            Bundle::decode(&signed, true, Some(&key.verifying_key())).unwrap(),
            b
        );
        assert_eq!(
            Bundle::decode(&signed, true, Some(&other.verifying_key())),
            Err(BundleError::BadSignature)
        );
        let mut tampered = signed.clone();
        tampered[25] ^= 1;
        assert_eq!(
            Bundle::decode(&tampered, true, Some(&key.verifying_key())),
            Err(BundleError::BadSignature)
        );
    }

    #[test]
    fn rejects_garbage() {
        assert_eq!(
            Bundle::decode(b"nope", false, None),
            Err(BundleError::TooShort)
        );
        let mut b = sample().encode_unsigned();
        b[0] = b'X';
        assert_eq!(Bundle::decode(&b, false, None), Err(BundleError::BadMagic));
        let b = sample().encode_unsigned();
        assert_eq!(
            Bundle::decode(&b[..b.len() - 3], false, None),
            Err(BundleError::Truncated)
        );
    }

    #[test]
    fn empty_bundle_from_android_fallback() {
        // Mirrors EMPTY_BUNDLE in android/.../data/Engine.kt.
        let raw = [
            b'T', b'R', b'T', b'B', 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
        ];
        assert_eq!(
            Bundle::decode(&raw, false, None).unwrap(),
            Bundle::default()
        );
    }

    #[test]
    fn builtin_key_parses() {
        builtin_key().expect("keys/bundle_signing.pub must hold a valid hex ed25519 key");
    }
}
