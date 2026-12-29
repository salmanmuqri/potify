# Using Potify day-to-day

## macOS

### First launch
1. Build & run: `cd apps/macos && swift run`
   (or double-click `Potify.app` from `apps/macos/dist/` after `./package.sh`).
2. The window opens on the **web player** with the banner
   *"Press ▶ once to start — Potify then takes over."*
3. **Log in** to Spotify in that view (first time only — it's remembered).
4. Press **▶ once** on any track. This single tap is required because Spotify's
   DRM needs one real user gesture; after it, everything runs hands-free.
5. The moment audio starts, Potify **switches to its own UI** automatically.
6. If macOS asks for **Accessibility** permission, grant it
   (System Settings → Privacy & Security → Accessibility → enable Potify).
   This lets the on-screen/menu-bar buttons drive playback like the media keys.

### Everyday use
- **Now Playing** (center): big artwork, song/artist, a scrubber you can click
  to seek, and ▶/⏸ ⏮ ⏭ buttons.
- **Your library** (left): your Top Mixes, Recents and Radio — click any to play.
- **Search** (top-left box): type and press Return; the player jumps to results.
- **Queue** (right): what's coming up.
- **Menu bar**: the Potify icon shows the current track with ⏮ ⏯ ⏭ controls —
  control playback without opening the window.
- **Ads**: on a free account, ads are **skipped automatically** (you'll see an
  "Ad skipped" flash). Nothing to do.
- **Keyboard media keys** (F7/F8/F9 or the Touch Bar) also work.
- **Browse the full web player** anytime: toolbar → **Web Player**; back to the
  native UI → **Open Potify**.

### Tips
- Leave it running in the menu bar; it keeps playing and skipping ads.
- To switch what's playing, click something in the left library, or use Search,
  or open the Web Player and pick anything — then one ▶ tap re-engages.

## Android
1. Install: `adb install apps/android/app/build/outputs/apk/debug/app-debug.apk`
   (or sideload the APK on your phone).
2. Open **Potify**, log in, press **▶ once** — same one-tap start as macOS.
3. Our UI takes over; ads skip automatically. Requires a real device
   (Widevine DRM), not an emulator.

## Why the one tap?
Spotify protects audio with platform DRM (FairPlay on Mac, Widevine on Android).
The OS requires one genuine tap to start protected playback — browsers do the
same. After that single tap, Potify runs unattended: it keeps playing,
advances tracks, and skips ads on its own.
