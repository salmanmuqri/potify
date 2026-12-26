//! Fixture-proxy test (spec §18): replay recorded §8 endpoint fixtures offline
//! so the request builders stay byte-exact without a live account.
//!
//! Marked `#[ignore]` so it runs explicitly (`cargo test -- --ignored
//! fixture_proxy`) in the CI "fixture proxy" step. As live-response parsers land
//! (connect-state cluster, storage-resolve), their recorded JSON responses go
//! beside `cluster_request.txt` and get asserted here too.

use spotifyre_core::endpoints::{spclient_headers, Endpoints};

fn endpoints() -> Endpoints {
    Endpoints {
        spclient: "spclient.wg.spotify.com".into(),
        dealer: "dealer.wg.spotify.com".into(),
    }
}

#[test]
#[ignore = "fixture_proxy: run explicitly in CI"]
fn cluster_request_matches_recorded_fixture() {
    let recorded = include_str!("fixtures/cluster_request.txt");
    let mut lines = recorded.lines();

    // Line 1: method + URL.
    let first = lines.next().expect("fixture has a request line");
    let expected_url = endpoints().cluster();
    assert_eq!(first, format!("GET {expected_url}"));

    // Remaining lines: the web-player header set with placeholders.
    let headers = spclient_headers("{sp_t}", "{granted}", "1.2.52.442.g01234567", "{conn}");
    let built: Vec<String> = headers.iter().map(|(k, v)| format!("{k}: {v}")).collect();

    for line in lines.filter(|l| !l.is_empty()) {
        assert!(
            built.iter().any(|h| h == line),
            "recorded header not produced by builder: {line}"
        );
    }
}
