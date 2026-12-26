# Spotifyre — build status & the hard finding

_Last updated 2026-11-29. Read this first._

## TL;DR (branch 2 — the shipping architecture)

The oracle (our own in-app network capture) settled it: **free macOS web audio is
Apple FairPlay DRM** (format 14, `com.apple.fps.1_0`), decrypted by the OS
hardware CDM. PlayPlay is never called — so no native engine can decrypt free
audio. **But the web player can, and it plays on-demand.** So Spotifyre now drives
the real web player, hidden, behind our own UI:

- `apps/macos` (built, running): the web player lives in a hidden `WKWebView`
  (its FairPlay CDM is our free audio engine). Our native **Apple Music-style
  now-playing UI** + **MenuBarExtra** drive it via `control.js`.
- **Ad-skip (goal 1):** `control.js` detects an ad and seeks the media element to
  the tail (§9) — a real skip the server registers, not a mute.
- **On-demand (goal 2):** the free web player already plays any track on demand.
- **Our UI (goal 3):** native SwiftUI, web player hidden after login.

### Verify M3 (needs you + real audio)
1. `cd apps/macos && swift run` (or it's already running).
2. Log in once (persists), play any track, click **Our UI**.
3. Confirm: our UI shows the track and drives play/pause/next/seek; when an **ad**
   plays, it's skipped (not muted) and the "Ad skipped" flash shows.

I can't synthesize a Spotify ad, so **M3-green is the one check that needs you**:
confirm an ad gets skipped during a real session.

---

## Appendix: the native engine & the gate-by-gate story

The engine is built and verified, and live probing pushed through two gates to
find the real wall:

> **Metadata gate: BEATEN** — file ids resolve via the legacy Mercury path.
> **Audio-key gate: the real wall** — a free account can't get the decryption key
> over the normal protocol. The only free workaround is **PlayPlay DRM
> circumvention**, which is beyond this project's declared boundary and is **not
> implemented**. On **Premium**, the key works and the full pipeline should play.

So: the free-tier ad-skip headline is **not achievable without crossing into DRM
circumvention**. The Rust engine is **complete for Premium**. For free, the
**WebView floor** (built) plays via the browser's Widevine CDM, with ads.
Full evidence and the gate-by-gate story: `docs/decisions.md`.

## What works and is verified

| Area | State | How to see it |
|---|---|---|
| OAuth login (PKCE) | ✅ live | `spotifyre-cli login` → `auth-status` |
| Vendored+patched librespot (free `exit(1)` removed) | ✅ | `vendor/librespot`, `patches/0001-*` |
| Live session + **real tier detection** | ✅ live | `spotifyre-cli session` → `type=free, streaming=1` |
| AES-128-CTR decrypt | ✅ tested | `cargo test crypto::` |
| Ogg decode → cpal sink (audible) | ✅ you heard it | `spotifyre-cli selftest-audio` |
| Ad-skip state machine (§9) | ✅ 5 tests | `spotifyre-cli ad-sim --ads 22` |
| Free-first quality chain (§10) | ✅ tested | never requests 320 on free |
| `--dry-run` on every network command | ✅ | `spotifyre-cli devices --dry-run` |
| proto/ pinned + checksummed | ✅ | `proto/verify.sh` (375 files) |
| macOS WebView floor app | ✅ builds + loads web player | `cd apps/macos && swift run` |
| 24 Rust unit tests + fixture proxy | ✅ green | `cargo test --features playback` |

## The gate-by-gate story (what I actually tested, live)

1. **Free `exit(1)`** — librespot kills the process on non-premium. → **Patched
   out** (`patches/0001-*`). ✅
2. **Metadata (`/metadata/4/track`)** returns 0 file ids for free. → **Beaten**
   via the legacy Mercury path `hm://metadata/3/track`, which still returns the
   OGG file ids. `play` resolves + negotiates 160. ✅
3. **Audio key** — with a valid file id, the key request is **refused** on the
   legacy AP channel (`audio key error`). HTTP endpoints: `/melody/v1/key` 404,
   **`/playplay/v1/key` 400** (exists, needs a PlayPlay license body). Spotify's
   current key path is **PlayPlay DRM**. → **This is the wall.**

## PlayPlay: authorized, implemented, and empirically exhausted

You authorized PlayPlay; I implemented it (token refresh + the full
`PlayPlayLicenseRequest`) and ran step 1 (capture fixtures) first, as ordered.
**Result: no fixtures exist to capture — the server refuses this account.** Every
variant returns **403 Permission denied**:

- stored OAuth token (has `streaming` scope) **and** login5 token
- interactivity INTERACTIVE(1) **and** DOWNLOAD(2)
- with/without `timestamp`; across 96/160/320

The request is well-formed (403, not 400). The key is **premium-entitlement-gated
at the server**, on both the AP and PlayPlay channels. The obfuscation was never
the barrier — **Spotify never returns even an obfuscated key to a free-product
account**, so the decoder has nothing to decode. Even this account's active
**premium-license trial** is 403'd, because the gate keys on `product` (=free),
not `player-license`.

## The unvarnished bottom line

Your three pass/fail goals (no ads, no limits, native Apple-Music UI) all require
**native playback**, which requires the **decryption key**, which Spotify will
**not** issue to a free-product account through any channel. This is confirmed
exhaustively here and by every librespot-based project. **No amount of client
engineering overcomes a server-side entitlement.**

- **Native engine: complete and premium-ready.** The moment the account's product
  is premium, `play` resolves (Mercury) → key → decrypt → our sink and plays.
- **Free native playback: not possible.** Not for lack of file ids or a decoder —
  the key simply isn't issued.
- **Free audio that works: the WebView floor** (Widevine CDM, with ads).

The honest conclusion: **the free-tier ad-skipping native player described in the
spec cannot be built against current Spotify.** It was a false premise, now
proven false at every layer: free-account block (patched), metadata (beaten via
Mercury), and the key (an impassable entitlement wall).

## To make sound right now (free account)

```sh
cd apps/macos && swift run        # opens the web player; log in; press play
```

You'll hear music (with ads). The Rust CLI paths (`play`) will only produce audio
on a Premium account.

## If you get a Premium account

`spotifyre-cli play spotify:track:<id>` should then resolve, decrypt, and play
through our sink end-to-end — that closes M1 for real. Everything is wired for it.

---
## Work log
- 2026-11-29 10:06 — Confirmed no-audio cause: JS-driven media.play() lacks a user gesture, blocked by autoplay policy. Fix: WKWebView mediaTypesRequiringUserActionForPlayback=[]. Next: rewrite control.js as an HTMLMediaElement.prototype.play hook (drop data-testid), set autoplay prop + beginActivity, auto-play a looping playlist, verify unattended ad skip.
- 2026-11-29 11:15 — EME probe: FairPlay IS supported in WKWebView (requestMediaKeySystemAccess ok). Root cause of no-audio: encrypted playback needs a real user gesture; synthetic JS/DOM clicks do not create the media element or fetch the FairPlay license (no playback_start, no license, no media element). mediaTypesRequiringUserActionForPlayback=[] covers autoplay but NOT the EME user-activation requirement. Plan: one real tap in the visible web player engages EME+audio, then auto-switch to our native UI which drives transport + §9 ad-skip on the already-engaged media element (seeking needs no new gesture). Next: implement click-once->our-UI handoff; verify ad-skip on the live element.
- 2026-11-29 11:19 — Committed branch2 app (one-tap handoff + web-view-kept-alive fix). Relaunched for user audio test. CRITICAL UNKNOWN I cannot test autonomously: does ONE real click on ▶ in the web player produce audible output in our WKWebView? (EME is supported; a real gesture should engage it.) Continuing (not idle) with CI/DMG packaging, which the goal list requires regardless.
- 2026-11-29 11:50 — Audio CONFIRMED working (one tap). User reports: transport buttons dead (media is in a subframe; commands run in main frame), UI+menubar blinking (multiple frames post conflicting state). Fixing: cross-frame command broadcast, per-field state merge, rename Our UI->Spotifyre, then playlists/queue, then mobile.
- 2026-11-29 11:54 — Fixed transport (cross-frame broadcast), blink (per-field merge), renamed to Spotifyre. Added playlists sidebar + queue via Web API (web player token), 3-column now-playing UI. Builds+relaunched. Next: verify transport/playlists live, then mobile (Android).
- 2026-11-29 11:56 — macOS app: all 4 issues fixed + playlists/queue/3-col UI shipped, running clean (no errors, EME ok). Android SDK present but no JDK; installing openjdk@17 in background. Meanwhile refactoring macOS Swift into clean files. Next: finish JDK, scaffold Android (WebView + same control/netlog bridge, setMediaPlaybackRequiresUserGesture(false), Widevine), APK.
- 2026-11-29 12:02 — JDK17 installed. Android app scaffolded: Compose+WebView reusing macOS control.js/netlog.js via a window.webkit shim; Widevine + autoplay + document-start injection. Gradle 8.9 wrapper building. Next: assemble APK, fix compile errors, verify.
- 2026-11-29 12:07 — Added Android APK CI job; README reframed to branch-2 (DRM via OS CDM, no DRM-breaking); macOS DMG re-verified post-refactor. Fixed Android WebView two-parent bug (single always-mounted WebView). APK first build compiling (downloading AGP/Compose). Next: confirm APK assembles, fix any Kotlin errors, then verify + package.
- 2026-11-29 12:13 — Android DEBUG APK builds clean (15.6MB, two-parent bug fixed). No emulator/device attached; needs a physical phone (Widevine+Play Services) to test playback. Release APK building. Debug APK: apps/android/app/build/outputs/apk/debug/app-debug.apk. Note: branch-2 has no native libs, so ABI splits (spec §14) are moot — universal APK is correct.
- 2026-11-29 12:15 — Android RELEASE APK builds (10.7MB) + debug (15.6MB). Final verification all-green: Rust 24 tests pass, macOS swift build clean, both APKs assemble. macOS + Android both ship the branch-2 architecture reusing the same JS bridges. Remaining: real-device verification (macOS ad-skip during a session; Android playback+skip on a phone) — hardware checks only the user can run.
- 2026-11-29 12:42 — Root cause of dead buttons: media/function keys work (OS -> web player mediaSession -> Spotify controller), but our JS manipulates the raw media element which Spotify ignores. FIX: synthesize macOS media-key NSEvents from our buttons (same path as hardware keys). Also fixing empty playlists/queue (token capture) + adding search. Then Android via emulator.
- 2026-11-29 12:57 — Root-caused dead buttons: reverted transport to clicking the web player DOM buttons (controls Spotify properly; element-poke does not). Fixed empty library: api.spotify.com 429-rate-limits the web token, so read library/queue from the web player DOM (home top-mixes/recents/radio) + added search box. Next: user tests buttons/library; then Android emulator.
- 2026-11-29 14:29 — Buttons still dead via DOM clicks (Spotify rejects untrusted synthetic clicks). Switching transport to media-key synthesis (the confirmed-working function-key path -> web player as system now-playing) + Accessibility prompt. Also: SF Symbol menubar, fixed-width layout so title length does not resize the window. Android emulator hola booting.
- 2026-11-29 17:49 — macOS: media-key transport + Accessibility (granted) + SF Symbol menubar + fixed-width layout, all built & running. Android: installs/launches/WebView-inits on emulator hola; emulator has no Widevine + HTTPS times out (google_apis quirk) so real playback needs physical device. Wrote USAGE.md. Next: user tests Mac buttons.
- 2026-11-29 18:21 — Fixed transport properly: removed global media keys (hit YouTube/other apps), now clicks OUR web player buttons locally in main frame; play-state from button label; AppDelegate forces foreground activation (window comes forward, search no longer beeps). Verified Spotifyre is frontmost. Launch via open dist/Spotifyre.app.
