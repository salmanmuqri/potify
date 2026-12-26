//! Quality negotiation (spec §10, corrected for free-only).
//!
//! `product` comes from the session and **defaults to Free (0) until confirmed**
//! — never hardcoded Premium, or we request 320 URLs that will not decode.
//! A 320 (or any) resolve failure degrades **silently** down 320→160→96; it is
//! not an error. The UI shows the negotiated rate and must never show 320 on a
//! free account.

use crate::config::Bitrate;
use crate::session::Tier;

/// Resolve outcome for one `fileformat` attempt.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ResolveOutcome {
    /// Got a playable file id / CDN url at this bitrate.
    Ok,
    /// Non-200 (or missing file for this format): degrade, do not throw.
    Unavailable,
}

/// Walks the fallback chain from `requested`, calling `attempt` for each rung,
/// returning the first bitrate that resolves. Returns `None` only if every rung
/// is unavailable. Pure: the HTTP call is injected so this is unit-testable.
pub fn negotiate<F>(requested: Bitrate, mut attempt: F) -> Option<Bitrate>
where
    F: FnMut(Bitrate) -> ResolveOutcome,
{
    let mut rung = Some(requested);
    while let Some(b) = rung {
        match attempt(b) {
            ResolveOutcome::Ok => return Some(b),
            ResolveOutcome::Unavailable => rung = b.fallback(),
        }
    }
    None
}

/// The ceiling actually permitted for a tier. Free is capped at 160 regardless
/// of request (spec §2); this prevents even *requesting* a 320 url on free.
pub fn ceiling_for(tier: Tier, requested: Bitrate) -> Bitrate {
    match tier {
        Tier::Premium => requested,
        Tier::Free => match requested {
            Bitrate::Kbps320 => Bitrate::Kbps160,
            other => other,
        },
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn free_tier_never_requests_320() {
        assert_eq!(ceiling_for(Tier::Free, Bitrate::Kbps320), Bitrate::Kbps160);
        assert_eq!(ceiling_for(Tier::Free, Bitrate::Kbps160), Bitrate::Kbps160);
    }

    #[test]
    fn premium_keeps_request() {
        assert_eq!(
            ceiling_for(Tier::Premium, Bitrate::Kbps320),
            Bitrate::Kbps320
        );
    }

    #[test]
    fn degrades_silently_down_the_chain() {
        // 320 and 160 unavailable, 96 ok -> returns 96, no panic/error.
        let got = negotiate(Bitrate::Kbps320, |b| match b {
            Bitrate::Kbps96 => ResolveOutcome::Ok,
            _ => ResolveOutcome::Unavailable,
        });
        assert_eq!(got, Some(Bitrate::Kbps96));
    }

    #[test]
    fn all_unavailable_returns_none_not_error() {
        let got = negotiate(Bitrate::Kbps160, |_| ResolveOutcome::Unavailable);
        assert_eq!(got, None);
    }
}
