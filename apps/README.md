# apps/

Platform front-ends over the in-process engine (`crates/spotifyre-ffi`).

- `macos/` — SwiftUI, MenuBarExtra + window (spec §13). **M4.**
- `android/` — Kotlin/Compose, MediaSessionService (spec §14). **M5–M6.**

Per the build ordering correction, the UI shells land **after** audio is
confirmed on-device (stop point: M1, audible output via
`spotifyre-cli selftest-audio`). They are intentionally not scaffolded yet so
the engine seam (`ControlSurface`, `PlayerSnapshot`) can settle against real
playback first.
