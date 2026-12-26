//! Token persistence + refresh policy (spec §7).
//!
//! The live OAuth/PKCE exchange is performed by `librespot-oauth` at the binding
//! layer (the CLI, and later the app Keychain flow); this module owns the
//! persisted token shape, its on-disk location, and the refresh-timing policy
//! (refresh at 80% of lifetime, spec §7). Kept free of librespot so it stays
//! pure and unit-testable.

use std::path::PathBuf;
use std::time::{SystemTime, UNIX_EPOCH};

use serde::{Deserialize, Serialize};

use crate::error::{Error, Result};

/// Persisted OAuth tokens. Mirrors the useful fields of an `OAuthToken`, but
/// with a serializable absolute expiry (Unix seconds) instead of an `Instant`.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TokenFile {
    pub access_token: String,
    pub refresh_token: String,
    /// Unix seconds when the access token was obtained.
    pub obtained_unix: u64,
    /// Lifetime of the access token in seconds.
    pub expires_in_secs: u64,
    pub token_type: String,
    pub scopes: Vec<String>,
}

impl TokenFile {
    pub fn new(
        access_token: String,
        refresh_token: String,
        expires_in_secs: u64,
        token_type: String,
        scopes: Vec<String>,
    ) -> Self {
        TokenFile {
            access_token,
            refresh_token,
            obtained_unix: now_unix(),
            expires_in_secs,
            token_type,
            scopes,
        }
    }

    /// Absolute expiry, Unix seconds.
    pub fn expires_at_unix(&self) -> u64 {
        self.obtained_unix + self.expires_in_secs
    }

    /// Refresh at 80% of lifetime (spec §7): true once 80% has elapsed.
    pub fn needs_refresh(&self, now: u64) -> bool {
        let threshold = self.obtained_unix + (self.expires_in_secs * 4) / 5;
        now >= threshold
    }

    pub fn is_expired(&self, now: u64) -> bool {
        now >= self.expires_at_unix()
    }
}

/// Directory for persisted credentials. macOS: `~/Library/Application
/// Support/Spotifyre` (spec §7, §11). Overridable via `SPOTIFYRE_HOME`.
pub fn creds_dir() -> Result<PathBuf> {
    if let Ok(dir) = std::env::var("SPOTIFYRE_HOME") {
        return Ok(PathBuf::from(dir));
    }
    let home = std::env::var("HOME").map_err(|_| Error::Auth("HOME not set".into()))?;
    Ok(PathBuf::from(home)
        .join("Library")
        .join("Application Support")
        .join("Spotifyre"))
}

pub fn creds_path() -> Result<PathBuf> {
    Ok(creds_dir()?.join("credentials.json"))
}

/// Persist tokens to `credentials.json` (0600). The macOS app stores these in
/// the Keychain instead (spec §7); the CLI uses a file.
pub fn save(tokens: &TokenFile) -> Result<PathBuf> {
    let dir = creds_dir()?;
    std::fs::create_dir_all(&dir)?;
    let path = dir.join("credentials.json");
    let json = serde_json::to_string_pretty(tokens)?;
    std::fs::write(&path, json)?;
    restrict_permissions(&path);
    Ok(path)
}

pub fn load() -> Result<TokenFile> {
    let path = creds_path()?;
    let data = std::fs::read_to_string(&path)?;
    Ok(serde_json::from_str(&data)?)
}

#[cfg(unix)]
fn restrict_permissions(path: &std::path::Path) {
    use std::os::unix::fs::PermissionsExt;
    let _ = std::fs::set_permissions(path, std::fs::Permissions::from_mode(0o600));
}

#[cfg(not(unix))]
fn restrict_permissions(_path: &std::path::Path) {}

fn now_unix() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn token(expires: u64) -> TokenFile {
        TokenFile {
            access_token: "a".into(),
            refresh_token: "r".into(),
            obtained_unix: 1000,
            expires_in_secs: expires,
            token_type: "Bearer".into(),
            scopes: vec!["streaming".into()],
        }
    }

    #[test]
    fn refresh_at_80_percent() {
        let t = token(3600); // obtained at 1000, expires at 4600
        assert!(!t.needs_refresh(1000 + 2879)); // < 80% (2880s)
        assert!(t.needs_refresh(1000 + 2880)); // == 80%
        assert!(!t.is_expired(1000 + 3599));
        assert!(t.is_expired(1000 + 3600));
    }

    #[test]
    fn round_trips_to_disk() {
        let dir = std::env::temp_dir().join(format!("spotifyre-test-{}", std::process::id()));
        std::env::set_var("SPOTIFYRE_HOME", &dir);
        let t = token(3600);
        let path = save(&t).expect("save");
        assert!(path.exists());
        let loaded = load().expect("load");
        assert_eq!(loaded.access_token, "a");
        std::fs::remove_dir_all(&dir).ok();
        std::env::remove_var("SPOTIFYRE_HOME");
    }
}
