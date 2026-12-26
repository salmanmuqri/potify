//! The engine: wires the ad machine to a `Player` and owns tier policy.
//!
//! Free-first (per the build correction): tier defaults to [`Tier::Free`] until
//! the session confirms otherwise. On Premium the ad engine is disabled (there
//! are no ads to skip). A debug override can force the Premium flag so that
//! branch is exercised rather than dead — it is marked **unverified** in
//! `docs/decisions.md`.

use crate::ads::{AdAction, AdEngine};
use crate::config::{Bitrate, EngineConfig};
use crate::player::Player;
use crate::quality::ceiling_for;
use crate::session::Tier;

/// How the active tier was arrived at — surfaced for honest UI/logging.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TierSource {
    /// Default before the session confirms (spec correction: never assume Premium).
    DefaultFree,
    /// Read from the session `product`.
    Session,
    /// Forced via debug override (unverified Premium branch).
    DebugOverride,
}

pub struct Engine<P: Player> {
    cfg: EngineConfig,
    ads: AdEngine,
    player: P,
    tier: Tier,
    tier_source: TierSource,
}

impl<P: Player> Engine<P> {
    pub fn new(cfg: EngineConfig, player: P) -> Self {
        let ads = AdEngine::new(cfg.ads.clone());
        Engine {
            cfg,
            ads,
            player,
            // Correction: default Free until the session says otherwise.
            tier: Tier::Free,
            tier_source: TierSource::DefaultFree,
        }
    }

    pub fn tier(&self) -> Tier {
        self.tier
    }

    pub fn tier_source(&self) -> TierSource {
        self.tier_source
    }

    /// Apply the tier learned from the session `product` flag (spec §10).
    pub fn set_tier_from_session(&mut self, tier: Tier) {
        self.tier = tier;
        self.tier_source = TierSource::Session;
    }

    /// Debug-only: force Premium to exercise the untested branch.
    pub fn debug_force_tier(&mut self, tier: Tier) {
        self.tier = tier;
        self.tier_source = TierSource::DebugOverride;
    }

    /// Whether the ad engine should run: enabled in config **and** Free tier.
    pub fn ads_active(&self) -> bool {
        self.cfg.ads.enabled && self.tier == Tier::Free
    }

    /// The bitrate ceiling we may even request, given the tier (never 320 on Free).
    pub fn request_ceiling(&self) -> Bitrate {
        ceiling_for(self.tier, self.cfg.requested_bitrate.0)
    }

    /// Feed a `TrackChanged` to the ad machine and perform the actions on the
    /// player. No-op on Premium. Returns the actions for the UI/logging.
    pub fn handle_track_changed(
        &mut self,
        now_ms: u64,
        is_ad: bool,
        duration_ms: u64,
    ) -> Vec<AdAction> {
        if !self.ads_active() {
            return Vec::new();
        }
        let actions = self.ads.on_track_changed(now_ms, is_ad, duration_ms);
        for action in &actions {
            match action {
                AdAction::Seek(pos) => {
                    let _ = self.player.seek(*pos);
                }
                AdAction::Next => {
                    let _ = self.player.next();
                }
                AdAction::Mute => {
                    let _ = self.player.set_volume(0.0);
                }
                AdAction::Unmute => {
                    let _ = self.player.set_volume(self.cfg_volume());
                }
                // ReportState / AdSkipped are handled by the connect + UI layers.
                AdAction::ReportState | AdAction::AdSkipped { .. } => {}
            }
        }
        actions
    }

    fn cfg_volume(&self) -> f32 {
        1.0
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::player::NoopPlayer;

    #[test]
    fn free_default_runs_ads() {
        let e = Engine::new(EngineConfig::default(), NoopPlayer);
        assert_eq!(e.tier_source(), TierSource::DefaultFree);
        assert!(e.ads_active());
        assert_eq!(e.request_ceiling(), Bitrate::Kbps160);
    }

    #[test]
    fn premium_disables_ads_and_allows_320() {
        let mut e = Engine::new(EngineConfig::default(), NoopPlayer);
        e.debug_force_tier(Tier::Premium);
        assert!(!e.ads_active());
        assert_eq!(e.request_ceiling(), Bitrate::Kbps320);
        assert!(e.handle_track_changed(0, true, 30_000).is_empty());
    }
}
