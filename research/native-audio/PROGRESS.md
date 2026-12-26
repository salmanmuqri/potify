# Native Android audio — RE progress log

Goal: play free-tier Spotify audio natively on Android (ExoPlayer + the device's
Widevine CDM via MediaDrm), bypassing Android System WebView which lacks Widevine EME.

## Hard facts established (from ~/spotifyre-capture.jsonl, a real free play on macOS web)

The whole free-playback chain is **plain HTTP** with two auth headers:
- `authorization: Bearer <web access token>`
- `client-token: <from clienttoken.spotify.com/v1/clienttoken>`

Flow (macOS = FairPlay variant):
1. `POST clienttoken.spotify.com/v1/clienttoken`  → client-token
2. `GET metadata/4/track/{gid}?market=from_token`  → track metadata (NO encoded file list for this acct)
3. `POST track-playback/v1/devices/{device_id}`  → **produces the encrypted file_id** (per declared CDM)
4. `GET storage-resolve/v2/files/audio/interactive/**14**/{file_id}?version=10000000&product=9&platform=39&alt=json`
     → `{result:"CDN", cdnurl:[ "https://audio-ak.spotifycdn.com/audio/{file_id}?__token__=..." ]}`
5. `GET seektables.spotifycdn.com/v1/seektable/{file_id}`
6. `GET fairplay-license/v1/application-certificate` ; `POST fairplay-license/v1/audio/license?assetId=hex`
   (+ `melody/v1/license_url?keysystem=com.apple.fps.1_0`)

`/14/` = FairPlay format. Android/Chromium gets a **Widevine** format file_id instead
(declared via the device's CDM) and uses `widevine-license/v1/audio/license`.

PlayPlay (`/playplay/v1/key`) = raw key, **premium-gated (403 for free)** — we DO NOT use it.
The CDM license path (FairPlay/Widevine) is what free playback actually uses, and it works.

## Decisive unknowns (test before heavy build)
- U1: does `storage-resolve` return a **Widevine** CDN url for a free acct? (format #, file_id)
- U2: does `widevine-license/v1/audio/license` return a valid license for **free**? (FairPlay does → likely yes)

## Chosen architecture (de-risked)
Hybrid: web player (in our WebView) resolves the Widevine stream; native plays it.
1. Inject an **EME shim** so `requestMediaKeySystemAccess('com.widevine.alpha')` succeeds →
   the web player declares Widevine, does track-playback(widevine) + storage-resolve.
2. `netlog.js` captures the Widevine **CDN url** (+ confirms license endpoint/auth).
3. Native **ExoPlayer** streams that CDN url, Widevine DRM session, custom license callback →
   `POST widevine-license/v1/audio/license` with Bearer+client-token → device MediaDrm decrypts.

Dev on emulator; actual Widevine decrypt tested on the phone (RMX3710, has Widevine).

## Full native flow (decoded from the working Mac/FairPlay capture)
1. `POST clienttoken.spotify.com/v1/clienttoken`  body `{client_data:{client_version, client_id:"d8a5ed958d274c2e8ee717e6a4b0971d", js_sdk_data:{...}}}` → client-token
2. `POST track-playback/v1/devices`  JSON body declares `capabilities.manifest_formats` incl **`file_ids_mp4_cbcs`** (the CDM/Widevine/FairPlay MP4). Response: `{file_format_filter:5160, effective_license:"premium", ...}`
3. Connect state: transfer to our device + play command (`connect-state/v1/...`, `track-playback/v1/devices/{id}/state`) → **`/state` response (protobuf) carries the 20-byte encrypted file_id**
4. `GET storage-resolve/v2/files/audio/interactive/{FMT}/{file_id}?version=10000000&product=9&platform=39&alt=json` → `{result:"CDN", cdnurl:[ "https://audio-ak.spotifycdn.com/audio/{file_id}?__token__=..." , ...3 cdns ]}`  (FMT 14 = FairPlay; Widevine = different FMT)
5. `GET seektables.spotifycdn.com/v1/seektable/{file_id}`
6. CDM: `GET widevine-license/v1/application-certificate` ; `POST widevine-license/v1/audio/license` (binary challenge→license). FairPlay equiv returned 200/844B **for this free acct** → Widevine should too.

Auth on every spclient call: `authorization: Bearer <web token>` + `client-token`.

## Verdict (2026-12-01)
- VIABLE: the CDM-license path (FairPlay/Widevine) **works for free** (Mac proved it); PlayPlay(raw key) is the only premium-gated path and we don't use it. Device decrypts Widevine natively via MediaDrm/ExoPlayer.
- WEB-PLAYER CAPTURE SHORTCUT = DEAD END: faking EME gets the player to `widevine-license/application-certificate` but it never issues the Connect "play" state, so no storage-resolve. Even a real tap didn't (fake CDM aborts the pipeline).
- REMAINING BUILD (substantial): implement Spotify **Connect/track-playback** (protobuf, librespot-level) to resolve the mp4_cbcs file_id → storage-resolve → ExoPlayer + Widevine MediaDrm w/ custom license callback to `widevine-license/v1/audio/license`. Step 3 (Connect protocol) is the heavy part; protos exist in `proto/vendor` + `vendored/librespot/protocol`.

## ✅ PROVEN END-TO-END (2026-12-01, host prototype research/native-audio/resolve.py, free acct)
The whole free-tier Widevine path works over plain HTTP + the dealer WebSocket — NO app
instrumentation, NO protobuf for resolve (track-playback is JSON), NO binary ap-protocol:
1. `wss://dealer.spotify.com/?access_token=<web token>` → pusher msg header `Spotify-Connection-Id`
2. `POST spclient/track-playback/v1/devices` JSON, capabilities.manifest_formats includes
   **`file_ids_mp4_cbcs`** + the connection_id → `{file_format_filter, effective_license:"premium"}`
3. `POST spclient/connect-state/v1/player/command/from/{dev}/to/{dev}` JSON `{command:{context:{uri},options:{skip_to},endpoint:"play"}}` (header `x-spotify-connection-id`)
   → the backend **pushes a `replace_state` over the dealer** with `state_machine.tracks[].manifest.file_ids_mp4_cbcs[].file_id`
4. `GET spclient/storage-resolve/v2/files/audio/interactive/{fmt}/{file_id}?version=10000000&product=9&platform=39&alt=json` → `{result:CDN, cdnurl:[...]}`  (any fmt resolved; file is CBCS fMP4)
5. `GET spclient/widevine-license/v1/application-certificate` → **200 (702 B)**
6. `POST spclient/widevine-license/v1/audio/license` (Widevine challenge) → **200, NOT 403** → works for free.

Auth on all spclient calls: `authorization: Bearer <web token>` + `client-token`.

## Android build plan (now unblocked)
- Kotlin resolver (OkHttp WebSocket for dealer + OkHttp for the JSON calls) → mp4_cbcs file_id + CDN url
- ExoPlayer (media3) progressive fMP4 + Widevine `DrmSessionManager` + custom `MediaDrmCallback`:
  cert → GET application-certificate; keys → POST audio/license (Bearer+client-token)
- Token: captured from the WebView session (netlog token_ready) → passed to the resolver
- Test actual decrypt on the phone (has Widevine); dev on host/emulator.

## Log
- 2026-12-01: capture analyzed; FULL flow decoded; **host prototype PROVES the entire free-tier Widevine resolve+license chain works**. Building the Android ExoPlayer player next.
