//! Audio decryption (spec §11: "decrypt in memory").
//!
//! Spotify serves interactive audio as Ogg Vorbis encrypted with AES-128 in CTR
//! mode. The key comes from the `melody/v1/key` endpoint (spec §8); the IV is a
//! fixed nonce incremented per 16-byte block. This module performs the real
//! transform, so the `fixtures/` round-trip test (synthesized Ogg + stub key,
//! per the build correction) verifies the actual decrypt path rather than a toy.

use aes::cipher::{KeyIvInit, StreamCipher};

type Aes128Ctr = ctr::Ctr128BE<aes::Aes128>;

/// Spotify's fixed audio IV (the well-known librespot constant).
pub const AUDIO_AES_IV: [u8; 16] = [
    0x72, 0xe0, 0x67, 0xfb, 0xdd, 0xcb, 0xcf, 0x77, 0xeb, 0xe8, 0xbc, 0x64, 0x3f, 0x63, 0x0d, 0x93,
];

/// Decrypt (or, symmetrically, encrypt) `data` in place with a 16-byte key and
/// the given 16-byte IV, starting at `block_offset` (CTR is seekable, which is
/// what makes mid-stream seeks cheap — spec §11 cache/seek).
pub fn aes_ctr_apply(key: &[u8; 16], iv: &[u8; 16], block_offset: u64, data: &mut [u8]) {
    let mut iv = *iv;
    add_to_iv(&mut iv, block_offset);
    let mut cipher = Aes128Ctr::new(key.into(), (&iv).into());
    cipher.apply_keystream(data);
}

/// CTR is symmetric; expose a named alias for clarity at call sites.
#[inline]
pub fn decrypt(key: &[u8; 16], iv: &[u8; 16], block_offset: u64, data: &mut [u8]) {
    aes_ctr_apply(key, iv, block_offset, data);
}

/// Advance a big-endian 128-bit counter IV by `blocks`.
fn add_to_iv(iv: &mut [u8; 16], blocks: u64) {
    let cur = u128::from_be_bytes(*iv).wrapping_add(blocks as u128);
    *iv = cur.to_be_bytes();
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ctr_round_trip_with_stub_key() {
        let key = [0x11u8; 16];
        let mut buf = b"spotifyre synthesized ogg payload".to_vec();
        let orig = buf.clone();
        // "Encrypt" then "decrypt" with the same stub key -> identity (CTR).
        aes_ctr_apply(&key, &AUDIO_AES_IV, 0, &mut buf);
        assert_ne!(buf, orig, "ciphertext must differ from plaintext");
        aes_ctr_apply(&key, &AUDIO_AES_IV, 0, &mut buf);
        assert_eq!(buf, orig, "decrypt(encrypt(x)) == x");
    }

    #[test]
    fn block_offset_matches_contiguous_stream() {
        // Decrypting block 1 directly equals decrypting from 0 and taking bytes 16.. .
        let key = [0x22u8; 16];
        let mut full = vec![0xABu8; 32];
        let mut tail = full[16..].to_vec();
        aes_ctr_apply(&key, &AUDIO_AES_IV, 0, &mut full);
        aes_ctr_apply(&key, &AUDIO_AES_IV, 1, &mut tail);
        assert_eq!(&full[16..], &tail[..]);
    }
}
