//! Spotifyre CLI (spec M0/M1/M3).
//!
//! Network commands accept `--dry-run`, which prints method, URL and redacted
//! headers instead of sending — so the request can be curl'd by hand (build
//! correction). Login and the live play/soak need a real free account; the
//! ad simulation and the audio self-test run fully offline.

use std::time::Duration;

use clap::{Parser, Subcommand};
use spotifyre_core::ads::AdEngine;
use spotifyre_core::config::AdConfig;
use spotifyre_core::endpoints::{self, Endpoints};
use spotifyre_core::session::{generate_device_id, DeviceIdentity, DeviceType};

#[derive(Parser)]
#[command(name = "spotifyre-cli", version, about = "Spotifyre engine CLI")]
struct Cli {
    #[command(subcommand)]
    cmd: Cmd,
}

/// OAuth scopes requested at login — the librespot streaming set (spec §7).
const OAUTH_SCOPES: &[&str] = &[
    "streaming",
    "user-read-playback-state",
    "user-modify-playback-state",
    "user-read-currently-playing",
    "playlist-read-private",
    "playlist-read-collaborative",
    "user-library-read",
    "user-read-email",
    "user-read-private",
];

#[derive(Subcommand)]
enum Cmd {
    /// Log in via Spotify OAuth (PKCE). Opens your browser; persists tokens (M0).
    Login {
        /// Loopback port for the redirect (spec §7: http://127.0.0.1:{port}/login).
        #[arg(long, default_value_t = 8898)]
        port: u16,
    },
    /// Show the stored login status and token freshness (M0).
    AuthStatus,
    /// Connect a live session with the stored token and detect tier (M0/§10).
    Session,
    /// List Connect devices on the account (M0). Network; supports --dry-run.
    Devices {
        #[arg(long)]
        dry_run: bool,
        /// spclient host (from apresolve); defaults to a placeholder for dry-run.
        #[arg(long, default_value = "spclient.wg.spotify.com")]
        spclient: String,
    },
    /// Register this device and show its identity (M0, offline id generation).
    Register {
        #[arg(long)]
        dry_run: bool,
        #[arg(long, default_value = "spclient.wg.spotify.com")]
        spclient: String,
    },
    /// Play a Spotify track (M1). Requires login; use --dry-run to preview.
    Play {
        uri: String,
        #[arg(long)]
        dry_run: bool,
        /// Resolve + key + decrypt + decode but do NOT play to speakers (silent verify).
        #[arg(long)]
        probe: bool,
        /// Stop playback after N seconds (default: full track).
        #[arg(long)]
        seconds: Option<u64>,
        #[arg(long, default_value = "spclient.wg.spotify.com")]
        spclient: String,
    },
    /// Play the synthesized Ogg fixture through the real sink (M1 audible check).
    SelftestAudio {
        /// Seconds to play before stopping.
        #[arg(long, default_value_t = 3)]
        seconds: u64,
    },
    /// PROBE 2: register as a Connect device and run. Transfer a track to
    /// "Spotifyre (host)" from your official app; librespot TRACE logs the pushed
    /// command, and if it plays, rodio outputs audio. Ctrl-C to stop.
    Connect,
    /// Dump raw track metadata (files, alternatives, restrictions) for debugging.
    TrackDebug { uri: String },
    /// PROBE: resolve a file id (Mercury) then try the HTTP key endpoints
    /// (/melody/v1/key, /playplay/v1/key) to work around the AP key gate.
    KeyDebug { uri: String },
    /// Analyze the WebView capture log (~/spotifyre-capture.jsonl): decode the
    /// real web player's key/metadata/storage requests to diff against ours.
    AnalyzeCapture {
        #[arg(long, default_value = "")]
        path: String,
    },
    /// Capture real PlayPlay key responses as test fixtures (step 1 of PlayPlay).
    PlayplayCapture {
        uri: String,
        /// Output directory for the JSON fixtures.
        #[arg(long, default_value = "crates/spotifyre-core/fixtures/playplay")]
        out: String,
    },
    /// Simulate the ad engine over a scripted sequence (M3, offline).
    AdSim {
        /// Number of consecutive ads to feed.
        #[arg(long, default_value_t = 22)]
        ads: u32,
    },
}

fn main() -> anyhow::Result<()> {
    tracing_subscriber::fmt()
        .with_env_filter(
            tracing_subscriber::EnvFilter::try_from_default_env().unwrap_or_else(|_| "info".into()),
        )
        .init();

    match Cli::parse().cmd {
        Cmd::Login { port } => cmd_login(port),
        Cmd::AuthStatus => cmd_auth_status(),
        Cmd::Session => cmd_session(),
        Cmd::Devices { dry_run, spclient } => cmd_devices(dry_run, &spclient),
        Cmd::Register { dry_run, spclient } => cmd_register(dry_run, &spclient),
        Cmd::Play {
            uri,
            dry_run,
            probe,
            seconds,
            spclient,
        } => cmd_play(&uri, dry_run, probe, seconds, &spclient),
        Cmd::SelftestAudio { seconds } => cmd_selftest_audio(seconds),
        Cmd::Connect => cmd_connect(),
        Cmd::TrackDebug { uri } => cmd_track_debug(&uri),
        Cmd::KeyDebug { uri } => cmd_key_debug(&uri),
        Cmd::AnalyzeCapture { path } => cmd_analyze_capture(&path),
        Cmd::PlayplayCapture { uri, out } => cmd_playplay_capture(&uri, &out),
        Cmd::AdSim { ads } => cmd_ad_sim(ads),
    }
}

/// PROBE 2 (spec §1 Connect-device thesis): register as a Spirc Connect device
/// and run. The user transfers a track from their official app; librespot's
/// TRACE logs the pushed `transfer` command (does it carry file ids?), and if
/// the track loads, the rodio backend plays it. Tests whether a free account
/// gets playable audio when playback is transferred *to* the device.
fn cmd_connect() -> anyhow::Result<()> {
    use librespot_connect::{config::ConnectConfig, spirc::Spirc};
    use librespot_core::authentication::Credentials;
    use librespot_core::config::{DeviceType as LsDeviceType, SessionConfig};
    use librespot_core::Session;
    use librespot_playback::audio_backend;
    use librespot_playback::config::{AudioFormat, PlayerConfig};
    use librespot_playback::mixer::{self, MixerConfig};
    use librespot_playback::player::Player;
    use spotifyre_core::auth::load;
    use spotifyre_core::session::persistent_device_id;

    let tokens =
        load().map_err(|_| anyhow::anyhow!("not logged in — run `spotifyre-cli login`"))?;
    let device_id = persistent_device_id().map_err(|e| anyhow::anyhow!("{e}"))?;
    let name = format!("Spotifyre ({})", hostname());

    let config = SessionConfig {
        client_id: endpoints::CLIENT_ID.to_string(),
        device_id,
        ..SessionConfig::default()
    };

    let rt = tokio::runtime::Runtime::new()?;
    rt.block_on(async move {
        let session = Session::new(config, None);

        let mixer = (mixer::find(None).ok_or_else(|| anyhow::anyhow!("no mixer"))?)(
            MixerConfig::default(),
        );
        let backend = audio_backend::find(Some("rodio".to_string()))
            .ok_or_else(|| anyhow::anyhow!("no rodio backend"))?;
        let player = Player::new(
            PlayerConfig::default(),
            session.clone(),
            mixer.get_soft_volume(),
            move || backend(None, AudioFormat::default()),
        );

        let connect_cfg = ConnectConfig {
            name: name.clone(),
            device_type: LsDeviceType::Computer,
            is_group: false,
            initial_volume: Some(32768),
            has_volume_ctrl: true,
        };

        println!("Registering Connect device \"{name}\" ...");
        println!("Now open your official Spotify app and TRANSFER a track to it.");
        println!("(Run with RUST_LOG=librespot_core::dealer=trace,librespot_connect=debug to dump commands.)");
        println!("Ctrl-C to stop.\n");

        let (_spirc, spirc_task) = Spirc::new(
            connect_cfg,
            session.clone(),
            Credentials::with_access_token(tokens.access_token),
            player,
            mixer,
        )
        .await
        .map_err(|e| anyhow::anyhow!("spirc init failed: {e}"))?;

        spirc_task.await;
        Ok::<_, anyhow::Error>(())
    })
}

/// Dump the raw `metadata/4/track/{gid}` proto to see files/alternatives/
/// restrictions directly (spec §8). PROBE 1: re-issues the request with the full
/// WebPlayer header set (app-platform: WebPlayer, spotify-app-version, Origin,
/// Referer, User-Agent) that librespot omits — testing whether the empty `files`
/// is a channel/header difference, not a tier gate.
fn cmd_track_debug(uri: &str) -> anyhow::Result<()> {
    use http::{HeaderMap, HeaderName, HeaderValue, Method};
    use librespot_core::SpotifyId;
    use protobuf::Message;

    let spotify_id = SpotifyId::from_uri(uri).map_err(|e| anyhow::anyhow!("bad uri: {e}"))?;
    let rt = tokio::runtime::Runtime::new()?;
    let (session, _d) = connect_live_session(&rt)?;

    rt.block_on(async {
        let gid = spotify_id
            .to_base16()
            .map_err(|e| anyhow::anyhow!("gid: {e}"))?;
        let endpoint = format!("/metadata/4/track/{gid}");

        // Full WebPlayer header set (spec §8). librespot sends none of these.
        let mut headers = HeaderMap::new();
        let pairs = [
            ("app-platform", "WebPlayer"),
            (
                "spotify-app-version",
                spotifyre_core::appversion::PINNED_APP_VERSION,
            ),
            ("user-agent", spotifyre_core::endpoints::USER_AGENT),
            ("origin", "https://open.spotify.com"),
            ("referer", "https://open.spotify.com/"),
            ("accept-language", "en"),
        ];
        for (k, v) in pairs {
            headers.insert(
                HeaderName::from_static(k),
                HeaderValue::from_str(v).map_err(|e| anyhow::anyhow!("hdr {k}: {e}"))?,
            );
        }

        println!("PROBE: GET {endpoint} with app-platform: WebPlayer ...");
        let bytes = session
            .spclient()
            .request(&Method::GET, &endpoint, Some(headers), None)
            .await
            .map_err(|e| anyhow::anyhow!("webplayer metadata request failed: {e}"))?;
        println!("raw metadata: {} bytes", bytes.len());
        let track = librespot_protocol::metadata::Track::parse_from_bytes(&bytes)
            .map_err(|e| anyhow::anyhow!("parse failed: {e}"))?;
        println!("name: {}", track.name());
        println!("files (top-level): {}", track.file.len());
        for f in &track.file {
            println!(
                "  format={:?} file_id={} bytes",
                f.format(),
                f.file_id().len()
            );
        }
        println!("alternatives: {}", track.alternative.len());
        for (i, alt) in track.alternative.iter().enumerate() {
            println!("  alt[{i}] files={}", alt.file.len());
            for f in &alt.file {
                println!("    format={:?}", f.format());
            }
        }
        println!("restrictions: {}", track.restriction.len());
        for r in &track.restriction {
            println!(
                "  allowed={:?} forbidden={:?}",
                r.countries_allowed(),
                r.countries_forbidden()
            );
        }

        // PROBE 3: legacy Mercury metadata path (hm://metadata/3/track/{gid}),
        // which historically carried file ids that the REST /metadata/4 strips.
        println!("\nPROBE (mercury): hm://metadata/3/track/{gid} ...");
        match session
            .mercury()
            .get(format!("hm://metadata/3/track/{gid}"))
        {
            Ok(fut) => match fut.await {
                Ok(resp) => {
                    let payload_len: usize = resp.payload.iter().map(|p| p.len()).sum();
                    println!(
                        "  mercury status={} payload={} bytes",
                        resp.status_code, payload_len
                    );
                    if let Some(first) = resp.payload.first() {
                        match librespot_protocol::metadata::Track::parse_from_bytes(first) {
                            Ok(mt) => {
                                println!("  mercury files: {}", mt.file.len());
                                for f in &mt.file {
                                    println!("    format={:?}", f.format());
                                }
                                println!("  mercury alternatives: {}", mt.alternative.len());
                                for (i, alt) in mt.alternative.iter().enumerate() {
                                    println!("    alt[{i}] files={}", alt.file.len());
                                }
                            }
                            Err(e) => println!("  mercury parse failed: {e}"),
                        }
                    }
                }
                Err(e) => println!("  mercury request error: {e}"),
            },
            Err(e) => println!("  mercury get error: {e}"),
        }

        Ok::<_, anyhow::Error>(())
    })
}

/// PROBE: file id (Mercury) + the HTTP key endpoints (spec §8). The AP key
/// channel returns "audio key error" for this account; test whether the HTTP
/// `/melody/v1/key` or `/playplay/v1/key` paths return a usable key.
fn cmd_key_debug(uri: &str) -> anyhow::Result<()> {
    use http::Method;
    use librespot_core::{FileId, SpotifyId};
    use librespot_protocol::metadata::audio_file::Format as PbFormat;
    use protobuf::Message;

    let spotify_id = SpotifyId::from_uri(uri).map_err(|e| anyhow::anyhow!("bad uri: {e}"))?;
    let rt = tokio::runtime::Runtime::new()?;
    let (session, _d) = connect_live_session(&rt)?;

    rt.block_on(async {
        let gid = spotify_id
            .to_base16()
            .map_err(|e| anyhow::anyhow!("gid: {e}"))?;
        let resp = session
            .mercury()
            .get(format!("hm://metadata/3/track/{gid}"))
            .map_err(|e| anyhow::anyhow!("mercury: {e}"))?
            .await
            .map_err(|e| anyhow::anyhow!("mercury recv: {e}"))?;
        let payload = resp
            .payload
            .first()
            .ok_or_else(|| anyhow::anyhow!("empty payload"))?;
        let track = librespot_protocol::metadata::Track::parse_from_bytes(payload)
            .map_err(|e| anyhow::anyhow!("parse: {e}"))?;
        let f = track
            .file
            .iter()
            .find(|f| f.has_format() && f.format() == PbFormat::OGG_VORBIS_160 && f.has_file_id())
            .ok_or_else(|| anyhow::anyhow!("no 160 file"))?;
        let file_id = FileId::from_raw(f.file_id());
        let file_hex = file_id
            .to_base16()
            .map_err(|e| anyhow::anyhow!("fid: {e}"))?;
        println!("file_id (160): {file_hex}");

        for endpoint in [
            format!("/melody/v1/key/{gid}/{file_hex}"),
            format!("/playplay/v1/key/{file_hex}"),
            format!("/storage-resolve/v2/files/audio/interactive/{file_hex}"),
        ] {
            print!("GET {endpoint} -> ");
            match session
                .spclient()
                .request(&Method::GET, &endpoint, None, None)
                .await
            {
                Ok(bytes) => {
                    let preview: String = bytes
                        .iter()
                        .take(48)
                        .map(|b| format!("{b:02x}"))
                        .collect::<Vec<_>>()
                        .join("");
                    println!("{} bytes [{}...]", bytes.len(), preview);
                }
                Err(e) => println!("ERR {e}"),
            }
        }
        Ok::<_, anyhow::Error>(())
    })
}

/// Walk a protobuf message generically, returning `(field, wiretype, summary)`.
/// Good enough to diff request/response shapes without the .proto.
fn decode_protobuf(data: &[u8], indent: usize) -> Vec<String> {
    let mut out = Vec::new();
    let pad = "  ".repeat(indent);
    let mut i = 0;
    while i < data.len() {
        let (tag, n) = match read_varint(&data[i..]) {
            Some(v) => v,
            None => break,
        };
        i += n;
        let field = tag >> 3;
        let wire = tag & 7;
        match wire {
            0 => {
                if let Some((v, n)) = read_varint(&data[i..]) {
                    i += n;
                    out.push(format!("{pad}field {field} (varint) = {v}"));
                } else {
                    break;
                }
            }
            2 => {
                let (len, n) = match read_varint(&data[i..]) {
                    Some(v) => v,
                    None => break,
                };
                i += n;
                let len = len as usize;
                if i + len > data.len() {
                    break;
                }
                let bytes = &data[i..i + len];
                i += len;
                let printable = bytes.iter().all(|b| b.is_ascii_graphic() || *b == b' ');
                if printable && len > 0 {
                    out.push(format!(
                        "{pad}field {field} (str,{len}) = {:?}",
                        String::from_utf8_lossy(bytes)
                    ));
                } else {
                    out.push(format!(
                        "{pad}field {field} (bytes,{len}) = {}",
                        hex::encode(bytes)
                    ));
                }
            }
            5 => {
                if i + 4 > data.len() {
                    break;
                }
                out.push(format!(
                    "{pad}field {field} (fixed32) = {}",
                    hex::encode(&data[i..i + 4])
                ));
                i += 4;
            }
            1 => {
                if i + 8 > data.len() {
                    break;
                }
                out.push(format!(
                    "{pad}field {field} (fixed64) = {}",
                    hex::encode(&data[i..i + 8])
                ));
                i += 8;
            }
            _ => break,
        }
    }
    out
}

fn read_varint(data: &[u8]) -> Option<(u64, usize)> {
    let mut result = 0u64;
    let mut shift = 0;
    for (i, &b) in data.iter().enumerate() {
        result |= ((b & 0x7f) as u64) << shift;
        if b & 0x80 == 0 {
            return Some((result, i + 1));
        }
        shift += 7;
        if shift >= 64 {
            return None;
        }
    }
    None
}

/// Analyze the WebView capture log and decode each interesting request.
fn cmd_analyze_capture(path: &str) -> anyhow::Result<()> {
    use base64::Engine;
    let path = if path.is_empty() {
        format!(
            "{}/spotifyre-capture.jsonl",
            std::env::var("HOME").unwrap_or_default()
        )
    } else {
        path.to_string()
    };
    let text = std::fs::read_to_string(&path).map_err(|e| {
        anyhow::anyhow!("read {path}: {e} (run the oracle app and play a track first)")
    })?;
    let b64 = base64::engine::general_purpose::STANDARD;

    let mut seen = 0;
    for line in text.lines() {
        let v: serde_json::Value = match serde_json::from_str(line) {
            Ok(v) => v,
            Err(_) => continue,
        };
        let url = v["url"].as_str().unwrap_or("");
        let method = v["method"].as_str().unwrap_or("?");
        let status = &v["resp"]["status"];
        // Focus on the key/storage/metadata requests.
        let key = url.contains("playplay")
            || url.contains("storage-resolve")
            || url.contains("audio/interactive")
            || url.contains("metadata/4")
            || url.contains("melody");
        if !key {
            continue;
        }
        seen += 1;
        println!("\n=== {method} {url}  -> {status} ===");
        if let Some(h) = v["req_headers"].as_object() {
            for k in [
                "app-platform",
                "content-type",
                "spotify-app-version",
                "accept",
            ] {
                if let Some(val) = h.get(k).and_then(|x| x.as_str()) {
                    println!("  req {k}: {val}");
                }
            }
        }
        if let Some(rb) = v["req_body"].as_str() {
            if let Some(stripped) = rb.strip_prefix("str:") {
                println!("  req body (str): {stripped}");
            } else if let Ok(bytes) = b64.decode(rb) {
                println!("  req body protobuf ({} bytes):", bytes.len());
                for l in decode_protobuf(&bytes, 2) {
                    println!("{l}");
                }
            }
        }
        if let Some(rb) = v["resp"]["body_b64"].as_str() {
            if let Some(stripped) = rb.strip_prefix("str:") {
                println!(
                    "  resp body (str, trunc): {}",
                    &stripped.chars().take(300).collect::<String>()
                );
            } else if let Ok(bytes) = b64.decode(rb) {
                println!("  resp body protobuf ({} bytes):", bytes.len());
                for l in decode_protobuf(&bytes, 2) {
                    println!("{l}");
                }
            }
        }
    }
    if seen == 0 {
        println!("No key/storage/metadata requests captured yet in {path}.");
        println!("In the Spotifyre app: log in, play a track, then re-run this.");
    } else {
        println!("\nanalyzed {seen} interesting requests.");
    }
    Ok(())
}

fn short_err(e: &anyhow::Error) -> String {
    let s = e.to_string();
    s.split('{').next().unwrap_or(&s).trim().to_string()
}

/// The fixed PlayPlay challenge token (public, stable). See decisions.md.
const PLAYPLAY_TOKEN: [u8; 16] = [
    0x01, 0xe1, 0x32, 0xca, 0xe5, 0x27, 0xbd, 0x21, 0x62, 0x0e, 0x82, 0x2f, 0x58, 0x51, 0x49, 0x32,
];

/// Hand-encode a PlayPlayLicenseRequest { version=2, token, interactivity,
/// content_type }. Avoids a proto dep for the request side (trivial wire format).
fn playplay_request_body(interactivity: u8, content_type: u8) -> Vec<u8> {
    let mut b = Vec::with_capacity(40);
    b.extend_from_slice(&[0x08, 0x02]); // field1 version = 2
    b.push(0x12); // field2 token (len-delimited)
    b.push(PLAYPLAY_TOKEN.len() as u8);
    b.extend_from_slice(&PLAYPLAY_TOKEN);
    b.extend_from_slice(&[0x20, interactivity]); // field4 interactivity
    b.extend_from_slice(&[0x28, content_type]); // field5 content_type
                                                // field6 timestamp (int64 varint), current unix seconds — replay protection.
    let ts = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0);
    b.push(0x30);
    let mut v = ts;
    loop {
        let mut byte = (v & 0x7f) as u8;
        v >>= 7;
        if v != 0 {
            byte |= 0x80;
        }
        b.push(byte);
        if v == 0 {
            break;
        }
    }
    b
}

/// Parse the single `obfuscated_key` (field 1, bytes) from a
/// PlayPlayLicenseResponse. Returns the raw obfuscated key bytes.
fn parse_playplay_response(bytes: &[u8]) -> anyhow::Result<Vec<u8>> {
    // field 1, wire type 2 (len-delimited): tag 0x0a, then varint len, then bytes.
    if bytes.first() != Some(&0x0a) {
        anyhow::bail!("unexpected playplay response (tag {:?})", bytes.first());
    }
    let len = *bytes
        .get(1)
        .ok_or_else(|| anyhow::anyhow!("short response"))? as usize;
    let key = bytes
        .get(2..2 + len)
        .ok_or_else(|| anyhow::anyhow!("truncated obfuscated_key"))?;
    Ok(key.to_vec())
}

/// POST a PlayPlay license request for `file_id_hex` and return the raw
/// obfuscated key. Uses the spclient host + login5 access token + client-token
/// (the endpoint's own client identity, not the AP session) with
/// `app-platform: WebPlayer`.
async fn playplay_fetch(
    session: &librespot_core::Session,
    file_id_hex: &str,
    interactivity: u8,
    content_type: u8,
    access_token_override: Option<&str>,
) -> anyhow::Result<Vec<u8>> {
    use bytes::Bytes;
    use http::{Method, Request};

    let base = session
        .spclient()
        .base_url()
        .await
        .map_err(|e| anyhow::anyhow!("base_url: {e}"))?;
    let bearer = match access_token_override {
        Some(t) => format!("Bearer {t}"),
        None => {
            let token = session
                .login5()
                .auth_token()
                .await
                .map_err(|e| anyhow::anyhow!("auth_token: {e}"))?;
            format!("{} {}", token.token_type, token.access_token)
        }
    };
    let client_token = session
        .spclient()
        .client_token()
        .await
        .map_err(|e| anyhow::anyhow!("client_token: {e}"))?;

    // Hard product=1 query — tests whether a cached free product in session state
    // is what 403s (user's hypothesis after a trial starts).
    let url = format!("{base}/playplay/v1/key/{file_id_hex}?product=1");
    let body = playplay_request_body(interactivity, content_type);

    let req = Request::builder()
        .method(Method::POST)
        .uri(&url)
        .header("Authorization", bearer)
        .header("client-token", client_token)
        .header("app-platform", "WebPlayer")
        .header("content-type", "application/x-protobuf")
        .header("user-agent", spotifyre_core::endpoints::USER_AGENT)
        .header("origin", "https://open.spotify.com")
        .body(Bytes::from(body))?;

    let resp = session
        .http_client()
        .request_body(req)
        .await
        .map_err(|e| anyhow::anyhow!("playplay request: {e}"))?;
    parse_playplay_response(&resp)
}

/// Capture real PlayPlay responses as JSON fixtures (step 1). Resolves every OGG
/// format on the track via Mercury, requests each key, and saves the obfuscated
/// key for the pure-decoder tests.
fn cmd_playplay_capture(uri: &str, out: &str) -> anyhow::Result<()> {
    use librespot_core::{FileId, SpotifyId};
    use protobuf::Message;

    let spotify_id = SpotifyId::from_uri(uri).map_err(|e| anyhow::anyhow!("bad uri: {e}"))?;
    let rt = tokio::runtime::Runtime::new()?;
    let (session, _d) = connect_live_session(&rt)?;
    std::fs::create_dir_all(out)?;
    // The stored OAuth token carries the streaming scope (login5's does not).
    let oauth_token = spotifyre_core::auth::load().ok().map(|t| t.access_token);

    rt.block_on(async {
        let gid = spotify_id.to_base16().map_err(|e| anyhow::anyhow!("gid: {e}"))?;
        let resp = session
            .mercury()
            .get(format!("hm://metadata/3/track/{gid}"))
            .map_err(|e| anyhow::anyhow!("mercury: {e}"))?
            .await
            .map_err(|e| anyhow::anyhow!("mercury recv: {e}"))?;
        let payload = resp.payload.first().ok_or_else(|| anyhow::anyhow!("empty"))?;
        let track = librespot_protocol::metadata::Track::parse_from_bytes(payload)?;

        // Report every format the Mercury metadata lists (incl. AAC/MP4).
        let all_fmts: Vec<String> = track
            .file
            .iter()
            .filter(|f| f.has_format())
            .map(|f| format!("{:?}", f.format()))
            .collect();
        println!("track formats: [{}]", all_fmts.join(", "));

        let mut count = 0;
        for f in &track.file {
            if !f.has_format() || !f.has_file_id() {
                continue;
            }
            let fmt = f.format();
            let file_id = FileId::from_raw(f.file_id());
            let file_hex = file_id.to_base16().map_err(|e| anyhow::anyhow!("{e}"))?;
            print!("PlayPlay {fmt:?} {file_hex} -> ");
            // Try interactivity variants: INTERACTIVE(1), DOWNLOAD(2).
            let mut got = None;
            'outer: for use_oauth in [true, false] {
                let tok = if use_oauth { oauth_token.as_deref() } else { None };
                for inter in [2u8, 1u8] {
                    match playplay_fetch(&session, &file_hex, inter, 1, tok).await {
                        Ok(obf) => {
                            println!("[oauth={use_oauth} interactivity={inter}] ");
                            got = Some(obf);
                            break 'outer;
                        }
                        Err(e) => print!("[o={use_oauth},i={inter}:{}] ", short_err(&e)),
                    }
                }
            }
            match got.ok_or_else(|| anyhow::anyhow!("all variants failed")) {
                Ok(obf) => {
                    let json = format!(
                        "{{\n  \"uri\": \"{uri}\",\n  \"gid\": \"{gid}\",\n  \"file_id\": \"{file_hex}\",\n  \"format\": \"{fmt:?}\",\n  \"obfuscated_key\": \"{}\"\n}}\n",
                        hex::encode(&obf)
                    );
                    let path = format!("{out}/{fmt:?}_{}.json", &file_hex[..12]);
                    std::fs::write(&path, json)?;
                    println!("{} bytes -> {path}", obf.len());
                    count += 1;
                }
                Err(e) => println!("ERR {e}"),
            }
        }
        println!("\ncaptured {count} fixtures in {out}");
        Ok::<_, anyhow::Error>(())
    })
}

/// Live OAuth login (spec §7). Opens the browser; persists tokens to
/// credentials.json. Uses the public web client id so the device presents as a
/// web player (spec §1.1).
fn cmd_login(port: u16) -> anyhow::Result<()> {
    use spotifyre_core::auth::{save, TokenFile};
    use std::time::Instant;

    let redirect_uri = format!("http://127.0.0.1:{port}/login");
    println!("Opening your browser to authorize Spotifyre...");
    println!("  client_id:    {}", endpoints::CLIENT_ID);
    println!("  redirect_uri: {redirect_uri}");
    println!("If the browser does not open, copy the printed URL into it.\n");

    let token = librespot_oauth::get_access_token(
        endpoints::CLIENT_ID,
        &redirect_uri,
        OAUTH_SCOPES.to_vec(),
    )
    .map_err(|e| anyhow::anyhow!("OAuth failed: {e}"))?;

    // OAuthToken.expires_at is an Instant; convert to a remaining-seconds lifetime.
    let expires_in = token
        .expires_at
        .saturating_duration_since(Instant::now())
        .as_secs();

    let tf = TokenFile::new(
        token.access_token,
        token.refresh_token,
        expires_in,
        token.token_type,
        token.scopes,
    );
    let path = save(&tf).map_err(|e| anyhow::anyhow!("{e}"))?;

    println!("\n✓ Login successful.");
    println!("  tokens saved: {}", path.display());
    println!("  scopes:       {}", tf.scopes.join(", "));
    println!(
        "  expires in:   {}s (will refresh at 80% of lifetime)",
        tf.expires_in_secs
    );
    println!("\nNext: `spotifyre-cli auth-status` to confirm, then device registration (M0).");
    Ok(())
}

fn cmd_auth_status() -> anyhow::Result<()> {
    use spotifyre_core::auth::{creds_path, load};
    use std::time::{SystemTime, UNIX_EPOCH};

    let path = creds_path().map_err(|e| anyhow::anyhow!("{e}"))?;
    match load() {
        Ok(tf) => {
            let now = SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .map(|d| d.as_secs())
                .unwrap_or(0);
            println!("logged in (tokens at {})", path.display());
            println!("  scopes:        {}", tf.scopes.join(", "));
            println!("  expires_at:    unix {}", tf.expires_at_unix());
            println!("  needs_refresh: {}", tf.needs_refresh(now));
            println!("  expired:       {}", tf.is_expired(now));
            Ok(())
        }
        Err(_) => {
            println!("not logged in (no credentials at {}).", path.display());
            println!("Run: spotifyre-cli login");
            Ok(())
        }
    }
}

/// Build a connected librespot session from the stored token (shared by
/// `session` and live `play`). Runs on the provided runtime.
fn connect_live_session(
    rt: &tokio::runtime::Runtime,
) -> anyhow::Result<(librespot_core::Session, String)> {
    use librespot_core::authentication::Credentials;
    use librespot_core::config::SessionConfig;
    use librespot_core::Session;
    use spotifyre_core::auth::load;
    use spotifyre_core::session::persistent_device_id;

    let tokens =
        load().map_err(|_| anyhow::anyhow!("not logged in — run `spotifyre-cli login`"))?;
    let device_id = persistent_device_id().map_err(|e| anyhow::anyhow!("{e}"))?;
    let config = SessionConfig {
        client_id: endpoints::CLIENT_ID.to_string(),
        device_id: device_id.clone(),
        ..SessionConfig::default()
    };
    let session = rt.block_on(async move {
        // Refresh the access token if it is at/near expiry (spec §7).
        let access_token = ensure_fresh_token(tokens).await?;
        let session = Session::new(config, None);
        session
            .connect(Credentials::with_access_token(access_token), false)
            .await
            .map_err(|e| anyhow::anyhow!("session connect failed: {e}"))?;
        Ok::<_, anyhow::Error>(session)
    })?;
    Ok((session, device_id))
}

/// Return a valid access token, refreshing via the OAuth refresh_token grant if
/// the stored one is at/near expiry (spec §7: refresh at 80% of lifetime,
/// single-flight). Persists the refreshed token.
async fn ensure_fresh_token(tokens: spotifyre_core::auth::TokenFile) -> anyhow::Result<String> {
    use spotifyre_core::auth::{save, TokenFile};
    let now = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0);
    if !tokens.needs_refresh(now) {
        return Ok(tokens.access_token);
    }

    let client = reqwest::Client::new();
    let resp = client
        .post("https://accounts.spotify.com/api/token")
        .form(&[
            ("grant_type", "refresh_token"),
            ("refresh_token", tokens.refresh_token.as_str()),
            ("client_id", endpoints::CLIENT_ID),
        ])
        .send()
        .await
        .map_err(|e| anyhow::anyhow!("token refresh request: {e}"))?;
    let status = resp.status();
    let json: serde_json::Value = resp
        .json()
        .await
        .map_err(|e| anyhow::anyhow!("token refresh decode: {e}"))?;
    if !status.is_success() {
        anyhow::bail!("token refresh failed ({status}): {json} — run `spotifyre-cli login`");
    }
    let access = json["access_token"]
        .as_str()
        .ok_or_else(|| anyhow::anyhow!("no access_token in refresh response"))?
        .to_string();
    let expires_in = json["expires_in"].as_u64().unwrap_or(3600);
    // Spotify may rotate the refresh token.
    let refresh = json["refresh_token"]
        .as_str()
        .map(|s| s.to_string())
        .unwrap_or(tokens.refresh_token);
    let refreshed = TokenFile::new(
        access.clone(),
        refresh,
        expires_in,
        "Bearer".into(),
        tokens.scopes,
    );
    let _ = save(&refreshed);
    tracing::info!("refreshed access token (expires in {expires_in}s)");
    Ok(access)
}

/// Connect a live librespot session with the stored token and detect the tier
/// (spec §10). Proves the account + protocol path end to end and drives the
/// free-first engine policy. No audio, no device registration yet (next step).
fn cmd_session() -> anyhow::Result<()> {
    use librespot_core::authentication::Credentials;
    use librespot_core::config::SessionConfig;
    use librespot_core::Session;
    use spotifyre_core::auth::load;
    use spotifyre_core::config::EngineConfig;
    use spotifyre_core::engine::Engine;
    use spotifyre_core::player::NoopPlayer;
    use spotifyre_core::session::{persistent_device_id, Tier};

    let tokens =
        load().map_err(|_| anyhow::anyhow!("not logged in — run `spotifyre-cli login`"))?;
    let device_id = persistent_device_id().map_err(|e| anyhow::anyhow!("{e}"))?;

    let config = SessionConfig {
        client_id: endpoints::CLIENT_ID.to_string(),
        device_id: device_id.clone(),
        ..SessionConfig::default()
    };

    let rt = tokio::runtime::Runtime::new()?;
    let (username, country, product, attrs) = rt.block_on(async move {
        let session = Session::new(config, None);
        session
            .connect(Credentials::with_access_token(tokens.access_token), false)
            .await
            .map_err(|e| anyhow::anyhow!("session connect failed: {e}"))?;

        // User attributes (country, product `type`) arrive asynchronously just
        // after connect. Poll briefly until the country code populates rather
        // than reading too early (observed behaviour, see docs/decisions.md).
        let mut country = session.country();
        for _ in 0..40 {
            if !country.is_empty() {
                break;
            }
            tokio::time::sleep(std::time::Duration::from_millis(100)).await;
            country = session.country();
        }

        let data = session.user_data();
        // Try the known product keys in order; Spotify has used both.
        let product = ["type", "product", "catalogue"]
            .iter()
            .find_map(|k| data.attributes.get(*k).cloned())
            .unwrap_or_else(|| "unknown".into());
        let attrs: Vec<(String, String)> = data
            .attributes
            .iter()
            .map(|(k, v)| (k.clone(), v.clone()))
            .collect();
        Ok::<_, anyhow::Error>((session.username(), country, product, attrs))
    })?;

    // Detect tier from product (spec §10). Default Free unless "premium".
    let tier = if product.eq_ignore_ascii_case("premium") {
        Tier::Premium
    } else {
        Tier::Free
    };

    let mut engine = Engine::new(EngineConfig::default(), NoopPlayer);
    engine.set_tier_from_session(tier);

    println!("✓ Live session connected.");
    println!("  username:   {username}");
    println!("  country:    {country}");
    println!("  device_id:  {device_id}");
    println!("  product:    {product}  -> tier {:?}", engine.tier());
    println!(
        "  ad engine:  {}",
        if engine.ads_active() {
            "ACTIVE (free)"
        } else {
            "disabled (premium)"
        }
    );
    println!(
        "  quality:    requesting up to {} kbps (never 320 on free)",
        engine.request_ceiling().kbps()
    );
    if tier == Tier::Premium {
        println!("  note: Premium branch is UNVERIFIED (see docs/decisions.md).");
    }
    if attrs.is_empty() {
        println!("  (no user attributes delivered — tier is the safe Free default)");
    } else {
        println!("  session attributes:");
        let mut sorted = attrs;
        sorted.sort();
        for (k, v) in sorted {
            println!("    {k} = {v}");
        }
    }
    Ok(())
}

/// Print a request as method + URL + redacted headers for hand-curling.
fn print_dry_run(method: &str, url: &str) {
    // Placeholder/redacted auth: real tokens come from the session (login).
    let headers = endpoints::spclient_headers(
        "<ACCESS_TOKEN>",
        "<CLIENT_TOKEN>",
        pinned_app_version(),
        "<CONNECTION_ID>",
    );
    println!("--- DRY RUN ---");
    println!("{method} {url}");
    for (k, v) in headers {
        let shown = match k {
            "Authorization" => "Bearer <REDACTED>".to_string(),
            "client-token" => "<REDACTED>".to_string(),
            _ => v,
        };
        println!("  {k}: {shown}");
    }
    println!("--- end ---");
}

fn endpoints_for(spclient: &str) -> Endpoints {
    Endpoints {
        spclient: spclient.to_string(),
        dealer: "dealer.wg.spotify.com".to_string(),
    }
}

fn cmd_devices(dry_run: bool, spclient: &str) -> anyhow::Result<()> {
    let ep = endpoints_for(spclient);
    let url = ep.cluster();
    if dry_run {
        print_dry_run("GET", &url);
        return Ok(());
    }
    anyhow::bail!(
        "live `devices` needs a logged-in session (free account). \
         Run with --dry-run to preview the request, or implement login (M0)."
    )
}

fn cmd_register(dry_run: bool, spclient: &str) -> anyhow::Result<()> {
    let id = generate_device_id();
    let identity = DeviceIdentity::new(id.clone(), DeviceType::Computer, &hostname());
    println!("device_id:   {id}");
    println!("device_name: {}", identity.device_name);
    println!("device_type: {}", identity.device_type.as_str());
    println!("client_id:   {}", endpoints::CLIENT_ID);

    let ep = endpoints_for(spclient);
    let url = ep.device_register(&id);
    if dry_run {
        print_dry_run("PUT", &url);
        return Ok(());
    }
    anyhow::bail!("live `register` needs a logged-in session. Use --dry-run to preview.")
}

fn cmd_play(
    uri: &str,
    dry_run: bool,
    probe: bool,
    seconds: Option<u64>,
    spclient: &str,
) -> anyhow::Result<()> {
    if !uri.starts_with("spotify:track:") {
        anyhow::bail!("expected a spotify:track: URI, got {uri}");
    }
    let ep = endpoints_for(spclient);
    // storage-resolve defaults to product=0 (Free) — never hardcode Premium.
    let url = ep.storage_resolve(
        "<FILE_ID>",
        endpoints::Product::Free,
        "US",
        "OGG_VORBIS_160",
    );
    if dry_run {
        println!("resolve step for {uri}:");
        print_dry_run("GET", &url);
        return Ok(());
    }
    play_live(uri, probe, seconds)
}

/// Live M1 playback: resolve the track, fetch the audio key, pull the encrypted
/// Ogg, decrypt it, skip the 167-byte Spotify Ogg header, and play it through
/// our own cpal sink. Uses librespot-core/metadata/audio for the protocol-heavy
/// resolve+key+CDN fetch (narrowing recorded in docs/decisions.md); the decode
/// and sink are ours (spec §11).
fn play_live(uri: &str, probe: bool, seconds: Option<u64>) -> anyhow::Result<()> {
    use librespot_audio::{AudioDecrypt, AudioFile};
    use librespot_core::{FileId, SpotifyId};
    use librespot_protocol::metadata::AudioFile as PbAudioFile;
    use protobuf::Message;
    use std::io::{Read, Seek, SeekFrom};

    // Spotify Ogg Vorbis streams carry a 0xa7-byte (167) header before the Ogg.
    const SPOTIFY_OGG_HEADER_END: u64 = 0xa7;
    use librespot_protocol::metadata::audio_file::Format as PbFormat;

    let spotify_id = SpotifyId::from_uri(uri).map_err(|e| anyhow::anyhow!("bad track uri: {e}"))?;

    let rt = tokio::runtime::Runtime::new()?;
    let (session, _device_id) = connect_live_session(&rt)?;

    println!("Resolving {uri} (via Mercury metadata) ...");
    let ogg = rt.block_on(async {
        // Resolve file ids via the legacy Mercury path. The REST /metadata/4
        // endpoint returns a stripped proto with 0 files; hm://metadata/3/track
        // still carries the OGG file ids (see docs/decisions.md, probe 3).
        let gid = spotify_id
            .to_base16()
            .map_err(|e| anyhow::anyhow!("gid: {e}"))?;

        let fetch_files = |track_gid: String| {
            let session = session.clone();
            async move {
                let resp = session
                    .mercury()
                    .get(format!("hm://metadata/3/track/{track_gid}"))
                    .map_err(|e| anyhow::anyhow!("mercury get: {e}"))?
                    .await
                    .map_err(|e| anyhow::anyhow!("mercury recv: {e}"))?;
                let payload = resp
                    .payload
                    .first()
                    .ok_or_else(|| anyhow::anyhow!("empty mercury payload"))?;
                let track = librespot_protocol::metadata::Track::parse_from_bytes(payload)
                    .map_err(|e| anyhow::anyhow!("parse track: {e}"))?;
                Ok::<_, anyhow::Error>(track)
            }
        };

        // Free-first format order: 160 then 96, never 320 (spec §10).
        let order = [PbFormat::OGG_VORBIS_160, PbFormat::OGG_VORBIS_96];
        let pick_file = |files: &[PbAudioFile]| -> Option<(PbFormat, FileId)> {
            for want in order {
                for f in files {
                    if f.has_format() && f.format() == want && f.has_file_id() {
                        return Some((want, FileId::from_raw(f.file_id())));
                    }
                }
            }
            None
        };

        let track = fetch_files(gid).await?;
        // The track id whose key we must request — the alternative's, if used.
        let mut key_track_id = spotify_id;
        let (fmt, file_id) = match pick_file(&track.file) {
            Some(p) => p,
            None => {
                // Regional restriction: try the alternative track ids.
                let mut chosen = None;
                for alt in &track.alternative {
                    if !alt.has_gid() {
                        continue;
                    }
                    let alt_id = match SpotifyId::from_raw(alt.gid()) {
                        Ok(id) => id,
                        Err(_) => continue,
                    };
                    let alt_gid = match alt_id.to_base16() {
                        Ok(g) => g,
                        Err(_) => continue,
                    };
                    if let Ok(alt_track) = fetch_files(alt_gid).await {
                        if let Some(p) = pick_file(&alt_track.file) {
                            println!("  using alternative {alt_id}");
                            key_track_id = alt_id;
                            chosen = Some(p);
                            break;
                        }
                    }
                }
                chosen.ok_or_else(|| {
                    anyhow::anyhow!("no OGG_VORBIS 160/96 file on this track or its alternatives")
                })?
            }
        };
        let kbps: usize = match fmt {
            PbFormat::OGG_VORBIS_96 => 96,
            _ => 160,
        };
        println!("  negotiated {kbps} kbps (never 320 on free)");

        let key = session
            .audio_key()
            .request(key_track_id, file_id)
            .await
            .map_err(|e| anyhow::anyhow!("audio key failed: {e}"))?;

        let bytes_per_second = kbps * 1000 / 8;
        let encrypted = AudioFile::open(&session, file_id, bytes_per_second)
            .await
            .map_err(|e| anyhow::anyhow!("open audio file failed: {e}"))?;

        // The AudioFile Read impl blocks on network channels — move the decrypt
        // + full read to a blocking task so the runtime keeps driving the fetch.
        let ogg = tokio::task::spawn_blocking(move || -> anyhow::Result<Vec<u8>> {
            let mut dec = AudioDecrypt::new(Some(key), encrypted);
            dec.seek(SeekFrom::Start(SPOTIFY_OGG_HEADER_END))?;
            let mut buf = Vec::new();
            dec.read_to_end(&mut buf)?;
            Ok(buf)
        })
        .await
        .map_err(|e| anyhow::anyhow!("decode task panicked: {e}"))??;

        Ok::<_, anyhow::Error>(ogg)
    })?;

    println!("  fetched + decrypted {} bytes.", ogg.len());

    if probe {
        let (channels, rate, frames) = spotifyre_core::playback::probe_ogg(ogg)
            .map_err(|e| anyhow::anyhow!("decode failed: {e}"))?;
        let dur = frames as f64 / (rate as f64 * channels.max(1) as f64);
        println!(
            "✓ probe OK: decoded {channels}ch @ {rate} Hz, {frames} frames (~{dur:.1}s). No audio played."
        );
        return Ok(());
    }

    let max = seconds.map(std::time::Duration::from_secs);
    println!(
        "  playing through CoreAudio{} ...",
        max.map(|d| format!(" ({}s)", d.as_secs()))
            .unwrap_or_default()
    );
    spotifyre_core::playback::play_ogg_blocking(ogg, max).map_err(|e| anyhow::anyhow!("{e}"))?;
    println!("✓ playback complete.");
    Ok(())
}

fn cmd_selftest_audio(seconds: u64) -> anyhow::Result<()> {
    // Synthesized Ogg + stub-key round-trip, then real decode -> sink (audible).
    let ogg = include_bytes!("../../spotifyre-core/fixtures/tone_440.ogg").to_vec();
    let key = [0x11u8; 16];
    let mut buf = ogg.clone();
    spotifyre_core::crypto::decrypt(&key, &spotifyre_core::crypto::AUDIO_AES_IV, 0, &mut buf);
    spotifyre_core::crypto::decrypt(&key, &spotifyre_core::crypto::AUDIO_AES_IV, 0, &mut buf);
    anyhow::ensure!(buf == ogg, "decrypt round-trip mismatch");

    println!(
        "decrypt round-trip OK ({} bytes). Playing {seconds}s of 440 Hz...",
        buf.len()
    );
    spotifyre_core::playback::play_ogg_blocking(buf, Some(Duration::from_secs(seconds)))
        .map_err(|e| anyhow::anyhow!("{e}"))?;
    println!("audible output complete (real cpal sink).");
    Ok(())
}

fn cmd_ad_sim(ads: u32) -> anyhow::Result<()> {
    let mut e = AdEngine::new(AdConfig::default());
    let mut now = 0u64;
    let mut skipped = 0u32;
    for i in 0..ads {
        let actions = e.on_track_changed(now, true, 30_000);
        let did_skip = actions
            .iter()
            .any(|a| matches!(a, spotifyre_core::ads::AdAction::ReportState));
        if did_skip {
            skipped += 1;
        }
        println!(
            "ad #{:>2} now={:>5}ms consecutive={:>2} cooldown={} -> {} actions {}",
            i + 1,
            now,
            e.consecutive(),
            e.in_cooldown(now),
            actions.len(),
            if did_skip { "[SKIP]" } else { "[play-through]" }
        );
        now += 1000;
    }
    println!(
        "\nskipped {skipped}/{ads}; cap={} then 10-min cooldown (spec §9.6).",
        AdConfig::default().max_consecutive
    );
    Ok(())
}

/// `spotify-app-version` for header construction. The live value is scraped
/// from open.spotify.com at startup; `resolve` logs which set is live and falls
/// back to the pinned floor. The CLI does not scrape (offline-first), so it logs
/// the fallback honestly.
fn pinned_app_version() -> &'static str {
    use spotifyre_core::appversion::{resolve, AppVersionSource};
    match resolve(None) {
        AppVersionSource::Scraped(_) => unreachable!("CLI passes None"),
        AppVersionSource::PinnedFallback(_) => spotifyre_core::appversion::PINNED_APP_VERSION,
    }
}

fn hostname() -> String {
    std::env::var("HOSTNAME")
        .ok()
        .or_else(|| {
            std::process::Command::new("hostname")
                .output()
                .ok()
                .and_then(|o| String::from_utf8(o.stdout).ok())
                .map(|s| s.trim().to_string())
        })
        .unwrap_or_else(|| "mac".to_string())
}
