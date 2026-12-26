//! Player binding seam (spec §4).
//!
//! Spotifyre holds the librespot `Player` handle in-process (spec §4: library
//! crates, not a spawned binary). The concrete librespot-backed impl lives
//! behind this trait so the engine, the ad machine, and the §18 unit tests
//! compile and run without a live session. The vendored librespot player is
//! adapted to `Player` at the FFI/binding layer — see `docs/decisions.md`.

use crate::error::Result;

/// Events emitted by the underlying player (mirrors librespot `PlayerEvent`).
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum PlayerEvent {
    TrackChanged {
        uri: String,
        is_ad: bool,
        duration_ms: u64,
    },
    EndOfTrack {
        uri: String,
    },
    Playing {
        position_ms: u64,
    },
    Paused {
        position_ms: u64,
    },
    Stopped,
}

/// Commands the engine issues to the player.
pub trait Player: Send + Sync {
    fn load(&self, uri: &str, start_playing: bool) -> Result<()>;
    fn play(&self) -> Result<()>;
    fn pause(&self) -> Result<()>;
    fn seek(&self, position_ms: u64) -> Result<()>;
    fn next(&self) -> Result<()>;
    fn previous(&self) -> Result<()>;
    /// Set output volume 0.0..=1.0. Used by the ad engine's mute/restore.
    fn set_volume(&self, volume: f32) -> Result<()>;
}

/// A no-op player for tests and the CLI's offline paths. Records nothing;
/// every call succeeds. (The CLI uses the real binding for `play`.)
#[derive(Debug, Default)]
pub struct NoopPlayer;

impl Player for NoopPlayer {
    fn load(&self, _uri: &str, _start_playing: bool) -> Result<()> {
        Ok(())
    }
    fn play(&self) -> Result<()> {
        Ok(())
    }
    fn pause(&self) -> Result<()> {
        Ok(())
    }
    fn seek(&self, _position_ms: u64) -> Result<()> {
        Ok(())
    }
    fn next(&self) -> Result<()> {
        Ok(())
    }
    fn previous(&self) -> Result<()> {
        Ok(())
    }
    fn set_volume(&self, _volume: f32) -> Result<()> {
        Ok(())
    }
}
