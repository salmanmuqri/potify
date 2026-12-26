//! Shared data model — the control-surface snapshot (spec §12).

use serde::{Deserialize, Serialize};

use crate::config::Bitrate;

/// Playback status.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum PlayStatus {
    Stopped,
    Playing,
    Paused,
    Buffering,
}

/// Repeat mode.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum RepeatMode {
    Off,
    Context,
    Track,
}

/// A playable item (track or episode).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct Item {
    pub uri: String,
    pub title: String,
    pub artist: String,
    pub album: String,
    pub artwork_url: Option<String>,
    pub duration_ms: u64,
    pub is_episode: bool,
}

/// Restrictions mirrored from `PlayerState.restrictions` (spec §10).
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct Restrictions {
    pub disallow_seeking: bool,
    pub disallow_skipping_next: bool,
    pub disallow_skipping_prev: bool,
    pub disallow_toggling_shuffle: bool,
    pub disallow_toggling_repeat: bool,
}

/// The coalesced snapshot streamed to UIs (spec §12), max 10 Hz.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct PlayerSnapshot {
    pub status: PlayStatus,
    pub item: Option<Item>,
    pub position_ms: u64,
    pub duration_ms: u64,
    pub volume: f32,
    pub shuffle: bool,
    pub repeat: RepeatMode,
    pub queue: Vec<Item>,
    /// The *negotiated* bitrate, not the configured one (spec §2).
    pub quality: Option<Bitrate>,
    pub is_ad: bool,
    pub restrictions: Restrictions,
}

impl Default for PlayerSnapshot {
    fn default() -> Self {
        PlayerSnapshot {
            status: PlayStatus::Stopped,
            item: None,
            position_ms: 0,
            duration_ms: 0,
            volume: 1.0,
            shuffle: false,
            repeat: RepeatMode::Off,
            queue: Vec::new(),
            quality: None,
            is_ad: false,
            restrictions: Restrictions::default(),
        }
    }
}
