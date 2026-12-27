#!/bin/bash
# Build Potify.app and a DMG from the SwiftPM executable (spec §13 install).
# Usage: ./package.sh [outdir]   (default outdir: ./dist)
set -euo pipefail

DIR=$(cd -- "$(dirname -- "$0")" && pwd)
cd "$DIR"
OUT=${1:-dist}
APP="$OUT/Potify.app"
VERSION=${POTIFY_VERSION:-${SPOTIFYRE_VERSION:-0.1.0}}

echo "==> swift build -c release"
swift build -c release
BIN="$(swift build -c release --show-bin-path)"

echo "==> assembling $APP"
rm -rf "$APP"
mkdir -p "$APP/Contents/MacOS" "$APP/Contents/Resources"

# The SwiftPM executable product is still named "Spotifyre" internally; the
# app bundle is branded Potify.
cp "$BIN/Spotifyre" "$APP/Contents/MacOS/Potify"
# SwiftPM resource bundle (netlog.js, control.js).
if [ -d "$BIN/Spotifyre_Spotifyre.bundle" ]; then
  cp -R "$BIN/Spotifyre_Spotifyre.bundle" "$APP/Contents/Resources/"
fi
# App icon.
if [ -f "$DIR/Potify.icns" ]; then
  cp "$DIR/Potify.icns" "$APP/Contents/Resources/Potify.icns"
fi

cat > "$APP/Contents/Info.plist" <<PLIST
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>CFBundleName</key><string>Potify</string>
  <key>CFBundleDisplayName</key><string>Potify</string>
  <key>CFBundleIdentifier</key><string>com.spotifyre.app</string>
  <key>CFBundleVersion</key><string>${VERSION}</string>
  <key>CFBundleShortVersionString</key><string>${VERSION}</string>
  <key>CFBundlePackageType</key><string>APPL</string>
  <key>CFBundleExecutable</key><string>Potify</string>
  <key>CFBundleIconFile</key><string>Potify</string>
  <key>LSMinimumSystemVersion</key><string>13.0</string>
  <key>NSHighResolutionCapable</key><true/>
  <key>NSPrincipalClass</key><string>NSApplication</string>
</dict>
</plist>
PLIST

# Ad-hoc sign so Gatekeeper lets it run locally (spec §13).
codesign --force --deep --sign - "$APP" 2>/dev/null || echo "(codesign skipped)"

echo "==> building DMG"
DMG="$OUT/Potify-${VERSION}.dmg"
rm -f "$DMG"
hdiutil create -volname "Potify" -srcfolder "$APP" -ov -format UDZO "$DMG" >/dev/null
echo "==> done: $DMG"
ls -la "$OUT"
