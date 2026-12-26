<div align="center">
  <img src="potify.svg" width="96" height="96" alt="Potify logo">

  # Potify

  **An unofficial, open-source Spotify client for macOS and Android — clean native UI, automatic ad-skipping, works on a free Spotify account.**

  [Download](#-download) · [Install on macOS](#-macos--install--run) · [Install on Android](#-android--install--run) · [First login & play](#-first-login--play) · [Troubleshooting](#-troubleshooting)
</div>

---

Potify runs the real Spotify web player inside a hidden system WebView (so the operating
system's own DRM decodes the audio, exactly like a browser does) and wraps it in a native
interface plus a menu-bar / mini-player that drives playback and skips ads.

> **You need a Spotify account** (free is fine). You log in with it on first launch, and
> Potify stores that session **locally on your device only** — no account or password ever
> leaves your machine.

---

## ✨ Features

- 🎵 Native Apple-Music-style now-playing UI (artwork, scrubber, transport)
- 🎛️ **Menu-bar mini-player** (macOS) with progress bar, ⏮ / ⏯ / ⏭, **±15 s**, and a **volume slider**
- ⏩ **Automatic ad-skipping** on free accounts
- 📚 Your library, search, and up-next queue
- 🖥️ Lives in the menu bar — close the window and it keeps playing
- 🤖 Android app sharing the same engine

---

## 📥 Download

Grab the latest build from the **[Releases page](../../releases/latest)**:

| Platform | File | Notes |
|---|---|---|
| **macOS 13+** | `Potify-0.1.1.dmg` | Apple Silicon & Intel |
| **Android 8.0+ (API 26+)** | `Potify-0.1.1.apk` | Signed release build |

> 💡 On the Releases page, the files are under **Assets**. Click the file name to download.

---

## 🍎 macOS — Install & Run

### 1. Install
1. Download **`Potify-0.1.1.dmg`** from [Releases](../../releases/latest).
2. Double-click the `.dmg` to open it.
3. **Drag `Potify.app` into the `Applications` folder** in the same window.
4. Eject the disk image (right-click the Potify volume on your desktop → **Eject**).

### 2. First launch (do this once)
Because the app isn't notarized by Apple, Gatekeeper blocks a normal double-click the
first time. To get past it **once**:

1. Open **Applications**, **right-click `Potify.app` → Open**.
2. In the dialog, click **Open** again.

   *(On macOS Sequoia/15+, if you don't see an "Open" button: go to **System Settings →
   Privacy & Security**, scroll to the bottom, and click **"Open Anyway"** next to Potify.)*

After this first time, Potify opens normally from Launchpad or the Dock.

### 3. Play
See **[First login & play](#-first-login--play)** below.

### Build from source (optional)
Requirements: macOS 13+, Xcode command-line tools (Swift 5.9+).
```bash
git clone https://github.com/salmanmuqri/potify.git
cd potify/apps/macos
swift run                      # build & run directly
# …or make a distributable app + DMG:
./package.sh dist              # -> dist/Potify.app and dist/Potify-0.1.1.dmg
```

---

## 🤖 Android — Install & Run

### 1. Install the APK
1. On your phone, open [Releases](../../releases/latest) and download **`Potify-0.1.1.apk`**.
2. Tap the downloaded file (from the notification or your Files/Downloads app).
3. Android will warn that it's from an unknown source. Tap **Settings → allow "Install
   unknown apps"** for the app you're installing from (Chrome, Files, etc.), then go back
   and tap **Install**.
4. Tap **Open** when it finishes.

### 2. Play
See **[First login & play](#-first-login--play)** below.

> 📱 **Use a real phone, not an emulator.** Spotify audio is protected by Widevine DRM,
> which standard emulators don't provide. The app installs and runs on an emulator, but
> **audio only plays on a real device.**

### Build from source (optional)
Requirements: JDK 17, Android SDK (API 35).
```bash
git clone https://github.com/salmanmuqri/potify.git
cd potify/apps/android
# point the build at your Android SDK:
echo "sdk.dir=$HOME/Library/Android/sdk" > local.properties
./gradlew :app:assembleRelease
# signed APK -> app/build/outputs/apk/release/app-release.apk
adb install -r app/build/outputs/apk/release/app-release.apk
```
The release signing keystore (`apps/android/potify-release.jks`) is committed to this
private repo. Its credentials — keystore password, key alias, key password — are
`potify2026` / `potify` / `potify2026`. Keep the `.jks` safe: you need the **same**
keystore to ship updates that install over an existing Potify install.

---

## ▶️ First login & play

The flow is the same on both platforms:

1. **Open Potify.** It loads the Spotify web player.
2. **Log in** with your Spotify email/password (or "Continue with Google/Apple/Facebook").
   This happens on Spotify's own login page; Potify just displays it.
3. **Press play ▶ once** on any track, album, or playlist.
4. Potify takes over — it switches to its **own native UI**, keeps playing, and from then
   on runs hands-free, **skipping ads automatically** on free accounts.

On **macOS**, after that first tap you can close the window and control everything from the
**menu-bar mini-player** (play/pause, next/prev, ±15 s, seek, volume). Potify keeps playing
and drops its Dock icon.

On **Android**, after the first tap it plays and skips ads on its own; use the notification
and in-app controls.

### Why the one tap?
Spotify protects audio with platform DRM (FairPlay on macOS, Widevine on Android). The OS
requires one genuine user tap to start protected playback — browsers work the same way.
After that single tap, Potify runs unattended.

---

## 🧰 Troubleshooting

**macOS: "Potify is damaged / can't be opened."**
Gatekeeper quarantine. Open Terminal and run:
```bash
xattr -dr com.apple.quarantine /Applications/Potify.app
```
Then right-click → Open again.

**macOS: no sound after pressing play.**
Make sure you pressed ▶ in the web player at least once this session, and that Potify is the
focused (frontmost) app at that moment. Switch output device in macOS Sound settings if needed.

**Android: installs but no audio.**
You're almost certainly on an emulator or a device without Widevine L1/L3. Use a normal
retail phone.

**Android: "App not installed" / signature conflict.**
You have an older Potify (or a differently-signed build) installed. Uninstall the old one,
then install this APK.

**Login loop / blank login screen.**
Fully close and reopen Potify. If it persists, log in once in a normal browser to clear any
Spotify challenge, then try Potify again.

---

## 🔍 How it works

Potify does **not** crack or re-host Spotify's audio. It embeds the official Spotify web
player in a system WebView, where the OS content-decryption module legitimately decodes the
stream, and adds a native UI on top that:

- reads now-playing metadata and drives the player's own transport controls,
- detects ads and performs a real tail-seek skip (the server registers it as played),
- scrapes your library and queue from the rendered player (no API rate limits).

---

## ⚖️ Legal

Potify is an independent, educational, open-source project and is **not affiliated with,
endorsed by, or sponsored by Spotify**. "Spotify" is a trademark of Spotify AB. Use it with
your own account and in accordance with Spotify's Terms of Service. Provided as-is, with no
warranty. Licensed under the MIT License.
