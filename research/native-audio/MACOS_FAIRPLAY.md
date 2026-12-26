# Native macOS audio — FairPlay license chain (PROVEN for FREE, 2026-12-22)

Goal: a native ad-free macOS engine mirroring the Android one. Android uses the
device Widevine CDM over a progressive fMP4; macOS has no Widevine but has the
**FairPlay** CDM. This documents the fully reverse-engineered, **verified** free-tier
FairPlay license chain so the engine can be built.

## The stream (same bytes as Android, different CDM)
`storage-resolve` `/14/<file_id>` → CDN url (`audio-ak.spotifycdn.com/audio/<file_id>?__token__=…`).
The file is **fMP4, `cbcs` scheme** (SAMPLE-AES, encrypted AAC `enca`). The `tenc`
box's default KID = the first 16 bytes of the file_id. The `pssh` systemId is
Spotify's own custom id `07ff4f43-adb8-93d2-fa96-8ca200000001` (NOT Widevine/
FairPlay/PlayReady) — which is why AVFoundation won't auto-trigger FairPlay for it,
and why Android must force a Widevine session keyed by the `tenc` KID.

## The license chain — all 200 on a FREE ("tft") account
Auth on every call: `authorization: Bearer <web token>` + `client-token`.

1. `GET gae2-spclient.spotify.com/melody/v1/license_url?keysystem=com.apple.fps.1_0&mediatype=audio&sdk_name=harmony&sdk_version=4.83.0`
   → `{"uri":"fairplay-license/v1/audio/license","expires":<ts>}` (just discovery).
2. `GET spclient.wg.spotify.com/fairplay-license/v1/application-certificate`
   → 200, 2562 bytes — the Apple "FairPlay Streaming: Spotify" leaf cert. Set it on
   the CDM (MediaKeys.setServerCertificate / AVContentKeySession cert).
3. `POST gae2-spclient.spotify.com/fairplay-license/v1/audio/license?assetId=hex`
   - `assetId=hex` is a **literal constant** (the real asset is inside the SPC).
   - Request body = **`00 00 00 02  00 00 00 00`** (8-byte envelope) **+ raw SPC**.
   - Response body = **`00 00 00 01  00 00 00 00`** + raw **CKC**.
   - Verified 200 (CKC ~956–1180 bytes) for the free account.

## Decisive facts (tested 2026-12-22 against the live API, free token)
- **Free-allowed:** empty-body probe → 400 (not 403); a real SPC → 200. No premium gate.
- **No session binding:** replaying a captured web-player SPC with a *different*
  (Android) token, with **no** device registration / play command / storage-resolve,
  still returned **200 + CKC**. The license needs only token + client-token + a valid SPC.
- **SPC must be EME, not AVContentKeySession:** a byte-valid SPC from
  `AVContentKeyRequest.makeStreamingContentKeyRequestData` (6–7 KB) is **rejected 400**;
  the Safari/WebKit **EME** (`com.apple.fps.1_0`) SPC (8–11 KB, the `00000002…`
  framing) is accepted. The two FairPlay APIs are NOT wire-compatible with Spotify's
  server. ⇒ the engine must mint SPCs via **EME in a WKWebView**, exactly like the
  real web player (same CDM, byte-compatible).

## Engine architecture (unblocked)
Native resolver (Swift/OkHttp-equiv, identical to Android's NativeAudio):
  dealer WS → register `device_type:"computer"` → connect-state `play` → dealer
  `replace_state` with `file_ids_mp4_cbcs` → `storage-resolve /14/` → CDN url + KID.
Player = a **minimal MSE+EME page in a hidden WKWebView** we fully control (no Spotify
UI → no ads):
  - `MediaSource` + `SourceBuffer('audio/mp4; codecs="mp4a.40.2"')`, fed the fMP4 from
    the CDN (whole file or byte-ranges via the seektable).
  - EME: `requestMediaKeySystemAccess('com.apple.fps.1_0')`, setServerCertificate(cert);
    on `encrypted` → `generateRequest('sinf', initData)`; on `message` (SPC) →
    prepend `00000002 00000000`, POST to the endpoint above, `session.update(00000001…+CKC)`.
This reuses the FairPlay CDM the current app already decrypts with — the only new work
is driving MSE+EME ourselves instead of loading Spotify's player.

## Why this beats the web-player + ad-skip engine
The current macOS engine drives Spotify's real free web player, which *serves* ads we
tail-seek past (fragile, Spotify re-breaks it). The native engine resolves each track's
CDN url directly and never enters the ad-supported session — **inherently ad-free**,
like Android.

## Spike results (2026-12-23) — engine PROVEN except one binding detail
Standalone spike in `macos-spike/` (`npharness.swift` loads `nativeplayer.html`,
fed by `resolve_for_spike.py`). Run: `python3 resolve_for_spike.py` then the built
harness. End-to-end results against the live free account:

- ✅ Native resolve (device_type=computer) → fmt-14 file_id + CDN url.
- ✅ MSE: fetch whole fMP4 (~2 MB) → `SourceBuffer('audio/mp4; codecs="mp4a.40.2"')`
  → `appendBuffer` → `readyState 4`, `encrypted` event fires (initDataType `sinf`).
- ✅ The `sinf` initData is WebKit's **JSON** form: `{"sinf":["<base64 frma/schm/schi/tenc>"]}`.
- ✅ EME SPC generation + license: **`generateRequest('skd', ascii(file_id))`** →
  message (binary SPC, already carries the `00000002` envelope) → POST raw to the
  gae2 endpoint → **200 + CKC**. (Posting the SPC built from the media's own `sinf`
  initData instead → **500**; the server's assetId is the 20-byte file_id as an
  ASCII-hex string, not the 16-byte `tenc` KID.)
- ✅ CKC response is structured: `[u32 count][u32 rsvd]` then `[16B keyId][u32 len][CKC]`.

### THE ONE REMAINING BLOCKER: `MediaKeySession.update(CKC)` → `TypeError`
Applying the CKC fails with a generic WebKit `TypeError` for every response shape
tried (raw CKC, `{"fairplay-streaming-response":{...}}`, `{keys:[{ckc}]}`). The
response wrapper's "keyId" field changes per request (a transaction id, not the
content keyId), so the opaque CKC holds the real key. Root cause is a WebKit
FairPlay **session-binding** mismatch: the session was created via
`generateRequest('skd', file_id)` (what the license server accepts), but the media
element needs a key bound to the `tenc` keyId from its `sinf`. The real web player
reconciles these; replicating that reconciliation is the remaining RE.

Next avenues (for whoever picks this up):
1. Capture the real web player's `generateRequest` initData and `update` payload via
   an EME shim (hook `MediaKeySession.prototype.generateRequest`/`update` on
   open.spotify.com) — the definitive reference for the exact binding.
2. Try `generateRequest('sinf', <JSON sinf>)` but POST an assetId the server accepts
   (the challenge: make the server-accepted SPC and the media keyId agree).
3. Consider feeding the CKC via `AVContentKeySession` with a custom asset loader
   instead of EME (different binding model), now that the license format is known.

Bottom line: the free-tier FairPlay **key is obtainable** (the hard, premium-looking
wall) and the whole pipeline runs; only the CDM key-application binding is unsolved.

## ROOT CAUSE of the update() TypeError (2026-12-23) — legacy vs modern EME
Hooked the real web player's EME on open.spotify.com. Findings:
- The player's env exposes BOTH APIs, but it DRIVES FairPlay via the **legacy**
  `WebKitMediaKeys` / `WebKitMediaKeySession` API — NOT modern
  `navigator.requestMediaKeySystemAccess`. Captured a real
  `WebKitMediaKeySession.update(...)` call whose payload is the **FULL** server
  response `00 00 00 01 00 00 00 00 + CKC` (924 B — NOT stripped).
- My spike used the **modern** `MediaKeySession`; its `update()` rejects Spotify's
  CKC with a generic `TypeError`. **That API mismatch is the whole bug.**

### The fix (clear path, standard Apple FPS legacy flow)
Rebuild the player page on the legacy API, exactly like the web player:
1. fetch the app certificate (step 2 above).
2. `audio.webkitSetMediaKeys(new WebKitMediaKeys('com.apple.fps.1_0'))`.
3. on `webkitneedkey(e)`: build Apple's concat blob
   `[u32le initDataLen][initData][u32le idLen][contentId][u32le certLen][cert]`
   (contentId = the file_id; try UTF-8 then UTF-16LE), then
   `session = audio.webkitKeys.createSession('video/mp4', concat)`.
   The legacy session auto-binds to the media's keyId (fixing the earlier binding
   mismatch), and `createSession`'s initData carries the cert+contentId so the SPC
   embeds the server-accepted assetId.
4. on `webkitkeymessage(m)`: POST `m.message` (SPC) raw → **`session.update(new
   Uint8Array(fullResponse))`** with the FULL `00000001…`+CKC (do NOT strip).

Capturing the exact `createSession` concat blob is flaky because WebKit caches the
EME key after the first track (no fresh key exchange on later tracks); clear the
WKWebView data store or use a fresh track/profile to force one. The legacy-flow
format above is Apple's documented FPS Safari sample and is the remaining build.

The free-tier KEY is obtainable and every byte of the protocol is known; only the
CDM wiring (switch spike from modern EME to legacy WebKitMediaKeys) remains.

## SOLVED (2026-12-23) — native ad-free FairPlay engine works end-to-end
The `update()` TypeError and the whole chain are cracked. Two root causes:
1. **Modern EME, not legacy WebKitMediaKeys.** `navigator.requestMediaKeySystemAccess
   ('com.apple.fps.1_0', [{initDataTypes:['skd'], audioCapabilities:[{contentType:
   'audio/mp4;codecs="mp4a.40.2"'}]}])` → `createMediaKeys` → `setServerCertificate`
   → `media.setMediaKeys(mk)`. The legacy `WebKitMediaKeys.createSession` path NEVER
   emits a keymessage under WKWebView (proven: 16-combo mime×contentId×concat sweep,
   all nofire, no keyerror). `media.webkitGenerateKeyRequest` is `undefined`.
2. **`update()` takes the RAW full 200 response** — including the `00000001 00000000`
   envelope. Every stripped/unwrapped framing throws the generic `TypeError`; the raw
   1132-byte body is accepted and the key goes `usable`.

Proven live log (free account, fresh token):
```
generateRequest('skd', ascii(file_id)) -> SPC 7312B head 0000000200000000 type license-request
POST .../audio/license?assetId=hex (raw SPC) -> 200, CKC 1132B head 0000000100000000
session.update(rawCKC) -> OK ; KEYSTATUS ...=usable ; PLAYING ; ct advances ; err 0
```
`assetId=hex` is the literal constant; the real asset id is carried inside the SPC
(minted from `generateRequest('skd', ascii(file_id))`). Because the engine owns the
MediaSource and appends only the track's own cbcs fMP4, **no ads are ever injected** —
the engine is inherently ad-free. Proven page: `macos-spike/native_engine.html`;
harness: `macos-spike/decisive_harness.swift`.
