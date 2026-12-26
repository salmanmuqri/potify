//! Engine configuration (spec §9 ad config, §10 quality, §11 cache).

use serde::{Deserialize, Serialize};

/// Audio bitrate request ladder (spec §8 `fileformat`, §10 quality).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum Bitrate {
    /// `OGG_VORBIS_96`
    Kbps96,
    /// `OGG_VORBIS_160` — free-tier ceiling (spec §2).
    Kbps160,
    /// `OGG_VORBIS_320` — premium only (spec §10).
    Kbps320,
}

impl Bitrate {
    /// The `fileformat` query value for the storage-resolve endpoint (spec §8).
    pub fn fileformat(self) -> &'static str {
        match self {
            Bitrate::Kbps96 => "OGG_VORBIS_96",
            Bitrate::Kbps160 => "OGG_VORBIS_160",
            Bitrate::Kbps320 => "OGG_VORBIS_320",
        }
    }

    /// Nominal kbps for UI display of the *negotiated* rate (spec §2, §10).
    pub fn kbps(self) -> u32 {
        match self {
            Bitrate::Kbps96 => 96,
            Bitrate::Kbps160 => 160,
            Bitrate::Kbps320 => 320,
        }
    }

    /// Fallback chain 320 -> 160 -> 96 (spec §8).
    pub fn fallback(self) -> Option<Bitrate> {
        match self {
            Bitrate::Kbps320 => Some(Bitrate::Kbps160),
            Bitrate::Kbps160 => Some(Bitrate::Kbps96),
            Bitrate::Kbps96 => None,
        }
    }
}

/// Ad-skip engine config (spec §9).
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AdConfig {
    pub enabled: bool,
    pub tail_ms: u64,
    pub mute: bool,
    pub min_dwell_ms: u64,
    pub max_consecutive: u32,
}

impl Default for AdConfig {
    fn default() -> Self {
        // Spec §9 defaults.
        AdConfig {
            enabled: true,
            tail_ms: 250,
            mute: true,
            min_dwell_ms: 300,
            max_consecutive: 20,
        }
    }
}

/// Cache config (spec §11).
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct CacheConfig {
    pub enabled: bool,
    /// Max bytes; default 8 GiB (spec §11).
    pub max_bytes: u64,
}

impl Default for CacheConfig {
    fn default() -> Self {
        CacheConfig {
            enabled: true,
            max_bytes: 8 * 1024 * 1024 * 1024,
        }
    }
}

/// Top-level engine config.
#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct EngineConfig {
    pub ads: AdConfig,
    pub cache: CacheConfig,
    /// Requested bitrate ceiling; the engine walks the fallback chain (spec §10).
    #[serde(default = "default_bitrate")]
    pub requested_bitrate: BitrateSetting,
}

/// Wrapper so `requested_bitrate` has a serde default without impl on `Bitrate`.
#[derive(Debug, Clone, Copy, Serialize, Deserialize)]
pub struct BitrateSetting(pub Bitrate);

impl Default for BitrateSetting {
    fn default() -> Self {
        BitrateSetting(Bitrate::Kbps320)
    }
}

fn default_bitrate() -> BitrateSetting {
    BitrateSetting::default()
}
