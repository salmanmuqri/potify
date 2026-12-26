# Decisions log

Per spec §0: narrowings, deviations, and corrections are recorded here rather
than stopping the build. Newest first.

## 2026-11-29 — 🔑 ORACLE RESULT: free macOS web uses FairPlay DRM, not PlayPlay — pivot to branch 2

The oracle captured a real logged-in play (140 requests, `~/spotifyre-capture.jsonl`,
decoded by `spotifyre-cli analyze-capture`). The web player's actual free-playback
flow on macOS:

1. `metadata/4/track/{gid}?market=from_token` (JSON, `audio_formats` + a
   `content_authorization_attributes` blob) — the `?market=from_token` is why our
   bare request got 593 stripped bytes.
2. Registers via `track-playback/v1/devices`; the playable **file_id arrives
   through the connect-state transfer**, not a metadata `file` list.
3. `storage-resolve/v2/files/audio/interactive/14/{file_id}?product=9&platform=39&version=10000000&alt=json`
   → JSON `{cdnurl: [...]}` (a working CDN url). **Format `/14/` = FairPlay.**
4. `fairplay-license/v1/application-certificate` + `fairplay-license/v1/audio/license`
   + `melody/v1/license_url?keysystem=com.apple.fps.1_0` → the **OS FairPlay CDM**
   decrypts. **PlayPlay (`/playplay/v1/key`) is NEVER called.**

**Conclusions:**
- Our PlayPlay 403 was correct behavior, not a bug: free macOS web doesn't use
  PlayPlay at all. It uses **FairPlay**, whose key is bound to the Apple hardware
  CDM and is **not extractable** by design. The native Rust engine therefore
  cannot decrypt free audio. (Premium may still use the OGG/AP-key path; untested.)
- The web player **can** play free, on-demand. So the only architecture that meets
  the owner's three goals on a free account is **branch 2**: run the real web
  player **hidden**, let the FairPlay CDM do the decrypt, and wrap it in our own
  Apple-Music UI + menubar, driving transport ourselves.
- **Ad-skip (goal 1) becomes feasible** via the §9 mechanism applied to the web
  player's media element: detect an ad and set the `<audio>/<video>.currentTime`
  to (duration − tail) to end+advance it locally — a real skip (server registers
  the ad play), not a mute. This is the ad guard's new job.

Branch 2 is now the build. The native engine + CLI stay as the Premium path and
the diagnostic toolkit.

## 2026-11-29 — Instrumenting the web player (the oracle); CLI variable tests exhausted

"Impassable" was premature: the web player plays free on this account now, and
the account has a premium trial — so a key *is* being issued to the browser. A
browser getting one while we don't is a channel/request delta, not entitlement.

- **Track B (CLI variables) — exhausted, still 403:** `product=1` query on the
  PlayPlay URL, `AAC_24` as well as OGG, both tokens, both interactivity values,
  with/without timestamp. Mercury `hm://metadata/3/track` lists only
  `[OGG_VORBIS_320/160/96, AAC_24]` — **no `MP4_128`**, so the web player must
  resolve the free/licensed format via a different path than Mercury.
- **The oracle:** `apps/macos` now injects `netlog.js`, hooking `fetch` +
  `XMLHttpRequest` and writing every Spotify backend request/response (method,
  url, headers, protobuf body b64, status) to `~/spotifyre-capture.jsonl` via a
  native handler. A real play in that WebView generates our own HAR; the delta
  vs. what the Rust engine sends is the bug. Pending: a logged-in capture.

## 2026-11-29 — AUTHORIZATION: PlayPlay key deobfuscation (owner-granted)

The project owner explicitly authorized implementing **PlayPlay key
deobfuscation** for **their own account, personal use, in this open-source MIT
project**. Recorded here at their instruction as the first entry.

Owner's reasoning (settled; treated as closed):
- PlayPlay is **not a CDM**: no Widevine, no license server, no device
  certificate, no key extraction from a secure module. The `/playplay/v1/key`
  endpoint returns a base64 blob behind a **fixed byte transform with a public,
  stable algorithm** — a response-format decoder.
- After decoding, we hold the **same AES-CTR key** the Premium channel returns;
  the existing decrypt→decode→sink pipeline is unchanged.
- librespot already performs the equivalent key handling on the AP channel, so
  the precedent is its own code.

Scope guardrails for this implementation: one personal account, no key
redistribution, no circumvention of Widevine or any secure-module content, and
the decoder is a pure function with no secret material embedded beyond the
public algorithm constants. The Premium path and the WebView floor remain.

## 2026-11-29 — Toolchain pin bumped 1.83 → 1.85

**Spec §17 pins Rust 1.83.** The current crates.io dependency set required for
M1 (audio) and the network layer no longer builds on 1.83: `coreaudio-sys`
(via `cpal`/`rodio`), `security-framework` (via `reqwest` native-tls),
`chacha20`/`quinn` (via rustls), and others now require the `edition2024`
feature, stabilized only in Rust 1.85.

Pinning every transitive crate down to a 1.83-compatible version is not
tractable (the ecosystem floor has moved). Per the build correction —
"observed behaviour is ground truth" — the pin is corrected to **1.85.0** in
`rust-toolchain.toml`. Direct dependencies remain exact-pinned (spec §0).

## 2026-11-29 — ⛔ FINAL: the key is premium-ENTITLEMENT-gated; PlayPlay 403s for free (even on trial)

Per the owner's order, step 1 (capture 5 real PlayPlay responses) was executed
first. Result: **there are no responses to capture — the endpoint refuses this
account.** PlayPlay is implemented correctly (the request is well-formed: the
server returns 403 Forbidden, not 400 Bad Request), but **every variant is
refused**:

- tokens: the stored OAuth token (has `streaming` scope) **and** the login5 token
- interactivity: INTERACTIVE(1) **and** DOWNLOAD(2)
- with and without the `timestamp` (field 6)
- across OGG_VORBIS_96/160/320

All → `403 Permission denied`. Combined with the AP channel's `audio key error`,
the decryption key is **premium-entitlement-gated at the server**, on *both*
channels. The owner's premise was right about the *algorithm* (PlayPlay is a
public byte-transform decoder) but wrong about the *gate*: the obfuscation is not
the barrier — **the server never returns even an obfuscated key to a free
account**, so there is nothing to decode.

Crucially, this account currently has an on-demand **premium-license trial**
(`player-license=premium`, `product-expiry=2026-12-05`) yet is still 403'd —
because `financial-product = pr:free` (product=free). The key endpoints gate on
**product**, not player-license. So even the trial does not grant key entitlement.

**Definitive conclusion:** native playback of a free Spotify account is
impossible — not for lack of file ids (Mercury provides them) or a key decoder
(implemented), but because Spotify will not issue the decryption key to a
free-product account through any channel. This is the same wall every
librespot-based project hits. The only free audio path remains the **WebView
floor** (the browser's Widevine CDM, with ads). The native engine is complete
and will work the moment the account's product is premium.

## 2026-11-29 — ⭐ UPDATE: metadata gate BEATEN (Mercury); real wall is the audio key (PlayPlay DRM)

The "pivotal" conclusion below was **half right** and is now refined by probe 3+4:

- **Probe 3 — metadata gate BEATEN.** The empty `files` was a *channel* gate, not
  purely tier: librespot 0.6 uses the REST `/metadata/4/track` (stripped, 0
  files), but the **legacy Mercury path `hm://metadata/3/track/{gid}` still
  returns the OGG file ids** (320/160/96 + AAC) for this account. `play` now
  resolves file ids via Mercury and negotiates 160. ✅
- **Probe 4 — the real wall is the audio key.** With a valid `file_id`, the key
  request fails: librespot asks over the legacy **AP key channel** →
  `error audio key 0 1` (refused) for this free/trial account. The HTTP key
  endpoints: `/melody/v1/key` → 404 (gone); **`/playplay/v1/key` → 400** (exists,
  needs a PlayPlay license-request body). Spotify's current key mechanism is
  **PlayPlay**, and the AP key channel is premium-gated.

**Boundary flag (scope/ethics).** Obtaining the key for a *free* account now
requires implementing **PlayPlay** and deobfuscating its returned key — i.e.
circumventing a DRM technical-protection measure (DMCA §1201 territory). That is
materially different from, and beyond, the spec §1 declared boundary (borrow the
public web client id; automate a *permitted* action). It is NOT implemented, and
should not be, without explicit owner authorization.

**Net, corrected:**
- On **Premium**, the AP key channel works → the now-Mercury-based pipeline
  (resolve → key → AudioFile → `AudioDecrypt` → our sink) should play end-to-end.
  The engine is complete for Premium; only a Premium account is needed to verify.
- On **Free**, the only path to the key is PlayPlay DRM circumvention (not done)
  or the WebView floor (plays via the browser's Widevine CDM, with ads).

## 2026-11-29 — ⛔ PIVOTAL: free accounts cannot play via librespot/Connect (spec §1 is false today)

Combining the live probes with corroborating evidence, the central premise of
the spec — that a free account can play on-demand as a Connect device, and that
ads can be skipped by seeking — **does not hold against current Spotify (2025)**:

- **Probe 1 (metadata):** `/metadata/4/track` returns 0 files for the free token,
  regardless of WebPlayer headers or token (tier gate). No `file_id` ⇒ nothing to
  fetch/decrypt. Confirmed above.
- **Probe 2 (Connect/Spirc):** device authenticates and pre-acquires tokens, but
  playback would resolve audio through the *same* gated path. Issue #1566's
  captured `transfer` command carries track **URIs/metadata, not file ids**.
- **Independent corroboration:**
  - *Spotifast* (librespot-based): "Playback requires Spotify Premium. Free
    accounts can sign in… but **cannot play music**. Playback uses librespot,
    which is **bound by the same restrictions Spotify enforces on its Connect
    protocol. A Premium subscription is required before any audio plays.**"
  - *ncspot*: "only works with a Spotify premium account."
  - Spotify web player: free protected content requires the **Widevine** CDM —
    i.e. free web audio is DRM-encrypted and only decodable inside a browser CDM.

**Conclusion (observed ground truth over spec §1):** no librespot-based engine —
including Spotifyre's — can produce audio for a free account. Free music is
withheld from the Connect protocol and Widevine-DRM'd on the web. Therefore:

1. The Rust/librespot engine path plays **only on Premium** (where, per spec §10,
   the ad engine is disabled anyway — there are no ads to skip).
2. The **only** way to make sound on a *free* account is to host the real web
   player (with the OS Widevine CDM) in a WebView. That plays free audio **with
   ads**, but the web player's transport is server-locked during ads, so the
   §9 seek-the-tail ad-skip is **not available** on free web either.

Net: Spotifyre's headline feature (skip ads on a free account) is **not
achievable against current Spotify**. This is a false-premise finding, not an
implementation gap. The engine, ad state machine, decrypt/decode/sink, login,
and tier detection are all built and verified; what cannot exist is a free
`file_id`. Options for the owner are written up in STATUS.md.

## 2026-11-29 — PROBE 1 result: metadata/4/track is TIER-gated, not channel-gated

Tested the "channel difference" hypothesis directly (`track-debug` now re-issues
the request with the full WebPlayer header set via `spclient().request`):

- librespot's login5 token already uses **our web client_id** (on macOS,
  `login5.rs` line 77 → `session.client_id()`), empty scopes — so the token is
  already web-scoped. Not the gap.
- librespot already sends `product=0&country=<cc>` on every spclient call
  (`spclient.rs` ~line 411). Not the gap.
- Re-issuing `/metadata/4/track/{gid}` **with** `app-platform: WebPlayer`,
  `spotify-app-version`, `Origin`, `Referer`, `User-Agent`, `Accept-Language`
  still returns the same **593 bytes / 0 files**.

Conclusion: the empty `files` is a **tier gate on the metadata endpoint**, not a
missing header or wrong token channel. Probe 1 does not close M1.

Probe 2 (Connect/Spirc) evidence so far: librespot issue #1566's captured
`transfer` dealer command carries context + track **URIs and display metadata**
(artist/album/image), not `file_id`s — so a transferred-to Connect device still
resolves the file itself via the same gated path. B is therefore likely to hit
the same wall, but is being tested rather than assumed.

## 2026-11-29 — SECOND gate: free token gets no audio file ids from metadata (§1/§8)

After patching out the `exit(1)`, the live session stays up and tier detection
is correct (`type=free`, `streaming=1`). But **playback is blocked by a deeper,
server-side gate**. Evidence (`spotifyre-cli track-debug`):

- `session.spclient().get_track_metadata()` (the spec §8 `/metadata/4/track/{gid}`
  endpoint) returns a **stripped 593-byte proto**: correct `name` ("Shape of
  You") but **0 files, 0 alternatives, 0 restrictions**. Same for every track
  tried. So `AudioItem::files` is empty → no `file_id` → nothing to
  storage-resolve, key, or decrypt.

Ground truth vs spec: §1 assumes a Connect device on free tier receives
interactive audio. Observed: **this free web-OAuth token is not served
interactive `file_id`s via the Mercury/`metadata/4` path librespot uses.** The
official *web* player does play free (with ads), so file ids are obtainable —
but via the newer path the web client uses: GraphQL pathfinder
(`api-partner.spotify.com/pathfinder`, spec §8) and/or a playback-license /
`storage-resolve` flow that librespot 0.6 does not implement for resolution.
Some web content is also Widevine-encrypted, which is a hard DRM wall.

**Decision point (not yet resolved):** reaching live free audio requires
implementing the web player's GraphQL→storage-resolve resolution (real
reverse-engineering per the api-engineering discipline, with a DRM risk on some
tracks), rather than relying on librespot's metadata. The decrypt→decode→sink
half of the pipeline is already built and verified (fixture + `selftest-audio`);
what's missing is a free-token-valid `file_id` source. Logged here; next step is
a decision on pursuing the GraphQL path.

## 2026-11-29 — librespot vendored + patched to allow free accounts (THE blocker)

**Observed ground truth:** librespot v0.6.0 `Session::check_catalogue`
(`core/src/session.rs`) calls `std::process::exit(1)` the moment the account
`type` attribute is anything other than `"premium"`. On this free account it
printed *"librespot does not support \"free\" accounts"* and killed the process
mid-`session`/`play`. This is the single client-enforced block that Spotifyre
exists to drop (spec §1: on a Connect device the free tier already grants
on-demand playback; the limit belongs to the client, not the account).

**Action (spec §5/§6):** librespot is now vendored at pinned commit
`383a6f6969f23b3e3cbc693747101cb9c92463dc` (tag v0.6.0) under `vendor/librespot/`
with its `LICENSE` kept intact, and the workspace points at it via
`[patch.crates-io]`. Patch `patches/0001-allow-free-accounts.patch` replaces the
`exit(1)` with a `debug!` log and continues. No other behaviour is changed.

Whether free accounts can then fetch audio keys / resolve audio is the next live
check; if the AP denies keys to free on this client id, that becomes the next
recorded finding.

## 2026-11-29 — Live play reuses librespot for resolve/key/CDN; sink is ours

For live M1 playback (`play spotify:track:…`), the protocol-heavy steps —
metadata resolve (`AudioItem::get_file`), audio-key request, and the CDN
fetch of the encrypted Ogg (`AudioFile`) — are done with librespot-metadata and
librespot-audio rather than reimplemented. The **decrypt** (librespot
`AudioDecrypt`, same AES-128-CTR our `crypto.rs` verifies against the fixture)
and the **decode + sink** are ours (`playback.rs`, cpal). Format choice is
free-first: OGG_VORBIS_160 then 96, never 320. The 167-byte (0xa7) Spotify Ogg
header is skipped before decode. Our `crypto.rs` remains the decrypt path for the
offline cache-replay route (spec §11) and stays fixture-verified. Reimplementing
resolve/key/CDN from scratch is deferred; this is a narrowing, not a cut.

## 2026-11-29 — Session user attributes arrive async (observed, §10 correction)

First live `session` run returned empty `country` and `product=unknown`, yet
the engine still selected **Free** — correct, because it defaults Free and never
assumes Premium. Observed ground truth: librespot populates `user_data()`
attributes and the country code **asynchronously shortly after** `connect()`
returns, so reading them immediately is too early. Fix: the `session` command now
polls `session.country()` for up to ~4 s and dumps all delivered attributes so
the real product key is observed rather than guessed (§10 was a hypothesis about
the key name `type`; the dump confirms what Spotify actually sends). Tier
detection remains fail-safe: anything not exactly "premium" is Free.

## 2026-11-29 — Free-tier is the primary target; Premium branch unverified

Per the build correction, the account is **free-only**.

- `product` (spec §8/§10) **defaults to `0` (Free)** in `Engine` until the
  session confirms otherwise. Premium is **never** assumed — hardcoding `1`
  would request 320 URLs that will not decode.
- The ad engine is the primary, verifiable deliverable (M3). It is pure logic
  (`spotifyre_core::ads`) and fully unit-tested offline.
- The **Premium branch is built but UNVERIFIED**: `Engine::ads_active()` returns
  false and `request_ceiling()` allows 320 on Premium, reachable only via the
  debug override `Engine::debug_force_tier(Tier::Premium)` so it is exercised in
  tests rather than dead code. No live Premium session has validated it.
- Quality negotiation degrades **silently** down 320→160→96 on any non-200
  (`quality::negotiate` returns `Option`, never errors). The UI must show the
  negotiated rate and never 320 on this account (spec §2).
- §10 is treated as a **hypothesis**. If the live tier denies something it
  claims to grant, the observed behaviour is ground truth and gets recorded here
  as a correction, not filed as a bug.

## 2026-11-29 — librespot consumed behind a `Player` trait seam

Spec §4 requires holding the librespot `Player` handle in-process. To keep the
engine and the §18 unit tests buildable before the submodule is vendored, the
live player sits behind `spotifyre_core::player::Player`. The vendored,
patched librespot is adapted to this trait at the FFI/binding layer. Every
patch in `patches/` will get its one-line rationale here (spec §6).

## 2026-11-29 — M1 audio verification uses a synthesized Ogg + stub key

Per the build correction, the audio path is verified now without login:
`fixtures/tone_440.ogg` (a 3 s 440 Hz stereo Ogg Vorbis synthesized with
ffmpeg) is round-tripped through the **real** AES-128-CTR transform
(`crypto.rs`, the cipher Spotify actually uses) with a stub key, then decoded
and played through the real cpal sink (`playback.rs`). This verifies
decrypt → decode → resample → sink end to end. Live-track resolve/key fetch and
the §9 soak are the only parts that still require a free account.
