//! secp256k1 signatures (the curve of Bitcoin), verified with libsecp256k1, Bitcoin Core's
//! library (through the `secp256k1` crate).
//!
//! `sqlchain_exec.verify_secp256k1(public_key, message, signature)` checks an ECDSA signature of
//! sha256(message); the chain calls it through `sqlchain.verify_signature`, which is also what
//! account SQL calls. It accepts:
//! - the public key: 33 bytes compressed (0x02 or 0x03, x) or 64 bytes uncompressed (x, y), a
//!   point of the curve;
//! - the signature: r, its first 32 bytes, and s, the rest read as one big-endian number, with
//!   1 <= r, s < n;
//! - high s as well as low s. libsecp256k1 only accepts low s (s <= n/2, BIP 62/146): a high s is
//!   replaced by n - s first, which verifies exactly when s does (R becomes -R, same x).
//!
//! Malformed input gives false, never an error.

use pgrx::prelude::*;
use secp256k1::{ecdsa::Signature, Message, PublicKey, SECP256K1};
use sha2::{Digest, Sha256};

#[pg_extern(immutable, parallel_safe)]
fn verify_secp256k1(public_key: &[u8], message: &[u8], signature: &[u8]) -> bool {
    verify(public_key, &Sha256::digest(message).into(), signature)
}

/// Is `signature` a signature of `message_hash` by `public_key`?
fn verify(public_key: &[u8], message_hash: &[u8; 32], signature: &[u8]) -> bool {
    let key = match public_key.len() {
        33 => PublicKey::from_slice(public_key),
        64 => {
            let mut sec1 = [0u8; 65];
            sec1[0] = 0x04;
            sec1[1..].copy_from_slice(public_key);
            PublicKey::from_slice(&sec1)
        }
        _ => return false,
    };
    let Ok(key) = key else { return false };              // not on the curve, or x, y >= p
    let Some(rs) = compact(signature) else { return false };
    if rs[..32] == [0u8; 32] || rs[32..] == [0u8; 32] {
        return false;
    }
    let Ok(mut sig) = Signature::from_compact(&rs) else { return false };   // r or s >= n
    sig.normalize_s();
    SECP256K1.verify_ecdsa(Message::from_digest(*message_hash), &sig, &key).is_ok()
}

/// r || s in 64 bytes, None when s does not fit in 32 bytes (it is then >= n).
fn compact(signature: &[u8]) -> Option<[u8; 64]> {
    if signature.len() < 32 {
        return None;
    }
    let (r, s) = signature.split_at(32);
    let s = &s[s.iter().take_while(|&&b| b == 0).count()..];
    if s.len() > 32 {
        return None;
    }
    let mut rs = [0u8; 64];
    rs[..32].copy_from_slice(r);
    rs[64 - s.len()..].copy_from_slice(s);
    Some(rs)
}
