//! FFI binding surface (spec §4, §12).
//!
//! The in-process uniffi bridge for the macOS (SwiftUI) and Android (Compose)
//! apps. The full `uniffi::udl`/proc-macro scaffolding is wired in M4/M6 when
//! the apps land; this crate currently exposes the typed control surface
//! (spec §12) over the core engine so the shape is fixed and testable now.
#![forbid(unsafe_code)]

use spotifyre_core::model::PlayerSnapshot;

/// The control-surface verbs the apps call (spec §12). Kept as a trait so the
/// uniffi object can be generated against a stable contract.
pub trait ControlSurface {
    // auth
    fn login(&self) -> spotifyre_core::Result<()>;
    fn logout(&self) -> spotifyre_core::Result<()>;

    // transport
    fn play_track(&self, uri: &str) -> spotifyre_core::Result<()>;
    fn pause(&self) -> spotifyre_core::Result<()>;
    fn resume(&self) -> spotifyre_core::Result<()>;
    fn seek(&self, position_ms: u64) -> spotifyre_core::Result<()>;
    fn next(&self) -> spotifyre_core::Result<()>;
    fn previous(&self) -> spotifyre_core::Result<()>;

    // state
    fn snapshot(&self) -> PlayerSnapshot;
}

/// JSON encoding of a snapshot for simple FFI transport until uniffi records land.
pub fn snapshot_json(s: &PlayerSnapshot) -> spotifyre_core::Result<String> {
    Ok(serde_json::to_string(s)?)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn snapshot_serializes() {
        let s = PlayerSnapshot::default();
        let j = snapshot_json(&s).unwrap();
        assert!(j.contains("\"status\""));
    }
}
