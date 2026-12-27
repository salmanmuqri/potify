// Spotifyre playback controller — drives the hidden web player via JS bridges.

import AppKit
import Combine
import Foundation
import SwiftUI
import WebKit

final class PlayerController: NSObject, ObservableObject, WKScriptMessageHandler, WKNavigationDelegate {
    @Published var title: String = "Not playing"
    @Published var artist: String = ""
    @Published var artwork: String = ""
    @Published var isAd: Bool = false
    @Published var playing: Bool = false
    @Published var positionMs: Int = 0
    @Published var durationMs: Int = 0
    @Published var volume: Int = 100
    @Published var needsLogin: Bool = true
    @Published var adFlash: Bool = false
    @Published var engaged: Bool = false // real playback has started (EME live)
    @Published var playlists: [Playlist] = []
    @Published var queue: [QTrack] = []
    // Native ad-free engine is ALWAYS on (no toggle). It runs in a dedicated
    // hidden TOP-LEVEL webview (NativeEngine) — FairPlay EME only resolves in a
    // top-level context, and Spotify wraps EME in its own page. The web player
    // remains the "brain" (login, browsing, queue, next/prev); netlog's capture
    // of its storage-resolve tells the native engine which file_id to play,
    // ad-free. The web player is kept muted whenever native is the audio source.
    // OFF by default: the native FairPlay engine proved unreliable at producing
    // audible output on real hardware (it would report PLAYING yet stay silent),
    // and with the web player muted that meant NO sound at all. The audible web
    // player + detect-and-skip ad handling is the reliable default. The native
    // engine stays in the codebase and can be re-enabled, but never at the cost
    // of silence.
    @Published var nativeEngineOn: Bool = false
    @Published var nativeStatus: String = ""
    // True once the native engine's key is installed and it's actually decoding.
    private var nativeLive = false
    // Safety net: if native can't produce audio within this window, we unmute the
    // web player so the user at least hears music (falling back to the web path).
    private var nativeFallbackTimer: Timer?
    private lazy var nativeEngine: NativeEngine = {
        let e = NativeEngine()
        e.onStatus = { [weak self] s in
            NSLog("Spotifyre %@", s)
            DispatchQueue.main.async { self?.nativeStatus = String(s.prefix(160)) }
        }
        e.onPlaying = { [weak self] in
            DispatchQueue.main.async {
                guard let self = self else { return }
                self.nativeLive = true
                self.nativeFallbackTimer?.invalidate()
                self.muteWebPlayer(true)
                self.nativeStatus = "native: playing ad-free"
            }
        }
        // Real position/duration from the native <audio> (what you hear) — so the
        // scrubber and clock track the actual audio, not the muted web player.
        e.onProgress = { [weak self] pos, dur in
            DispatchQueue.main.async {
                guard let self = self, self.nativeLive else { return }
                self.positionMs = pos
                if dur > 0 { self.durationMs = dur }
            }
        }
        return e
    }()
    /// The native engine's audio WebView — must be mounted (hidden) in the view
    /// hierarchy so WebKit keeps it live.
    var nativeWebView: WKWebView { nativeEngine.webView }
    private var bearer: String = ""
    private var clientToken: String = ""
    private var currentContextUri: String = ""
    // The file_id the native engine is currently playing. We mirror the web
    // player's OWN storage-resolve (captured by netlog): its URL carries the
    // file_id, so native plays the exact same track — ad-free (ads come over a
    // different endpoint, never audio/interactive).
    private var lastNativeFileId: String = ""
    private var appActiveObserver: NSObjectProtocol?
    // Autostart (auto-click Play after a context page loads) must fire ONLY for
    // playback the user chose — never for the default playlist loaded at launch
    // (that was the "random Christmas song on startup"). Each user play bumps the
    // generation so stale delayed retries from an earlier navigation can't fire
    // and overlap the current track.
    private var userWantsPlayback = false {
        didSet {
            // The moment the user actually asks to play, lift the autoplay
            // suppression in the web player so playback becomes audible. (Before
            // this, control.js pauses any autoplay at the source so the app opens
            // silent — no surprise startup songs.)
            if userWantsPlayback && !oldValue {
                DispatchQueue.main.async {
                    self.webView.evaluateJavaScript("window.__suppressPlay=false;")
                }
            }
        }
    }
    private var autostartGen = 0
    private var libraryTimer: Timer?
    // When the media-owning frame last reported. Its position/playing are the
    // truthful source (frozen on stall); the top frame is only a fallback.
    private var lastMediaStateAt: Date = .distantPast

    let webView: WKWebView
    private let captureURL = URL(fileURLWithPath: NSHomeDirectory())
        .appendingPathComponent("spotifyre-capture.jsonl")
    private var captureHandle: FileHandle?
    // Backend-request capture is a debug-only diagnostic — OFF by default so we
    // don't do unbounded synchronous file I/O on every request in normal use.
    private let captureEnabled = false
    private let captureQueue = DispatchQueue(label: "com.spotifyre.capture")
    private let captureCapBytes: UInt64 = 8_000_000 // stop growing past ~8 MB

    private var activityToken: NSObjectProtocol?

    override init() {
        let config = WKWebViewConfiguration()
        config.websiteDataStore = .default()
        // Allow unattended playback: our native transport drives media.play()
        // via JS, which otherwise lacks a user gesture and is blocked.
        config.mediaTypesRequiringUserActionForPlayback = []
        let ucc = config.userContentController
        func inject(_ name: String) {
            if let url = AppResources.url(name, "js"),
               let js = try? String(contentsOf: url, encoding: .utf8) {
                ucc.addUserScript(WKUserScript(source: js, injectionTime: .atDocumentStart, forMainFrameOnly: false))
            }
        }
        inject("netlog")
        inject("control")
        webView = WKWebView(frame: .zero, configuration: config)
        super.init()
        // Add handlers via a WEAK proxy — WKUserContentController retains its
        // message handlers strongly, so adding `self` directly created a retain
        // cycle (controller → webView → config → ucc → self) that leaked the
        // controller and its WebView. The proxy forwards to us weakly.
        let proxy = WeakScriptMessageHandler(self)
        ucc.add(proxy, name: "control")
        ucc.add(proxy, name: "spotifyre")
        webView.navigationDelegate = self
        webView.customUserAgent =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 " +
            "(KHTML, like Gecko) Version/17.0 Safari/605.1.15"
        // Keep the hidden WebView off App Nap / timer throttling so playback and
        // the ad-skip tick keep running even when our native UI is foremost.
        activityToken = ProcessInfo.processInfo.beginActivity(
            options: [.userInitiated, .idleSystemSleepDisabled],
            reason: "Spotifyre audio playback"
        )
        // Start on a long public playlist so playback (and ads, every few tracks)
        // begins unattended once logged in. Falls back to login if not.
        webView.load(URLRequest(url: URL(string: Self.defaultContext)!))

        // Eagerly create the native engine NOW — at launch, while the app is
        // frontmost — so its FairPlay EME warm-up starts immediately instead of
        // lazily on the first resolved track (by which time the user may have
        // switched away, and macOS only grants EME while frontmost).
        _ = nativeEngine
        // Re-acquire EME and replay every time the app becomes active: if the app
        // was launched into the background (never frontmost), this is when native
        // finally gets its frontmost moment and takes over from the muted web
        // player — so ads are never heard.
        appActiveObserver = NotificationCenter.default.addObserver(
            forName: NSApplication.didBecomeActiveNotification, object: nil, queue: .main
        ) { [weak self] _ in
            guard let self = self, self.nativeEngineOn else { return }
            self.nativeEngine.warm()
            if !self.nativeLive { self.nativeEngine.retry() }
        }
    }

    deinit {
        libraryTimer?.invalidate()
        nativeFallbackTimer?.invalidate()
        if let o = appActiveObserver { NotificationCenter.default.removeObserver(o) }
        // End the begin-activity assertion we took in init (it was never ended,
        // so App Nap / idle-sleep stayed disabled for the whole process life).
        if let token = activityToken {
            ProcessInfo.processInfo.endActivity(token)
            activityToken = nil
        }
        // Close the capture file handle if the debug capture ever opened one.
        captureQueue.sync {
            try? captureHandle?.close()
            captureHandle = nil
        }
    }

    /// A long public playlist (Top 50 — Global). The web player autostarts it so
    /// it makes authenticated requests (→ token capture) and the native engine
    /// then plays the same context ad-free.
    static let defaultContext = "https://open.spotify.com/playlist/37i9dQZEVXbMDoHDwVN2tF"
    static let defaultContextUri = "spotify:playlist:37i9dQZEVXbMDoHDwVN2tF"

    /// Load a context (playlist/album/track) and start it unattended.
    func loadAndPlay(_ spotifyUrl: String) {
        if let url = URL(string: spotifyUrl) {
            webView.load(URLRequest(url: url))
        }
    }

    func autostart() {
        webView.evaluateJavaScript("window.__spotifyre_autostart && window.__spotifyre_autostart()") { r, _ in
            NSLog("Spotifyre: autostart -> %@", (r as? String) ?? "nil")
            nativeLog("sw: autostart -> \((r as? String) ?? "nil")")
        }
    }

    // MARK: messages

    func userContentController(_ c: WKUserContentController, didReceive msg: WKScriptMessage) {
        if msg.name == "spotifyre" { inspectBackendRequest(msg.body); appendCapture(msg.body); return }
        guard msg.name == "control", let o = msg.body as? [String: Any] else { return }
        switch o["type"] as? String {
        case "state":
            let hasMedia = o["hasMedia"] as? Bool ?? false
            let msgTitle = o["title"] as? String ?? ""
            let isAd = o["isAd"] as? Bool ?? false
            let p = o["playing"] as? Bool ?? false
            let dur = o["durationMs"] as? Int ?? 0
            let pos = o["positionMs"] as? Int ?? 0
            DispatchQueue.main.async {
                // The native engine is the ONLY audio source when it's on, so keep
                // the web player silenced at all times (not just once native is
                // live) — ads spawn fresh media elements every tick that would
                // otherwise play aloud. This is the guarantee that ads stay silent
                // even in the window before native has engaged.
                if self.nativeEngineOn { self.muteWebPlayer(true) }
                // Mirror the web player's current REAL track: when it advances
                // (next/prev/auto-advance/queue), play that track natively and
                // ad-free. Empty trackUri (an ad) is ignored, so native holds
                // the last real track while the muted web player skips the ad.
                // Metadata (title/artist/artwork/ad): only from a frame that
                // actually has them — never blank a good title with an empty one.
                if !msgTitle.isEmpty || isAd {
                    if self.title != msgTitle { self.title = msgTitle }
                    let newArtist = o["artist"] as? String ?? ""
                    if self.artist != newArtist { self.artist = newArtist }
                    if let a = o["artwork"] as? String, !a.isEmpty, self.artwork != a {
                        self.artwork = a
                    }
                    if self.isAd != isAd { self.isAd = isAd }
                    self.needsLogin = false
                }
                // Playing + position/duration: the media-owning frame is the
                // truth (its currentTime freezes on a stall, and it knows paused);
                // the top frame is only a fallback when the media frame is silent.
                let mediaFresh = Date().timeIntervalSince(self.lastMediaStateAt) < 1.5
                if hasMedia {
                    self.lastMediaStateAt = Date()
                    if self.playing != p { self.playing = p }
                    // When native is the audio source, its own timeupdate drives
                    // position/duration (onProgress) — don't let the muted web
                    // player's clock fight it.
                    if dur > 0 && !self.nativeLive {
                        if self.durationMs != dur { self.durationMs = dur }
                        if self.positionMs != pos { self.positionMs = pos }
                    }
                    if !self.engaged {
                        self.engaged = true
                        NSLog("Spotifyre: playback engaged — switching to Spotifyre UI")
                        self.startLibraryRefresh()
                    }
                } else if !mediaFresh {
                    // No media frame recently — use the top frame's button/DOM read.
                    if self.playing != p { self.playing = p }
                    if dur > 0 {
                        if self.durationMs != dur { self.durationMs = dur }
                        if self.positionMs != pos { self.positionMs = pos }
                    }
                }
            }
        case "autoplay":
            NSLog("Spotifyre autoplay-probe: ok=%@ %@",
                  "\(o["ok"] as? Bool ?? false)", o["detail"] as? String ?? "?")
        case "eme":
            NSLog("Spotifyre EME: supported=%@ detail=%@",
                  "\(o["supported"] as? Bool ?? false)", o["detail"] as? String ?? "?")
        case "token_ready":
            NSLog("Spotifyre: web API token captured — loading library")
            if let b = o["bearer"] as? String { self.bearer = b }
            if let ct = o["ctoken"] as? String { self.clientToken = ct }
            nativeLog("sw: token_ready bearer=\(!self.bearer.isEmpty) ctoken=\(!self.clientToken.isEmpty)")
            DispatchQueue.main.async {
                self.startLibraryRefresh()
                // Both tokens are in. Mute the web player so no ad is ever heard —
                // the native engine is the sole audio source and we never unmute
                // into ads. Nudge the EME warm-up now that we're (presumably)
                // frontmost. The per-track handoff below drives native from here.
                guard self.nativeEngineOn else { return }
                self.muteWebPlayer(true)
                self.nativeEngine.warm()
            }
        case "ad_skipped":
            DispatchQueue.main.async {
                self.adFlash = true
                DispatchQueue.main.asyncAfter(deadline: .now() + 1.2) { self.adFlash = false }
            }
        default: break
        }
    }

    // MARK: commands

    // Transport clicks the web player's OWN transport buttons via control.js,
    // run in the main frame where those buttons live. This deterministically
    // controls OUR player (unlike global media keys, which hit whatever the OS
    // considers "now playing" — e.g. a YouTube tab).
    private func cmd(_ c: String, _ arg: Int = 0) {
        webView.evaluateJavaScript("window.__spotifyre_cmd && window.__spotifyre_cmd('\(c)', \(arg))")
    }
    // Transport drives the NATIVE engine (the audio you actually hear) AND the
    // web player (the muted "brain" that advances tracks) — otherwise pausing the
    // web player alone left native playing, and seeking/volume moved only the
    // silent web player. (Bugs found in the Dec-24 audit.)
    func playPause() {
        userWantsPlayback = true   // an explicit user playback action — allow the handoff
        if nativeEngineOn {
            if playing { nativeEngine.pause() } else { nativeEngine.resume() }
        }
        cmd("playpause")   // also toggle the web brain so it stops/continues advancing
    }
    func next() { userWantsPlayback = true; cmd("next") }
    func prev() { userWantsPlayback = true; cmd("prev") }

    /// Seek to a fraction (0...1) of the track. Seeks the native audio (what you
    /// hear) and the web player (so the brain's end-of-track advance stays sane).
    func seekFraction(_ frac: Double) {
        let f = max(0, min(1, frac))
        if nativeEngineOn { nativeEngine.seek(f) }
        cmd("seekfrac", Int(f * 1000))
    }
    /// Relative seek (e.g. ±15s). Computed from the position/duration we already
    /// track, then expressed as a fraction.
    func seekRelative(_ ms: Int) {
        guard durationMs > 0 else { return }
        let target = max(0, min(durationMs, positionMs + ms))
        seekFraction(Double(target) / Double(durationMs))
    }
    /// Volume controls the native audio. The web player stays muted (sending it a
    /// volume would unmute it → ads), so only drive it when native is off.
    func setVolume(_ pct: Int) {
        volume = pct
        if nativeEngineOn { nativeEngine.setVolume(Double(pct) / 100.0) }
        else { cmd("vol", pct) }
    }

    // MARK: Web API (via the web player's own token)

    private func api(_ path: String) async -> Data? {
        await withCheckedContinuation { cont in
            webView.callAsyncJavaScript(
                "return await window.__spotifyre_api(path)",
                arguments: ["path": path],
                in: nil,
                in: .page
            ) { result in
                switch result {
                case .success(let v):
                    let s = (v as? String) ?? ""
                    NSLog("Spotifyre api(%@) -> %@", path, String(s.prefix(120)))
                    cont.resume(returning: s.data(using: .utf8))
                case .failure(let e):
                    NSLog("Spotifyre api(%@) FAILED: %@", path, "\(e)")
                    cont.resume(returning: nil)
                }
            }
        }
    }

    // MARK: Native ad-free engine (in-page)

    /// Inspect every backend request netlog forwards. When the web player
    /// resolves a track's encrypted file (storage-resolve on audio/interactive),
    /// mirror it: play that exact file ad-free through the native engine. Ads are
    /// delivered over a different endpoint, so they never reach this path.
    private func inspectBackendRequest(_ body: Any) {
        guard let o = body as? [String: Any], let url = o["url"] as? String else { return }
        guard url.contains("storage-resolve"), url.contains("audio/interactive") else { return }
        guard let m = url.range(of: #"interactive/(\d+)/([0-9a-fA-F]{20,})"#,
                                options: .regularExpression) else { return }
        let seg = String(url[m]).split(separator: "/")   // ["interactive","<fmt>","<file_id>"]
        guard seg.count == 3 else { return }
        let fmt = String(seg[1]); let fileId = String(seg[2])
        NSLog("Spotifyre: web storage-resolve fmt=%@ fid=%@", fmt, String(fileId.prefix(10)))
        nativeLog("sw: web storage-resolve fmt=\(fmt) fid=\(String(fileId.prefix(10))) on=\(nativeEngineOn) haveTok=\(!bearer.isEmpty && !clientToken.isEmpty)")
        guard !bearer.isEmpty, !clientToken.isEmpty else { return }
        // Don't play anything the user didn't ask for. On launch the Spotify web
        // player auto-resumes the context we loaded only for token capture; left
        // alone it plays as a surprise "first song". Until the user actually picks
        // something (play/next/prev set userWantsPlayback), pause that auto-resume
        // and play nothing — the app opens silent, not on a random default track.
        // This runs whether or not the native engine is on.
        guard userWantsPlayback else {
            nativeLog("sw: ignoring auto-resume (no user play yet) — pausing web")
            DispatchQueue.main.async { self.cmd("pause") }
            return
        }
        // Native engine path (opt-in): mirror the resolved file ad-free. When the
        // native engine is off, the audible web player IS the audio source and
        // nothing further is needed here.
        guard nativeEngineOn, fileId != lastNativeFileId else { return }
        lastNativeFileId = fileId
        nativeLive = false
        nativeStatus = "native: loading track…"
        nativeEngine.playFileId(fileId: fileId, fmt: fmt, bearer: bearer, clientToken: clientToken)
        armNativeFallback()
    }

    /// If native hasn't produced audio yet, DON'T unmute the web player — that
    /// would let ads through, which is the whole thing we're avoiding. Instead
    /// keep the web player muted and keep nudging native (re-acquire EME + replay
    /// the track); it engages the moment the app is frontmost. Re-arm so it keeps
    /// trying. Worst case: silence until the user focuses the window once — never
    /// ads.
    private func armNativeFallback() {
        nativeFallbackTimer?.invalidate()
        nativeFallbackTimer = Timer.scheduledTimer(withTimeInterval: 12, repeats: false) { [weak self] _ in
            guard let self = self, self.nativeEngineOn, !self.nativeLive else { return }
            nativeLog("sw: native not live yet — keep web muted, re-nudge native")
            self.muteWebPlayer(true)
            self.nativeEngine.warm()
            self.nativeEngine.retry()
            self.nativeStatus = "native: starting… (focus the window if silent)"
            self.armNativeFallback()   // keep trying; no ads ever
        }
    }

    /// Mute (or unmute) the web player's media (top frame + same-origin iframes)
    /// so Spotify's audio — including ads — is silent while the native engine is
    /// the audio source.
    func muteWebPlayer(_ on: Bool) {
        let b = on ? "true" : "false"
        let js = """
        (function(m){function mute(doc){try{doc.querySelectorAll('audio,video').forEach(function(e){e.muted=m;if(m)e.volume=0;});}catch(e){}}
        mute(document);for(var i=0;i<window.frames.length;i++){try{mute(window.frames[i].document);}catch(e){}}})(\(b));
        """
        webView.evaluateJavaScript(js)
    }

    func play(uri: String) {
        // The user chose this — allow autostart to click Play, and invalidate any
        // pending autostart retries from a previous navigation so they can't fire
        // later and overlap this track.
        userWantsPlayback = true
        autostartGen += 1
        // Stop whatever the native engine is currently playing so the old track
        // can't overlap the new one during the web-player navigation + handoff.
        nativeEngine.stop()
        lastNativeFileId = ""
        // Remember the context so the native engine (and re-engage) can use it.
        if uri.contains(":playlist:") || uri.contains(":album:") || uri.contains(":artist:") {
            currentContextUri = uri
        }
        // The web player is always the brain: navigate/play there. When its
        // now-playing bar lands on a real track, the state handler mirrors it to
        // the native ad-free engine. (So we do NOT call native directly here.)
        // Try the Web API (works on Premium). On free it returns 403, so fall
        // back to navigating the hidden web player to the context (one tap to
        // re-engage the FairPlay media element after the SPA load).
        webView.callAsyncJavaScript(
            "return await window.__spotifyre_play_uri(uri)",
            arguments: ["uri": uri], in: nil, in: .page
        ) { [weak self] r in
            var ok = false
            if case .success(let v) = r, let s = v as? String,
               s.hasPrefix("play:2") { ok = true }
            NSLog("Spotifyre play(%@) -> %@ (ok=%@)", uri, "\(r)", "\(ok)")
            if !ok { self?.navigateToContext(uri) }
        }
    }

    /// Fallback: open the context in the web player (keeps the logged-in session).
    private func navigateToContext(_ uri: String) {
        let parts = uri.split(separator: ":")
        guard parts.count == 3 else { return }
        let url = "https://open.spotify.com/\(parts[1])/\(parts[2])"
        DispatchQueue.main.async {
            self.engaged = false // show the web player for the one re-engage tap
            self.webView.load(URLRequest(url: URL(string: url)!))
        }
    }

    private var startedLibrary = false
    func startLibraryRefresh() {
        guard !startedLibrary else { return }
        startedLibrary = true
        libraryTimer?.invalidate()
        // Read the library/queue from the web player's DOM (no API rate limits).
        libraryTimer = Timer.scheduledTimer(withTimeInterval: 4, repeats: true) { [weak self] _ in
            self?.loadDomLibrary()
        }
        loadDomLibrary()
    }

    func loadDomLibrary() {
        webView.evaluateJavaScript(
            "window.__spotifyre_dom_library ? window.__spotifyre_dom_library() : '[]'"
        ) { [weak self] r, _ in
            guard let s = r as? String, let data = s.data(using: .utf8),
                  let arr = try? JSONDecoder().decode([DomItem].self, from: data), !arr.isEmpty
            else { return }
            let items = arr.map { Playlist(id: $0.uri, name: $0.name,
                                           image: $0.image.isEmpty ? nil : $0.image, uri: $0.uri) }
            NSLog("Spotifyre: DOM library -> %d items", items.count)
            DispatchQueue.main.async { self?.playlists = items }
        }
        // Authoritative up-next queue from the Web API (async JS → callAsync).
        webView.callAsyncJavaScript(
            "return await window.__spotifyre_queue_get();",
            arguments: [:], in: nil, in: .page
        ) { [weak self] result in
            guard case let .success(v) = result, let s = v as? String,
                  let data = s.data(using: .utf8),
                  let arr = try? JSONDecoder().decode([DomQItem].self, from: data)
            else { return }
            let items = arr.map { QTrack(title: $0.title, artist: $0.artist) }
            nativeLog("sw: queue_get -> \(items.count) tracks")
            DispatchQueue.main.async { self?.queue = items }
        }
    }

    /// Add a track URI to the web player's queue; native mirrors it ad-free when
    /// it comes up. Refreshes the queue display shortly after.
    func addToQueue(_ uri: String) {
        webView.callAsyncJavaScript(
            "return await window.__spotifyre_queue_add(u);",
            arguments: ["u": uri], in: nil, in: .page
        ) { [weak self] result in
            if case let .success(v) = result { NSLog("Spotifyre: queue_add -> %@", (v as? String) ?? "?") }
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.6) { self?.loadDomLibrary() }
        }
    }

    func search(_ q: String) {
        // Pass the query as a bound argument rather than interpolating it into the
        // JS source — interpolation only stripped `"` and could break/inject on
        // backslashes, newlines, backticks, etc.
        webView.callAsyncJavaScript(
            "window.__spotifyre_search(q); return true;",
            arguments: ["q": q], in: nil, in: .page
        ) { _ in }
        DispatchQueue.main.async { self.engaged = false } // show the player's results
    }

    func webView(_ w: WKWebView, didFinish n: WKNavigation!) {
        let url = w.url?.absoluteString ?? "?"
        NSLog("Spotifyre: loaded %@", url)
        nativeLog("sw: loaded \(url)")
        // Auto-click Play a few times once a context page has loaded — but ONLY
        // when the user actually asked to play something. At launch we load a
        // default playlist page just to wake the web player (token capture); we
        // must NOT auto-play it (that was the surprise Christmas song). Each user
        // play bumps autostartGen; stale delayed retries bail when it changes.
        guard userWantsPlayback,
              url.contains("/playlist/") || url.contains("/album/") || url.contains("/track/")
        else { return }
        let gen = autostartGen
        for delay in [1.5, 3.0, 5.0] {
            DispatchQueue.main.asyncAfter(deadline: .now() + delay) { [weak self] in
                guard let self = self, self.autostartGen == gen else { return }
                self.autostart()
            }
        }
    }

    private func appendCapture(_ body: Any) {
        guard captureEnabled else { return } // debug-only; no I/O in normal use
        // Serialize + write off the main thread on a serial queue so a request
        // burst never blocks the UI, and cap the file so it can't grow unbounded.
        captureQueue.async { [weak self] in
            guard let self = self,
                  let data = try? JSONSerialization.data(withJSONObject: body) else { return }
            if self.captureHandle == nil {
                FileManager.default.createFile(atPath: self.captureURL.path, contents: nil)
                self.captureHandle = try? FileHandle(forWritingTo: self.captureURL)
            }
            guard let h = self.captureHandle else { return }
            let offset = (try? h.offset()) ?? h.offsetInFile
            if offset > self.captureCapBytes { return } // reached cap — stop writing
            h.seekToEndOfFile()
            h.write(data)
            h.write(Data([0x0a])) // newline
        }
    }
}

/// Forwards WKScriptMessage callbacks to a weakly-held delegate so the user
/// content controller (which retains its handlers strongly) can't create a
/// retain cycle that leaks the PlayerController and its WebView.
final class WeakScriptMessageHandler: NSObject, WKScriptMessageHandler {
    private weak var delegate: WKScriptMessageHandler?
    init(_ delegate: WKScriptMessageHandler) { self.delegate = delegate }
    func userContentController(_ c: WKUserContentController, didReceive msg: WKScriptMessage) {
        delegate?.userContentController(c, didReceive: msg)
    }
}
