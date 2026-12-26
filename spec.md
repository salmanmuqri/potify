# Spotifyre — Spec

**Status:** build spec v1.1
**Audience:** Claude Code (implementer)
**Target:** macOS 13+ (menu bar app) and Android 9+ (APK, sideload)
**Licence:** dual MIT / Apache-2.0

---

## 0. How to read this

Read the whole file before writing code. Then work M0 → M8 in order.

- Do not stop to ask permission between milestones. Build, compile, run, continue.
- Do not stub a milestone to move on. Narrow it and record the narrowing in `docs/decisions.md`.
- Never replace working code with a placeholder. No `TODO` inside M0–M4.
- Every milestone ends with its own acceptance checks passing on real hardware.
- Prefer editing working code over rewriting it.
- Pin every dependency. No `*`, no `latest`.
- **Scope is settled.** Don't re-litigate it mid-build. If something is genuinely wrong, write it in `docs/decisions.md` and keep going.

---

## 1. What this is

An unofficial Spotify Connect speaker. It registers as a device on the account, decodes and plays through the local audio stack, and lets the user transfer playback to and from the official app in both directions.

It differs from stock librespot in four specific, declared ways. They are the reason the project exists and they are all in scope:

1. It plays as a **web player**, sending the public web client ID and the headers the browser sends.
2. It **skips ads**, playing a quarter second of each and advancing.
3. It uses the free tier the way a Connect device is already allowed to: on-demand playback, unlimited skips.
4. It keeps **decrypted audio on disk** as a local convenience cache.

### The honest argument for each

Read these, because they're what the README will say and what every "is this allowed?" question gets answered with.

**Ads are skipped, not blocked.** No DNS blackhole, no proxy stripping, no muting the stream. The ad loads, plays for ~250 ms, and is advanced past — which is exactly what a free user does by hand, at a cost of one of their skips. We automate a permitted action; we don't remove the ad system.

**The limits we drop are client-enforced, not account-enforced.** On a Connect device the free tier already grants on-demand playback and unlimited skips. The six-per-hour cap belongs to the mobile client, not to the account. Spotifyre declares itself a Connect device, so it receives what a speaker receives. It isn't upgrading the account; it's holding the account to the rules of the device class it declares.

**The web-player identity is borrowed from the public web build, not spoofed.** The client ID is printed in the source of every `open.spotify.com` page. The headers are the ones a browser sends. Functionally Spotifyre is a web player with a different front-end, and it says so in the header set rather than hiding behind a generic agent string.

**The cache is a convenience copy, not Offline.** Decrypted audio is kept so a replayed track doesn't re-download. Nothing is licensed, nothing is promised to survive a restart, and a subscriber's real offline library still lives in the official app. It is deliberately not called Offline anywhere in the UI.

### And the part that matters

None of this is endorsed by Spotify and none of it is guaranteed. What it is: a client speaking the same protocol as the official ones, against endpoints that answer anyone who asks, automating actions the tier already permits. librespot has done precisely this in the open since 2015. The realistic failure mode has been "needs a patch after an update," not account action.

The spec does not claim ToS compliance, because it can't. It claims the above, which is checkable.

---

## 2. Claims boundary

Hard limits on what the project may say about itself. Violating these is a bug.

| Don't claim | Because |
|---|---|
| "Ad-free" | 250 ms of each ad plays. Podcast ads are in-band and unskippable. |
| "Premium for free" | Free caps at 160 kbps, no 320, no true Offline. |
| "Unlimited" | Real limits remain elsewhere in the free tier. |
| "ToS-compliant" | Unverifiable. Say "may conflict with the ToS." |
| "Official" | It isn't. Say "unofficial" in the first sentence of the README. |
| Spotify branding | Nominal mention only. No logo, no wordmark beyond the name, no Spotify green as the accent colour. |

UI must be honest too: show a brief "ad skipped" flash so the user sees it happen, and show the actual negotiated bitrate rather than a configured one. If a track is 160 because the account is free, the UI says 160.

---

## 3. Goals

1. Skips ads within ~800 ms with the tail still played, so the server logs the ad and doesn't stack replacements.
2. Plays on-demand and without a skip cap by being a well-behaved Connect device.
3. Apple Music-grade UI on both platforms, one engine, two thin views.

### Non-goals

Podcasts beyond best-effort, local files, social features, collaborative playlists, Windows/Linux UI, notarization with a paid team, Play Store distribution.

---

## 4. Architecture

```
      ┌────────────────────┐          ┌─────────────────────┐
      │ macOS (SwiftUI)    │          │ Android (Compose)   │
      │ MenuBarExtra+Window│          │ MediaSessionService │
      └─────────┬──────────┘          └──────────┬──────────┘
                │        uniffi (in-process)     │
                └───────────────┬────────────────┘
                                ▼
                    ┌───────────────────────┐
                    │    Spotifyre-core (Rust)   │
                    │ session·player·ads·   │
                    │ connect·cache·state   │
                    └───────────┬───────────┘
                                ▼
                    ┌───────────────────────┐
                    │  librespot crates     │
                    │  vendored, pinned     │
                    └───────────────────────┘
```

One engine, embedded in-process via uniffi. No daemon, no ports, no IPC layer. librespot is consumed as library crates so we hold the `Player` handle — a spawned binary has no return channel and `--onevent` is one-way.

---

## 5. Repository layout

```
Spotifyre/
├── Cargo.toml
├── crates/{Spotifyre-core,Spotifyre-ffi,Spotifyre-cli}/
├── vendor/librespot/          # submodule, pinned commit, patches in patches/
├── proto/                     # pinned + checksummed
├── apps/{macos,android}/
├── docs/{spec,protocol,decisions}.md
├── LICENCE-MIT  LICENCE-APACHE  NOTICE
└── .github/workflows/
```

---

## 6. Licence and attribution

Dual MIT / Apache-2.0, matching librespot's MIT so the vendored tree stays compatible. `NOTICE` names librespot and its authors. README credits librespot in the first section, not a footnote — the engine is theirs, the UI and the four deltas above are ours. Keep the submodule's `LICENCE` file intact. Every patch in `patches/` gets a one-line rationale in `docs/decisions.md`.

---

## 7. Auth and session

PKCE flow via librespot's OAuth path, redirect `http://127.0.0.1:{port}/login`. `ASWebAuthenticationSession` on macOS, Custom Tab on Android.

- Persist `credentials.json` — Keychain (`kSecAttrAccessibleAfterFirstUnlock`), EncryptedSharedPreferences/Keystore on Android.
- Refresh at 80 % of lifetime, single-flight, one retry on `401`, then surface re-login.
- `sp_dc` cookie import as a fallback for regions where the authorize page misbehaves.
- `device_id`: 40 hex, generated once, persisted, never regenerated.
- `device_name`: `Spotifyre ({hostname})` / `Spotifyre ({model})`. `device_type`: `Computer` / `Smartphone`.
- `client_id`: `65b708073fc0480ea92a077233ca87bd`.

---

## 8. Endpoints

| Purpose | Call |
|---|---|
| Discovery | `GET https://apresolve.spotify.com/?type=accesspoint&type=dealer&type=spclient` |
| Refresh | `POST https://login5.spotify.com/v3/login` |
| Client token | `POST https://clienttoken.spotify.com/v1/clienttoken` |
| Dealer socket | `wss://{dealer}/?access_token={sp_t}` |
| Device register | `PUT https://{spclient}/connect-state/v1/devices/{device_id}` |
| Peer command | `POST https://{spclient}/connect-state/v1/player/command/from/{from}/to/{to}` |
| Cluster | `GET https://{spclient}/connect-state/v1/cluster` |
| Report state | `PUT https://{spclient}/connect-state/v1/player/state` |
| Resolve | `GET https://{spclient}/storage-resolve/v2/files/audio/interactive/{file_id}?product={p}&country={cc}&fileformat={fmt}` |
| Audio key | `GET https://{spclient}/melody/v1/key/{track_gid}/{file_id}` |
| Lyrics | `GET https://{spclient}/color-lyrics/v2/track/{id}?format=json&vocalRemoval=false&market=from_token` |
| GraphQL | `POST https://api-partner.spotify.com/pathfinder/v1/query` |
| Web API | `https://api.spotify.com/v1/...` |

Headers on every spclient call:

```
Authorization: Bearer {sp_t}
client-token: {granted}
app-platform: WebPlayer
spotify-app-version: {scraped from open.spotify.com at startup}
User-Agent: Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36
Origin: https://open.spotify.com
Referer: https://open.spotify.com/
Accept-Language: en
X-Spotify-Connection-Id: {from dealer}
```

`fileformat`: `OGG_VORBIS_96|160|320`. `product`: `0` free, `1` premium. Fall back 320→160→96 on non-200. One dealer socket, `429` backoff with jitter, pathfinder cached 5 min, max 4 parallel resolves.

---

## 9. Ad-skip engine

`Spotifyre-core::ads`. Trigger on `PlayerEvent::TrackChanged` when `AudioItem::Ad`, `is_ad == true`, or `track_id().is_none()` on an interactive item. Ignore `AudioItem::Episode`.

1. Read `duration_ms`. If `>= 1000`, schedule `seek(duration_ms - 250)`.
2. Let `EndOfTrack` fire and let librespot advance normally. **Do not call `next()`** — seeking to the tail makes the server register the ad, which is what prevents stacking.
3. Unknown or zero duration: `seek(30_000)`, then `next()` after 400 ms.
4. Mute for the tail, restore on the next non-ad `TrackChanged`. Restore value lives in engine state, not the UI.
5. Push state to `PUT .../player/state` immediately after.
6. Dwell guard: 300 ms minimum per ad. `max_consecutive` 20, then pause skipping 10 min.
7. Emit `AdSkipped { duration_ms, consecutive }` for the UI flash.

Config: `ads.enabled`, `tail_ms` (250), `mute` (true), `min_dwell_ms` (300), `max_consecutive` (20).

Acceptance: free account, 3-hour soak — zero ad audible past 1.5 s, zero skip-limit banner, ≤1 stall, official app's cluster view stays consistent.

---

## 10. Free-tier handling

- **Skips:** 30 consecutive manual skips must succeed.
- **On-demand:** arbitrary track start must work. If the server forces `options.shuffling_context`, honour it and expose an unshuffle toggle that re-issues `play` with `false`.
- **Restrictions:** mirror `PlayerState.restrictions` in the UI, but the ad engine bypasses `disallow_seeking` deliberately.
- **Quality:** request `VeryHigh`, walk the fallback chain, display the negotiated rate.
- **Premium:** detect via session product — unlock 320, disable the ad engine, keep everything else identical.
- Free tier is the moving target. Note in `decisions.md` if a behaviour stops matching §1.

---

## 11. Audio pipeline and cache

Decrypt in memory, decode Ogg, resample to device rate, DSP, sink. No files on the playback path.

- macOS: `cpal`/`rodio`, device selection, exclusive mode, fixed 44.1/48 kHz.
- Android: custom backend to `AudioTrack` (`PERFORMANCE_MODE_LOW_LATENCY`, `USAGE_MEDIA`), `AudioFocusRequest`, duck/pause on loss, A2DP absolute volume.
- Gapless: preload 10 s before end. Crossfade 0–12 s. ReplayGain, 10-band biquad EQ, both bypassable.

**Cache:** decrypted Ogg keyed by `file_id`, LRU, 8 GB default, prunable, per-account, in Application Support / `getExternalFilesDir`. Never labelled "Offline" — labelled "Cache", with the size shown and a Clear button. Wipe on logout.

---

## 12. Control surface

```
login/logout/authState
search/album/playlist/artist/track
libraryAlbums/libraryPlaylists
playContext/playTrack/pause/resume/seek/next/previous
setVolume/setShuffle/setRepeat
queue/queueAdd/queueRemove
devices/transferTo
lyrics/settings/setSettings
stateStream -> Stream<PlayerSnapshot>
```

`PlayerSnapshot`: `{status, item, positionMs, durationMs, volume, shuffle, repeat, queue, quality, isAd, restrictions}`. Max 10 Hz, coalesced.

---

## 13. macOS app

SwiftUI, macOS 13+, not sandboxed, `LSUIElement` false.

- `MenuBarExtra` `.window`, 340×460: artwork with dominant-colour glow, title/artist, transport, scrubber, next-up, "Open Spotifyre". Icon states: idle / playing (animated bars) / ad-skip flash.
- `NavigationSplitView`, 220 pt sidebar (Listen Now, Browse, Library, playlists), Now Playing with 420 pt hero, `matchedGeometryEffect` from mini, queue on trailing edge.
- Tokens: accent `#FA243C`, radii 8/12/16, SF Pro Display 34/28/22/17/15/13, `.ultraThinMaterial`, 1 px hairlines, hidden title bar, unified compact toolbar. Track tables 28 pt rows, hover index→play, no zebra.
- `MPNowPlayingInfoCenter`, `MPRemoteCommandCenter` (play/pause/toggle/next/prev/seek/like), `SMAppService` login item, `spotify:` URL service.
- Ad flash: 1.2 s capsule, "Ad skipped", top-trailing of the player panel.

Install: ad-hoc signed, DMG via `create-dmg`, GitHub Release + Homebrew cask. Document `xattr -dr com.apple.quarantine`.

---

## 14. Android app

Kotlin, Compose, minSdk 26, targetSdk 35.

- `MediaSessionService` + `SimpleBasePlayer` over the engine. `MediaSession`, notification, lock screen, AVRCP, Auto browse best-effort. `mediaPlayback` foreground type, wakelock only while playing.
- `BottomSheetScaffold`, `PartiallyExpanded` 56 pt mini player, drag to expand. Tabs Home/Search/Library/Queue, M3 expressive nav.
- Full player: 320 dp hero, dominant-colour gradient, `blur` backdrop, queue sheet, lyrics toggle. Surface `#0B0B0F`/`#F5F5F7`, accent `#FA243C`, radii 8–12 dp, bundled Inter, 34/28/22/17/15 sp.
- `sharedElement` mini→full. `Palette` cached per album. `fontScale` 0.85–2.0, reduce-motion, TalkBack labels.
- Ad flash: snackbar-free 1.2 s pill above the mini player.

Install: universal APK + `arm64-v8a` split, repo keystore, GitHub Release with `versionName` in the tag, Obtainium-compatible.

---

## 15. Data model

Room / SQLite mirror of the engine cache: `albums, artists, playlists, tracks, playlist_items, recent, settings, cache_index`. Cursor pagination 50/page, account-scoped, wiped on logout.

---

## 16. README positioning

Ship these sections verbatim in shape. This is the honesty layer — it is part of the deliverable, not documentation polish.

**Opening line:** "Spotifyre is an unofficial Spotify Connect speaker for macOS and Android with an Apple Music-style interface."

**"What it does that librespot doesn't"** — the four deltas, each with its §1 paragraph.

**FAQ:**

- *Is this legal?* "Not endorsed by Spotify, and it may conflict with their ToS. It speaks the same protocol as the official clients against endpoints that answer anyone. librespot has done this openly since 2015. The realistic risk is it needs a patch after an update, not that your account gets actioned."
- *Do I need Premium?* "No. Free works, with ads and 160 kbps. Premium removes both. Spotifyre skips ads automatically; on Premium there are none to skip."
- *Will I get banned?* "Rarely. No guarantees. Keep one install per device and don't run it on a dozen machines under one account."
- *Why not just use librespot?* "librespot is a daemon with no UI. Spotifyre is the front-end, the ad handling and the cache."
- *Does it work with the official app?* "Yes, both directions. Transfer in and out from the device picker."
- *Where's offline mode?* "There isn't one. There's a cache. Offline is still the official app's job."
- *Why is my quality 160?* "Free account. That's the tier ceiling, not a bug."

---

## 17. Milestones

| # | Deliverable | Acceptance |
|---|---|---|
| M0 | Login, device register, dealer, `Spotifyre-cli devices` | Device appears in official app with correct name/type; transfer in succeeds, no audio |
| M1 | Decrypt, resolve, play one track | `Spotifyre-cli play spotify:track:…` — 3 min clean 44.1 kHz on CoreAudio |
| M2 | Connect commands, queue, context, state report | Transport controls drive both ways; cluster consistent |
| M3 | Ad engine, free-tier handling, quality chain | §9 and §10 acceptance |
| M4 | macOS UI | Menu bar, window, media keys, Now Playing, DMG; VoiceOver pass |
| M5 | Android core | Foreground playback, notification, lock screen, AVRCP |
| M6 | Android UI | Tabs, mini/full player, queue; TalkBack pass |
| M7 | Cache, EQ, crossfade, gapless, lyrics | Gapless album has no gap; cache prunes at cap |
| M8 | CI, releases, docs | Tagged release builds DMG + APKs; README steps verified clean |

Pins: NDK r27, `cargo-ndk`, Rust 1.83, Xcode 16, Gradle 8.9, uniffi 0.28.

---

## 18. Test plan

- Unit: ad state machine (burst, unknown duration, dwell, max_consecutive), quality fallback, queue arithmetic, snapshot coalescing.
- Integration: recorded fixtures for every §8 endpoint, replayed offline.
- Manual: macOS 14/15 Intel+ARM, Android 9/12/15, free+Premium, Wi-Fi/cellular, Bluetooth, AirPods, AirPlay, transfer loops, 4-hour soak, airplane mode mid-track.
- Consistency: 20 random operations, official app's cluster matches within 1 s.

---

## 19. Risks

| Risk | Mitigation |
|---|---|
| Protos drift | pinned+checksummed `proto/`, startup version check, readable "update needed" state |
| Device churn | one `device_id`, one socket, 429 backoff |
| Ad stacking | tail-play + `max_consecutive` |
| `restrictions` block seeking | bypass locally, re-report immediately |
| Free-tier policy shifts | §1 argument recorded, deviation logged in `decisions.md` |
| Android Rust friction | `cargo-ndk`, CI matrix, minimal FFI surface |
| Battery | decode off main thread, scoped wakelock |
| Gatekeeper / Play Protect | documented bypass, checksums on artifacts |

---

## 20. Open questions

AirPlay picker vs omit. Auto browse depth. Cross-device sync beyond cluster state. Localhost WebSocket mirror in v1. Resolve in `decisions.md`, don't block.

---

## 21. Style

Rust: `rustfmt`, `clippy -D warnings`, no `unwrap` outside tests, `thiserror`.
Swift: SwiftLint, `@MainActor` on view models.
Kotlin: ktlint, no `GlobalScope`, `StateFlow` only.
Commits: `feat|fix|chore|docs(scope): summary`. One milestone per branch.