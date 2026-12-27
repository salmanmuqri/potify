// Spotifyre SwiftUI views — web container, now-playing, content switcher.

import AppKit
import SwiftUI
import WebKit

// MARK: - Web view wrapper

struct WebContainer: NSViewRepresentable {
    let webView: WKWebView
    func makeNSView(context: Context) -> WKWebView { webView }
    func updateNSView(_ nsView: WKWebView, context: Context) {}
}

// MARK: - Palette

// Spotify-grade dark palette: Spotify-green accent over near-black surfaces.
let accent = Color(red: 0x1D / 255, green: 0xB9 / 255, blue: 0x54 / 255)
let accentBright = Color(red: 0x1E / 255, green: 0xD7 / 255, blue: 0x60 / 255)
let surface = Color(red: 0x0A / 255, green: 0x0A / 255, blue: 0x0A / 255)
let surfaceElevated = Color(red: 0x12 / 255, green: 0x12 / 255, blue: 0x12 / 255)
let adColor = Color(red: 0xFA / 255, green: 0x24 / 255, blue: 0x3C / 255)

// Soft near-black vertical gradient used behind the whole app.
private var appBackground: LinearGradient {
    LinearGradient(
        colors: [Color(red: 0x16 / 255, green: 0x16 / 255, blue: 0x18 / 255), surface],
        startPoint: .top, endPoint: .bottom)
}

// MARK: - Scrubber

// Draggable + clickable seek bar. Tap or drag anywhere to seek; the fill and
// knob follow your finger live, and the seek fires on release.
struct ScrubBar: View {
    let positionMs: Int
    let durationMs: Int
    var fillColor: Color = .white
    let onSeek: (Double) -> Void
    @State private var dragging = false
    @State private var hovering = false
    @State private var dragFrac: Double = 0

    var body: some View {
        GeometryReader { geo in
            let base = durationMs > 0 ? Double(positionMs) / Double(durationMs) : 0
            let frac = CGFloat(min(1, max(0, dragging ? dragFrac : base)))
            let active = dragging || hovering
            ZStack(alignment: .leading) {
                Capsule().fill(.white.opacity(0.14)).frame(height: 4)
                Capsule()
                    .fill(active ? AnyShapeStyle(fillColor) : AnyShapeStyle(fillColor.opacity(0.85)))
                    .frame(width: max(0, geo.size.width * frac), height: 4)
                Circle().fill(.white)
                    .frame(width: 12, height: 12)
                    .offset(x: max(0, min(geo.size.width - 12, geo.size.width * frac - 6)))
                    .shadow(color: .black.opacity(0.4), radius: dragging ? 4 : 2, y: 1)
                    .opacity(active ? 1 : 0)
            }
            .frame(maxHeight: .infinity, alignment: .center)
            .contentShape(Rectangle())
            .onHover { hovering = $0 }
            .animation(.easeOut(duration: 0.15), value: active)
            .gesture(
                DragGesture(minimumDistance: 0)
                    .onChanged { v in
                        dragging = true
                        dragFrac = min(1, max(0, Double(v.location.x / max(1, geo.size.width))))
                    }
                    .onEnded { v in
                        let f = min(1, max(0, Double(v.location.x / max(1, geo.size.width))))
                        onSeek(f)
                        dragging = false
                    }
            )
        }
    }
}

// MARK: - Reusable controls

// Transport icon button with a subtle hover grow + brighten.
private struct TransportButton: View {
    let system: String
    let size: CGFloat
    var prominent: Bool = false
    let action: () -> Void
    @State private var hover = false

    var body: some View {
        Button(action: action) {
            if prominent {
                ZStack {
                    Circle()
                        .fill(hover ? accentBright : accent)
                        .frame(width: size + 20, height: size + 20)
                        .shadow(color: accent.opacity(hover ? 0.55 : 0.0), radius: 14)
                    Image(systemName: system)
                        .font(.system(size: size * 0.5, weight: .bold))
                        .foregroundStyle(.black)
                        .offset(x: system.hasPrefix("play") ? 1 : 0)
                }
            } else {
                Image(systemName: system)
                    .font(.system(size: size))
                    .foregroundStyle(hover ? .white : .white.opacity(0.7))
            }
        }
        .buttonStyle(.plain)
        .scaleEffect(hover ? 1.08 : 1.0)
        .onHover { hover = $0 }
        .animation(.easeOut(duration: 0.12), value: hover)
    }
}

// Left-column playlist row with hover highlight.
private struct PlaylistRow: View {
    let pl: Playlist
    let action: () -> Void
    @State private var hover = false

    var body: some View {
        Button(action: action) {
            HStack(spacing: 11) {
                ArtThumb(url: pl.image, side: 38, corner: 5)
                Text(pl.name).font(.system(size: 13, weight: .medium))
                    .foregroundStyle(hover ? .white : .white.opacity(0.82)).lineLimit(1)
                Spacer(minLength: 0)
                if hover {
                    Image(systemName: "play.fill")
                        .font(.system(size: 11)).foregroundStyle(accent)
                }
            }
            .padding(.horizontal, 8).padding(.vertical, 6)
            .background(
                RoundedRectangle(cornerRadius: 8)
                    .fill(.white.opacity(hover ? 0.08 : 0)))
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .onHover { hover = $0 }
        .animation(.easeOut(duration: 0.12), value: hover)
    }
}

// Queue row with an index chip (QTrack carries no artwork).
private struct QueueRow: View {
    let index: Int
    let track: QTrack
    @State private var hover = false

    var body: some View {
        HStack(spacing: 11) {
            ZStack {
                RoundedRectangle(cornerRadius: 5).fill(.white.opacity(0.06))
                    .frame(width: 38, height: 38)
                if hover {
                    Image(systemName: "music.note").font(.system(size: 13))
                        .foregroundStyle(.white.opacity(0.4))
                } else {
                    Text("\(index)").font(.system(size: 12, weight: .semibold, design: .rounded))
                        .foregroundStyle(.white.opacity(0.35))
                }
            }
            VStack(alignment: .leading, spacing: 2) {
                Text(track.title).font(.system(size: 13, weight: .medium))
                    .foregroundStyle(hover ? .white : .white.opacity(0.85)).lineLimit(1)
                Text(track.artist).font(.system(size: 11))
                    .foregroundStyle(.white.opacity(0.45)).lineLimit(1)
            }
            Spacer(minLength: 0)
        }
        .padding(.horizontal, 8).padding(.vertical, 5)
        .background(RoundedRectangle(cornerRadius: 8).fill(.white.opacity(hover ? 0.06 : 0)))
        .contentShape(Rectangle())
        .onHover { hover = $0 }
        .animation(.easeOut(duration: 0.12), value: hover)
    }
}

// Rounded artwork thumbnail with a subtle placeholder.
private struct ArtThumb: View {
    let url: String?
    let side: CGFloat
    var corner: CGFloat = 5

    var body: some View {
        AsyncImage(url: URL(string: url ?? "")) { i in
            i.resizable().aspectRatio(contentMode: .fill)
        } placeholder: {
            ZStack {
                RoundedRectangle(cornerRadius: corner).fill(.white.opacity(0.07))
                Image(systemName: "music.note").font(.system(size: side * 0.4))
                    .foregroundStyle(.white.opacity(0.25))
            }
        }
        .frame(width: side, height: side)
        .clipShape(RoundedRectangle(cornerRadius: corner))
    }
}

// Small section label shared by the columns.
private struct SectionLabel: View {
    let text: String
    var body: some View {
        Text(text.uppercased())
            .font(.system(size: 11, weight: .bold)).kerning(0.8)
            .foregroundStyle(.white.opacity(0.4))
    }
}

// MARK: - Now Playing

struct NowPlayingView: View {
    @ObservedObject var c: PlayerController
    @State private var searchText = ""

    var body: some View {
        ZStack {
            appBackground.ignoresSafeArea()
            HStack(spacing: 0) {
                sidebar
                Divider().overlay(.white.opacity(0.07))
                center
                Divider().overlay(.white.opacity(0.07))
                queueColumn
            }

            if c.adFlash {
                VStack {
                    HStack {
                        Spacer()
                        Label("Ad skipped", systemImage: "forward.fill")
                            .font(.system(size: 13, weight: .semibold))
                            .padding(.horizontal, 14).padding(.vertical, 10)
                            .background(.ultraThinMaterial, in: Capsule())
                            .overlay(Capsule().stroke(.white.opacity(0.12), lineWidth: 1))
                            .foregroundStyle(.white)
                            .padding(16)
                    }
                    Spacer()
                }
                .transition(.opacity)
                .animation(.easeInOut(duration: 0.2), value: c.adFlash)
            }
        }
    }

    // Left: your playlists.
    var sidebar: some View {
        VStack(alignment: .leading, spacing: 0) {
            HStack(spacing: 8) {
                Circle().fill(accent).frame(width: 10, height: 10)
                Text("Potify").font(.system(size: 21, weight: .heavy))
                    .foregroundStyle(.white)
            }
            .padding(.horizontal, 18).padding(.top, 22)

            HStack(spacing: 8) {
                Image(systemName: "magnifyingglass").foregroundStyle(.white.opacity(0.5))
                    .font(.system(size: 13))
                TextField("Search", text: $searchText)
                    .textFieldStyle(.plain).foregroundStyle(.white)
                    .onSubmit { if !searchText.isEmpty { c.search(searchText) } }
            }
            .padding(.horizontal, 12).padding(.vertical, 9)
            .background(Color.white.opacity(0.07), in: RoundedRectangle(cornerRadius: 10))
            .overlay(RoundedRectangle(cornerRadius: 10).stroke(.white.opacity(0.06), lineWidth: 1))
            .padding(.horizontal, 14).padding(.top, 16)

            SectionLabel(text: "Your Library")
                .padding(.horizontal, 18).padding(.top, 20).padding(.bottom, 8)

            ScrollView {
                LazyVStack(alignment: .leading, spacing: 2) {
                    ForEach(c.playlists) { pl in
                        PlaylistRow(pl: pl) { c.play(uri: pl.uri) }
                    }
                    if c.playlists.isEmpty {
                        emptyState(icon: "music.note.list", text: "Loading your library…")
                    }
                }
                .padding(.horizontal, 6)
            }
        }
        .frame(width: 250)
        .background(surfaceElevated.opacity(0.6))
    }

    // Center: now playing.
    var center: some View {
        VStack(spacing: 0) {
            Spacer()
            artwork
            VStack(spacing: 6) {
                Text(c.title.isEmpty ? "Not playing" : c.title)
                    .font(.system(size: 26, weight: .bold))
                    .foregroundStyle(.white)
                    .lineLimit(1).truncationMode(.tail)
                    .frame(width: 380)
                Text(c.isAd ? "Advertisement" : c.artist)
                    .font(.system(size: 15, weight: .medium))
                    .foregroundStyle(c.isAd ? adColor : .white.opacity(0.6))
                    .lineLimit(1).truncationMode(.tail)
                    .frame(width: 380)
            }
            .padding(.top, 28)

            if c.isAd {
                adBadge.padding(.top, 10)
            }

            statusCaption.padding(.top, 10)

            scrubber.frame(width: 380).padding(.top, 26)
            transport.padding(.top, 26)
            Spacer()
        }
        .padding(32)
        .frame(maxWidth: .infinity)
    }

    // Right: up-next queue.
    var queueColumn: some View {
        VStack(alignment: .leading, spacing: 0) {
            SectionLabel(text: "Queue")
                .padding(.horizontal, 18).padding(.top, 22).padding(.bottom, 10)
            ScrollView {
                LazyVStack(alignment: .leading, spacing: 2) {
                    ForEach(Array(c.queue.enumerated()), id: \.element.id) { idx, t in
                        QueueRow(index: idx + 1, track: t)
                    }
                    if c.queue.isEmpty {
                        emptyState(icon: "list.bullet", text: "Nothing queued")
                    }
                }
                .padding(.horizontal, 6)
            }
        }
        .frame(width: 240)
        .background(surfaceElevated.opacity(0.6))
    }

    var artwork: some View {
        ZStack {
            RoundedRectangle(cornerRadius: 18)
                .fill(accent.opacity(0.22)).blur(radius: 55).frame(width: 320, height: 320)
            AsyncImage(url: URL(string: c.artwork)) { img in
                img.resizable().aspectRatio(contentMode: .fill)
            } placeholder: {
                ZStack {
                    RoundedRectangle(cornerRadius: 18).fill(.white.opacity(0.06))
                    Image(systemName: "music.note").font(.system(size: 80))
                        .foregroundStyle(.white.opacity(0.18))
                }
            }
            .frame(width: 320, height: 320)
            .clipShape(RoundedRectangle(cornerRadius: 18))
            .overlay(RoundedRectangle(cornerRadius: 18).stroke(.white.opacity(0.07), lineWidth: 1))
            .shadow(color: .black.opacity(0.55), radius: 30, y: 16)
        }
    }

    var adBadge: some View {
        Label("Ad", systemImage: "megaphone.fill")
            .font(.system(size: 11, weight: .bold))
            .padding(.horizontal, 10).padding(.vertical, 5)
            .background(adColor.opacity(0.18), in: Capsule())
            .overlay(Capsule().stroke(adColor.opacity(0.5), lineWidth: 1))
            .foregroundStyle(adColor)
    }

    // Surface the silent-until-focused native-engine state. Only shown while the
    // native engine is on and playback isn't confirmed yet — stays quiet in
    // normal playback.
    @ViewBuilder var statusCaption: some View {
        if c.nativeEngineOn && !c.playing && !c.nativeStatus.isEmpty {
            HStack(spacing: 7) {
                Image(systemName: "waveform")
                    .font(.system(size: 11)).foregroundStyle(accent)
                Text(c.nativeStatus)
                    .font(.system(size: 11.5, weight: .medium))
                    .foregroundStyle(.white.opacity(0.55))
                    .lineLimit(1)
            }
            .padding(.horizontal, 12).padding(.vertical, 6)
            .background(.white.opacity(0.05), in: Capsule())
            .transition(.opacity)
        }
    }

    var scrubber: some View {
        VStack(spacing: 8) {
            ScrubBar(positionMs: c.positionMs, durationMs: c.durationMs, fillColor: accent) {
                c.seekFraction($0)
            }
            .frame(height: 16)
            HStack {
                Text(fmt(c.positionMs))
                Spacer()
                Text("-" + fmt(max(0, c.durationMs - c.positionMs)))
            }
            .font(.system(size: 11, weight: .medium, design: .monospaced))
            .foregroundStyle(.white.opacity(0.5))
        }
    }

    var transport: some View {
        HStack(spacing: 30) {
            TransportButton(system: "backward.fill", size: 20, action: c.prev)
            TransportButton(
                system: c.playing ? "pause.fill" : "play.fill",
                size: 44, prominent: true, action: c.playPause)
            TransportButton(system: "forward.fill", size: 20, action: c.next)
        }
    }

    func emptyState(icon: String, text: String) -> some View {
        VStack(spacing: 8) {
            Image(systemName: icon).font(.system(size: 22))
                .foregroundStyle(.white.opacity(0.22))
            Text(text).font(.system(size: 12, weight: .medium))
                .foregroundStyle(.white.opacity(0.4))
        }
        .frame(maxWidth: .infinity).padding(.vertical, 36)
    }

    func fmt(_ ms: Int) -> String {
        let s = ms / 1000
        return String(format: "%d:%02d", s / 60, s % 60)
    }
}

struct ContentView: View {
    @ObservedObject var c: PlayerController
    @State private var showWeb = false

    var showPlayer: Bool { !c.engaged || showWeb }

    var body: some View {
        ZStack {
            // The web player stays MOUNTED at all times — removing it from the
            // hierarchy makes WebKit suspend playback (audio stops). We just hide
            // it behind our native UI once playback is engaged.
            VStack(spacing: 0) {
                HStack(spacing: 10) {
                    Image(systemName: "hand.tap.fill").foregroundStyle(accent)
                    Text(c.engaged ? "Web player (audio engine)"
                         : "Press play once to start — Potify then takes over")
                        .font(.system(size: 12, weight: .semibold))
                        .foregroundStyle(.white.opacity(0.9))
                    Spacer()
                    if c.engaged {
                        Button("Open Potify") { showWeb = false }
                            .buttonStyle(.plain)
                            .font(.system(size: 12, weight: .semibold))
                            .foregroundStyle(.black)
                            .padding(.horizontal, 12).padding(.vertical, 6)
                            .background(accent, in: Capsule())
                    }
                }
                .padding(.horizontal, 16).padding(.vertical, 12)
                .background(surfaceElevated)
                .overlay(alignment: .bottom) {
                    Rectangle().fill(.white.opacity(0.06)).frame(height: 1)
                }
                WebContainer(webView: c.webView)
            }
            .opacity(showPlayer ? 1 : 0)
            .allowsHitTesting(showPlayer)

            if !showPlayer {
                NowPlayingView(c: c)
            }
            // The native ad-free engine's audio WebView — mounted (1×1, hidden)
            // so WebKit keeps it live. It is a top-level webview (FairPlay EME
            // needs that) kept awake by a silent keep-alive tone.
            WebContainer(webView: c.nativeWebView)
                .frame(width: 1, height: 1)
                .opacity(0.02)
                .allowsHitTesting(false)
        }
        .frame(minWidth: 900, minHeight: 640)
        .toolbar {
            ToolbarItem(placement: .automatic) {
                Button(showWeb ? "Open Potify" : "Web Player") { showWeb.toggle() }
                    .disabled(!c.engaged)
            }
        }
    }
}

// Menu-bar panel: artwork, title, interactive scrubber, ±15s, transport,
// and a volume slider — a full mini-player without opening the window.
struct MenuBarContent: View {
    @ObservedObject var c: PlayerController
    @Environment(\.openWindow) private var openWindow
    @State private var vol: Double = 100

    var body: some View {
        VStack(spacing: 14) {
            HStack(spacing: 12) {
                ArtThumbMB(url: c.artwork)
                VStack(alignment: .leading, spacing: 3) {
                    Text(c.title.isEmpty ? "Not playing" : c.title)
                        .font(.system(size: 13, weight: .semibold)).lineLimit(1)
                        .foregroundStyle(.white)
                    Text(c.isAd ? "Advertisement" : c.artist)
                        .font(.system(size: 11))
                        .foregroundStyle(c.isAd ? adColor : .white.opacity(0.55)).lineLimit(1)
                }
                Spacer(minLength: 0)
            }

            if c.nativeEngineOn && !c.playing && !c.nativeStatus.isEmpty {
                HStack(spacing: 6) {
                    Image(systemName: "waveform").font(.system(size: 10)).foregroundStyle(accent)
                    Text(c.nativeStatus).font(.system(size: 10.5))
                        .foregroundStyle(.white.opacity(0.55)).lineLimit(1)
                    Spacer(minLength: 0)
                }
            }

            // Interactive progress bar (draggable).
            VStack(spacing: 4) {
                ScrubBar(positionMs: c.positionMs, durationMs: c.durationMs, fillColor: accent) {
                    c.seekFraction($0)
                }
                .frame(height: 12)
                HStack {
                    Text(fmtMB(c.positionMs)); Spacer(); Text(fmtMB(c.durationMs))
                }
                .font(.system(size: 10, weight: .medium, design: .monospaced))
                .foregroundStyle(.white.opacity(0.5))
            }

            // Transport with ±15s.
            HStack(spacing: 18) {
                Button { c.seekRelative(-15000) } label: {
                    Image(systemName: "gobackward.15")
                }
                Button(action: c.prev) { Image(systemName: "backward.fill") }
                Button(action: c.playPause) {
                    ZStack {
                        Circle().fill(accent).frame(width: 40, height: 40)
                        Image(systemName: c.playing ? "pause.fill" : "play.fill")
                            .font(.system(size: 16, weight: .bold)).foregroundStyle(.black)
                    }
                }
                Button(action: c.next) { Image(systemName: "forward.fill") }
                Button { c.seekRelative(15000) } label: {
                    Image(systemName: "goforward.15")
                }
            }
            .buttonStyle(.plain).font(.system(size: 15)).foregroundStyle(.white.opacity(0.85))

            // Volume.
            HStack(spacing: 8) {
                Image(systemName: "speaker.fill").font(.system(size: 10)).foregroundStyle(.white.opacity(0.5))
                // Live volume via onChange only. onEditingChanged also firing a
                // setVolume on release sent the same value twice (redundant JS +
                // extra bar click); onChange already covers the final value.
                Slider(value: $vol, in: 0...100)
                .controlSize(.small)
                .tint(accent)
                .onChange(of: vol) { v in c.setVolume(Int(v)) }
                Image(systemName: "speaker.wave.2.fill").font(.system(size: 10)).foregroundStyle(.white.opacity(0.5))
            }

            Divider().overlay(.white.opacity(0.1))
            HStack {
                Button("Open window") {
                    // Defer so the menu-bar popover finishes dismissing first —
                    // activating while the popover is tearing down is what made
                    // the old call silently fail. openWindow re-shows (or
                    // recreates) the single Window scene; showWindow backstops it
                    // with AppKit ordering.
                    DispatchQueue.main.async {
                        NSApp.setActivationPolicy(.regular)
                        openWindow(id: "main")
                        (NSApp.delegate as? AppDelegate)?.showWindow()
                    }
                }
                .buttonStyle(.plain).font(.system(size: 12, weight: .medium))
                .foregroundStyle(.white.opacity(0.85))
                Spacer()
                Button("Quit") { NSApplication.shared.terminate(nil) }
                    .buttonStyle(.plain).font(.system(size: 12)).foregroundStyle(.white.opacity(0.5))
            }
        }
        .padding(16)
        .frame(width: 288)
        .background(surfaceElevated)
        .onAppear { vol = Double(c.volume) }
    }

    func fmtMB(_ ms: Int) -> String {
        let s = ms / 1000
        return String(format: "%d:%02d", s / 60, s % 60)
    }
}

// Menu-bar artwork thumbnail.
private struct ArtThumbMB: View {
    let url: String
    var body: some View {
        AsyncImage(url: URL(string: url)) { i in
            i.resizable().aspectRatio(contentMode: .fill)
        } placeholder: {
            ZStack {
                RoundedRectangle(cornerRadius: 7).fill(.white.opacity(0.08))
                Image(systemName: "music.note").font(.system(size: 18))
                    .foregroundStyle(.white.opacity(0.25))
            }
        }
        .frame(width: 52, height: 52)
        .clipShape(RoundedRectangle(cornerRadius: 7))
        .shadow(color: .black.opacity(0.4), radius: 5, y: 2)
    }
}
