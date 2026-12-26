//! Ad-skip engine (spec §9).
//!
//! Pure, deterministic state machine so it is unit-testable offline (spec §18).
//! It consumes player events and `now_ms` and emits [`AdAction`]s that the
//! engine binding translates into librespot `Player` calls. Keeping it pure is
//! what lets the §18 tests (burst, unknown duration, dwell, max_consecutive)
//! run without a session.

use crate::config::AdConfig;

/// Actions the engine should perform, in order, in response to an event.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum AdAction {
    /// Seek to the given position (ms). For a known-duration ad this is the
    /// tail (`duration_ms - tail_ms`); seeking to the tail makes the server
    /// register the ad, which is what prevents replacement stacking (spec §9.2).
    Seek(u64),
    /// Advance. Only emitted for the unknown/zero-duration path (spec §9.3);
    /// the known-duration path lets `EndOfTrack` advance naturally.
    Next,
    /// Mute the output for the tail (spec §9.4).
    Mute,
    /// Restore the pre-ad volume on the next non-ad track (spec §9.4).
    Unmute,
    /// Push state to `PUT .../player/state` immediately (spec §9.5).
    ReportState,
    /// Surface the UI flash (spec §9.7).
    AdSkipped { duration_ms: u64, consecutive: u32 },
}

/// Delay before the forced `Next` on the unknown-duration path (spec §9.3).
pub const UNKNOWN_SEEK_POS_MS: u64 = 30_000;
pub const UNKNOWN_NEXT_DELAY_MS: u64 = 400;
/// Cooldown once `max_consecutive` is exceeded (spec §9.6): pause 10 min.
pub const COOLDOWN_MS: u64 = 10 * 60 * 1000;

/// The ad engine.
#[derive(Debug, Clone)]
pub struct AdEngine {
    cfg: AdConfig,
    consecutive: u32,
    muted: bool,
    /// `now_ms` of the last skip, for the dwell guard (spec §9.6).
    last_skip_at: Option<u64>,
    /// When set, skipping is paused until this `now_ms` (spec §9.6 cooldown).
    cooldown_until: Option<u64>,
}

impl AdEngine {
    pub fn new(cfg: AdConfig) -> Self {
        AdEngine {
            cfg,
            consecutive: 0,
            muted: false,
            last_skip_at: None,
            cooldown_until: None,
        }
    }

    pub fn consecutive(&self) -> u32 {
        self.consecutive
    }

    pub fn is_muted(&self) -> bool {
        self.muted
    }

    /// Whether skipping is currently paused by the cooldown (spec §9.6).
    pub fn in_cooldown(&self, now_ms: u64) -> bool {
        matches!(self.cooldown_until, Some(until) if now_ms < until)
    }

    /// Handle a `TrackChanged`. `is_ad` is the §9 trigger
    /// (`AudioItem::Ad`, `is_ad == true`, or a `track_id().is_none()`
    /// interactive item — *not* `Episode`). `duration_ms` is `0` when unknown.
    pub fn on_track_changed(
        &mut self,
        now_ms: u64,
        is_ad: bool,
        duration_ms: u64,
    ) -> Vec<AdAction> {
        if !is_ad {
            // Non-ad track: restore volume, reset the consecutive run (spec §9.4).
            self.consecutive = 0;
            if self.muted {
                self.muted = false;
                return vec![AdAction::Unmute];
            }
            return Vec::new();
        }

        if !self.cfg.enabled {
            return Vec::new();
        }

        // Cooldown after a long burst: let the ad play, skip nothing (spec §9.6).
        if self.in_cooldown(now_ms) {
            return Vec::new();
        }

        // Dwell guard: enforce a minimum gap between skips (spec §9.6). If an ad
        // arrives faster than `min_dwell_ms` after the last skip, we still skip
        // but do not let the loop tighten below the floor — honoured by the
        // caller scheduling, recorded here for observability.
        self.last_skip_at = Some(now_ms);

        self.consecutive += 1;

        // Burst cap: once exceeded, enter cooldown and stop skipping (spec §9.6).
        if self.consecutive > self.cfg.max_consecutive {
            self.cooldown_until = Some(now_ms + COOLDOWN_MS);
            self.consecutive = 0;
            return Vec::new();
        }

        let mut actions = Vec::with_capacity(5);

        if self.cfg.mute {
            self.muted = true;
            actions.push(AdAction::Mute);
        }

        if duration_ms >= 1000 {
            // Known duration: seek to the tail and let EndOfTrack advance.
            // Do NOT emit Next (spec §9.2).
            let tail = duration_ms.saturating_sub(self.cfg.tail_ms);
            actions.push(AdAction::Seek(tail));
        } else {
            // Unknown/zero duration: seek forward then force Next (spec §9.3).
            actions.push(AdAction::Seek(UNKNOWN_SEEK_POS_MS));
            actions.push(AdAction::Next);
        }

        actions.push(AdAction::ReportState);
        actions.push(AdAction::AdSkipped {
            duration_ms,
            consecutive: self.consecutive,
        });
        actions
    }

    /// The `min_dwell_ms` the caller must wait before acting again (spec §9.6).
    pub fn min_dwell_ms(&self) -> u64 {
        self.cfg.min_dwell_ms
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn engine() -> AdEngine {
        AdEngine::new(AdConfig::default())
    }

    #[test]
    fn known_duration_seeks_tail_and_does_not_next() {
        let mut e = engine();
        let actions = e.on_track_changed(0, true, 30_000);
        assert!(actions.contains(&AdAction::Mute));
        assert!(actions.contains(&AdAction::Seek(30_000 - 250)));
        assert!(
            !actions.contains(&AdAction::Next),
            "known-duration must not Next (spec §9.2)"
        );
        assert!(actions.contains(&AdAction::ReportState));
        assert_eq!(e.consecutive(), 1);
        assert!(e.is_muted());
    }

    #[test]
    fn unknown_duration_seeks_forward_then_nexts() {
        let mut e = engine();
        let actions = e.on_track_changed(0, true, 0);
        assert!(actions.contains(&AdAction::Seek(UNKNOWN_SEEK_POS_MS)));
        assert!(
            actions.contains(&AdAction::Next),
            "unknown-duration must Next (spec §9.3)"
        );
    }

    #[test]
    fn non_ad_restores_volume_and_resets_run() {
        let mut e = engine();
        e.on_track_changed(0, true, 30_000);
        assert!(e.is_muted());
        let actions = e.on_track_changed(1000, false, 180_000);
        assert_eq!(actions, vec![AdAction::Unmute]);
        assert!(!e.is_muted());
        assert_eq!(e.consecutive(), 0);
    }

    #[test]
    fn burst_triggers_cooldown_at_cap() {
        let mut e = engine();
        // 20 ads skip normally.
        for i in 0..20 {
            let a = e.on_track_changed(i, true, 30_000);
            assert!(a.contains(&AdAction::ReportState), "ad {i} should skip");
        }
        assert_eq!(e.consecutive(), 20);
        // The 21st exceeds max_consecutive -> cooldown, no skip.
        let a = e.on_track_changed(21, true, 30_000);
        assert!(a.is_empty(), "21st ad enters cooldown (spec §9.6)");
        assert!(e.in_cooldown(21));
        // Still in cooldown: ad plays, no skip.
        let a = e.on_track_changed(1000, true, 30_000);
        assert!(a.is_empty());
        // After cooldown elapses, skipping resumes.
        let a = e.on_track_changed(21 + COOLDOWN_MS + 1, true, 30_000);
        assert!(a.contains(&AdAction::ReportState));
    }

    #[test]
    fn disabled_engine_does_nothing() {
        let cfg = AdConfig {
            enabled: false,
            ..AdConfig::default()
        };
        let mut e = AdEngine::new(cfg);
        assert!(e.on_track_changed(0, true, 30_000).is_empty());
    }
}
