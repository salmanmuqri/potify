//! `spotify-app-version` resolution (spec §8, build correction).
//!
//! The live value is scraped from `open.spotify.com` at startup so the header
//! set matches the current web client. If the scrape fails, we fall back to a
//! pinned floor and **log which set is live** so a drift is visible rather than
//! silent (spec §19 "protos drift / update needed").

/// Pinned fallback floor for `spotify-app-version`. Bumped deliberately; a bump
/// is a code change, never `latest` (spec §0).
pub const PINNED_APP_VERSION: &str = "1.2.52.442.g01234567";

/// Which header set is live, for honest startup logging.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum AppVersionSource {
    /// Scraped live from open.spotify.com.
    Scraped(String),
    /// Scrape failed; using the pinned floor.
    PinnedFallback(String),
}

impl AppVersionSource {
    pub fn value(&self) -> &str {
        match self {
            AppVersionSource::Scraped(v) | AppVersionSource::PinnedFallback(v) => v,
        }
    }
}

/// Extract the app version from an `open.spotify.com` document. The value
/// appears as a JSON field (e.g. `"clientVersion":"1.2.x.y.gdeadbeef"`). Pure so
/// it is unit-testable against a recorded fixture.
pub fn parse_app_version(html: &str) -> Option<String> {
    // Try a few keys the web build has used for the version string.
    for key in ["\"clientVersion\":\"", "spotify-app-version\" content=\""] {
        if let Some(start) = html.find(key) {
            let rest = &html[start + key.len()..];
            if let Some(end) = rest.find('"') {
                let v = &rest[..end];
                if !v.is_empty() {
                    return Some(v.to_string());
                }
            }
        }
    }
    None
}

/// Resolve the version from a possibly-failed scrape, logging which set is live.
pub fn resolve(scraped_html: Option<&str>) -> AppVersionSource {
    match scraped_html.and_then(parse_app_version) {
        Some(v) => {
            tracing::info!(app_version = %v, source = "scraped", "live header set");
            AppVersionSource::Scraped(v)
        }
        None => {
            tracing::warn!(
                app_version = %PINNED_APP_VERSION,
                source = "pinned_fallback",
                "open.spotify.com scrape failed or unrecognized; using pinned app version"
            );
            AppVersionSource::PinnedFallback(PINNED_APP_VERSION.to_string())
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_client_version() {
        let html = r#"...,"clientVersion":"1.2.52.442.gabcdef12",..."#;
        assert_eq!(
            parse_app_version(html).as_deref(),
            Some("1.2.52.442.gabcdef12")
        );
    }

    #[test]
    fn parses_meta_tag() {
        let html = r#"<meta name="spotify-app-version" content="1.2.60.100.gdeadbeef">"#;
        assert_eq!(
            parse_app_version(html).as_deref(),
            Some("1.2.60.100.gdeadbeef")
        );
    }

    #[test]
    fn falls_back_when_unrecognized() {
        let src = resolve(Some("<html>no version here</html>"));
        assert_eq!(
            src,
            AppVersionSource::PinnedFallback(PINNED_APP_VERSION.into())
        );
        assert_eq!(src.value(), PINNED_APP_VERSION);
    }

    #[test]
    fn falls_back_when_scrape_absent() {
        assert!(matches!(resolve(None), AppVersionSource::PinnedFallback(_)));
    }
}
