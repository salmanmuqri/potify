//! Session + device identity (spec §7).
//!
//! The live auth flow (PKCE via librespot's OAuth path, `sp_dc` fallback,
//! refresh at 80% of lifetime) is wired at the librespot binding seam — see
//! `docs/decisions.md`. This module owns the stable, testable identity bits:
//! the device id, name, type, and the persisted credential shape.

use rand::Rng;
use serde::{Deserialize, Serialize};

use crate::endpoints::Product;

/// Device class we declare to Connect (spec §7).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum DeviceType {
    Computer,
    Smartphone,
}

impl DeviceType {
    pub fn as_str(self) -> &'static str {
        match self {
            DeviceType::Computer => "Computer",
            DeviceType::Smartphone => "Smartphone",
        }
    }
}

/// Generate the 40-hex `device_id` (spec §7). Generated once, then persisted
/// and never regenerated — the caller is responsible for persistence.
pub fn generate_device_id() -> String {
    let mut rng = rand::thread_rng();
    let bytes: [u8; 20] = rng.gen();
    hex::encode(bytes)
}

/// Load the persisted `device_id`, generating and saving one on first use
/// (spec §7: generated once, persisted, never regenerated). Stored next to the
/// credentials (see [`crate::auth::creds_dir`]).
pub fn persistent_device_id() -> crate::Result<String> {
    let path = crate::auth::creds_dir()?.join("device_id");
    if let Ok(existing) = std::fs::read_to_string(&path) {
        let trimmed = existing.trim();
        if trimmed.len() == 40 && trimmed.chars().all(|c| c.is_ascii_hexdigit()) {
            return Ok(trimmed.to_string());
        }
    }
    let id = generate_device_id();
    if let Some(dir) = path.parent() {
        std::fs::create_dir_all(dir)?;
    }
    std::fs::write(&path, &id)?;
    Ok(id)
}

/// Stable device identity (spec §7).
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DeviceIdentity {
    pub device_id: String,
    pub device_name: String,
    pub device_type: DeviceType,
}

impl DeviceIdentity {
    /// Build identity for this host. `label` is the hostname (macOS) or model
    /// (Android); naming follows `Spotifyre ({label})` (spec §7).
    pub fn new(device_id: String, device_type: DeviceType, label: &str) -> Self {
        DeviceIdentity {
            device_id,
            device_name: format!("Spotifyre ({label})"),
            device_type,
        }
    }
}

/// Persisted credentials (spec §7). Stored in the Keychain / EncryptedSharedPrefs
/// by the platform layer; this is the serialised shape.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Credentials {
    pub username: String,
    /// Reusable auth blob from librespot's OAuth/credentials cache.
    pub auth_data: String,
    pub auth_type: i32,
}

/// Account tier, detected via session product (spec §10).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum Tier {
    Free,
    Premium,
}

impl Tier {
    pub fn product(self) -> Product {
        match self {
            Tier::Free => Product::Free,
            Tier::Premium => Product::Premium,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn device_id_is_40_hex() {
        let id = generate_device_id();
        assert_eq!(id.len(), 40);
        assert!(id.chars().all(|c| c.is_ascii_hexdigit()));
    }

    #[test]
    fn device_name_format() {
        let d = DeviceIdentity::new("a".repeat(40), DeviceType::Computer, "mymac");
        assert_eq!(d.device_name, "Spotifyre (mymac)");
        assert_eq!(d.device_type.as_str(), "Computer");
    }
}
