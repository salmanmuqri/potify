//! Spotify endpoint URLs and the header set (spec §8).
//!
//! Centralising these keeps the "web-player identity" (spec §1.1) in one place
//! and makes the §18 integration fixtures point at a single surface.

/// The public web-client id, printed in the source of every `open.spotify.com`
/// page (spec §1.3, §7). Borrowed, not spoofed.
pub const CLIENT_ID: &str = "65b708073fc0480ea92a077233ca87bd";

/// User-Agent the browser sends (spec §8).
pub const USER_AGENT: &str = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) \
AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

/// Static discovery/auth endpoints (spec §8).
pub mod base {
    pub const APRESOLVE: &str =
        "https://apresolve.spotify.com/?type=accesspoint&type=dealer&type=spclient";
    pub const LOGIN5: &str = "https://login5.spotify.com/v3/login";
    pub const CLIENT_TOKEN: &str = "https://clienttoken.spotify.com/v1/clienttoken";
    pub const PATHFINDER: &str = "https://api-partner.spotify.com/pathfinder/v1/query";
    pub const WEB_API: &str = "https://api.spotify.com/v1";
}

/// Product flag for the storage-resolve `product` query (spec §8).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Product {
    Free = 0,
    Premium = 1,
}

/// Builder for the host-dependent spclient endpoints (spec §8). `spclient` and
/// `dealer` hosts come from apresolve at startup.
#[derive(Debug, Clone)]
pub struct Endpoints {
    pub spclient: String,
    pub dealer: String,
}

impl Endpoints {
    pub fn dealer_socket(&self, access_token: &str) -> String {
        format!("wss://{}/?access_token={}", self.dealer, access_token)
    }

    pub fn device_register(&self, device_id: &str) -> String {
        format!(
            "https://{}/connect-state/v1/devices/{}",
            self.spclient, device_id
        )
    }

    pub fn peer_command(&self, from: &str, to: &str) -> String {
        format!(
            "https://{}/connect-state/v1/player/command/from/{}/to/{}",
            self.spclient, from, to
        )
    }

    pub fn cluster(&self) -> String {
        format!("https://{}/connect-state/v1/cluster", self.spclient)
    }

    pub fn report_state(&self) -> String {
        format!("https://{}/connect-state/v1/player/state", self.spclient)
    }

    pub fn storage_resolve(
        &self,
        file_id: &str,
        product: Product,
        country: &str,
        fileformat: &str,
    ) -> String {
        format!(
            "https://{}/storage-resolve/v2/files/audio/interactive/{}?product={}&country={}&fileformat={}",
            self.spclient, file_id, product as u8, country, fileformat
        )
    }

    pub fn audio_key(&self, track_gid: &str, file_id: &str) -> String {
        format!(
            "https://{}/melody/v1/key/{}/{}",
            self.spclient, track_gid, file_id
        )
    }

    pub fn lyrics(&self, track_id: &str) -> String {
        format!(
            "https://{}/color-lyrics/v2/track/{}?format=json&vocalRemoval=false&market=from_token",
            self.spclient, track_id
        )
    }
}

/// The header set every spclient call carries (spec §8). Returns owned pairs so
/// the HTTP layer can apply them without borrowing engine internals.
pub fn spclient_headers(
    access_token: &str,
    client_token: &str,
    app_version: &str,
    connection_id: &str,
) -> Vec<(&'static str, String)> {
    vec![
        ("Authorization", format!("Bearer {access_token}")),
        ("client-token", client_token.to_string()),
        ("app-platform", "WebPlayer".to_string()),
        ("spotify-app-version", app_version.to_string()),
        ("User-Agent", USER_AGENT.to_string()),
        ("Origin", "https://open.spotify.com".to_string()),
        ("Referer", "https://open.spotify.com/".to_string()),
        ("Accept-Language", "en".to_string()),
        ("X-Spotify-Connection-Id", connection_id.to_string()),
    ]
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn storage_resolve_url_is_exact() {
        let e = Endpoints {
            spclient: "spclient.example.com".into(),
            dealer: "dealer.example.com".into(),
        };
        let url = e.storage_resolve("FILE123", Product::Free, "US", "OGG_VORBIS_160");
        assert_eq!(
            url,
            "https://spclient.example.com/storage-resolve/v2/files/audio/interactive/FILE123?product=0&country=US&fileformat=OGG_VORBIS_160"
        );
    }

    #[test]
    fn headers_include_web_player_identity() {
        let h = spclient_headers("tok", "ct", "1.2.3", "conn");
        assert!(h
            .iter()
            .any(|(k, v)| *k == "app-platform" && v == "WebPlayer"));
        assert!(h
            .iter()
            .any(|(k, v)| *k == "Origin" && v == "https://open.spotify.com"));
    }
}
