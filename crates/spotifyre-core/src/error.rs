//! Error types for the Spotifyre engine (spec §21: `thiserror`, no `unwrap`).

use thiserror::Error;

/// Top-level engine error.
#[derive(Debug, Error)]
pub enum Error {
    #[error("authentication failed: {0}")]
    Auth(String),

    #[error("session not established")]
    NoSession,

    #[error("http error: {0}")]
    Http(String),

    #[error("protocol drift: {0} (an app update is likely needed)")]
    ProtocolDrift(String),

    #[error("audio pipeline error: {0}")]
    Audio(String),

    #[error("cache error: {0}")]
    Cache(String),

    #[error("invalid Spotify URI: {0}")]
    InvalidUri(String),

    #[error("serialization error: {0}")]
    Serde(#[from] serde_json::Error),

    #[error("io error: {0}")]
    Io(#[from] std::io::Error),
}

/// Engine result alias.
pub type Result<T> = std::result::Result<T, Error>;
