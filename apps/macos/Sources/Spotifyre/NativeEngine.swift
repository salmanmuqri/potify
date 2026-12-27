// Spotifyre NATIVE macOS audio engine — ad-free FairPlay playback.
//
// Runs in a dedicated, hidden, TOP-LEVEL WKWebView (FairPlay EME resolves only
// in a top-level context — not in a subframe, and Spotify wraps EME in its own
// page). The page (native_engine.html) is loaded ONCE and kept alive with a
// near-silent keep-alive tone so WebKit never throttles it; each track is played
// by calling window.__play(file_id, fmt, bearer, clientToken) over the bridge.
//
// It plays only the track's own encrypted cbcs fMP4 (storage-resolve by
// file_id, mirrored from the web player), so Spotify can never inject an ad.
// Proven chain: research/native-audio/MACOS_FAIRPLAY.md.

import Foundation
import WebKit

/// Opt-in file logger: set SPOTIFYRE_NATIVE_LOG=/path to trace the native engine
/// end-to-end even when the app is launched via `open` (no stderr). Off by default.
func nativeLog(_ s: String) {
    guard let path = ProcessInfo.processInfo.environment["SPOTIFYRE_NATIVE_LOG"] else { return }
    let line = "\(Date().timeIntervalSince1970) \(s)\n"
    if let h = FileHandle(forWritingAtPath: path) {
        h.seekToEndOfFile(); h.write(line.data(using: .utf8)!); try? h.close()
    } else {
        try? line.write(toFile: path, atomically: true, encoding: .utf8)
    }
}

final class NativeEngine: NSObject, WKScriptMessageHandler, WKNavigationDelegate {
    /// Status callbacks (log-friendly strings) for the controller.
    var onStatus: ((String) -> Void)?
    /// Fired when the <audio> is actually decoding (real sound), not merely when
    /// a key installs — so "playing" means playing.
    var onPlaying: (() -> Void)?
    /// Real playback position/duration (ms) of the native <audio> element.
    var onProgress: ((_ posMs: Int, _ durMs: Int) -> Void)?

    let webView: WKWebView
    private var pageReady = false
    private var pending: (String, String, String, String)?  // fileId, fmt, bearer, ct

    override init() {
        let config = WKWebViewConfiguration()
        config.mediaTypesRequiringUserActionForPlayback = []
        webView = WKWebView(frame: .zero, configuration: config)
        super.init()
        // Weak proxy: WKUserContentController retains its message handlers, so
        // adding `self` directly would leak this engine + its WebView forever
        // (the same cycle PlayerController avoids).
        config.userContentController.add(WeakScriptMessageHandler(self), name: "nativeengine")
        webView.navigationDelegate = self
        webView.customUserAgent =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 " +
            "(KHTML, like Gecko) Version/17.0 Safari/605.1.15"
        loadPage()
    }

    private func loadPage() {
        guard let url = AppResources.url("native_engine", "html"),
              let html = try? String(contentsOf: url, encoding: .utf8) else { return }
        DispatchQueue.main.async { [webView] in
            webView.loadHTMLString(html, baseURL: URL(string: "https://open.spotify.com/"))
        }
    }

    /// Play a track by its encrypted file_id (ad-free). Safe to call repeatedly;
    /// the page swaps tracks without reloading.
    func playFileId(fileId: String, fmt: String, bearer: String, clientToken: String) {
        let args = (fileId, fmt, bearer, clientToken)
        guard pageReady else { pending = args; return }   // deliver on page load
        drive(args)
    }

    private func drive(_ a: (String, String, String, String)) {
        DispatchQueue.main.async { [weak self] in
            self?.webView.callAsyncJavaScript(
                "return await window.__play(fid, fmt, bearer, ct);",
                arguments: ["fid": a.0, "fmt": a.1, "bearer": a.2, "ct": a.3],
                in: nil, in: .page, completionHandler: { _ in })
        }
    }

    func stop()   { eval("window.__pause && window.__pause()") }
    func pause()  { eval("window.__pause && window.__pause()") }
    func resume() { eval("window.__resume && window.__resume()") }
    /// Seek the real audio to a fraction (0…1) of its duration.
    func seek(_ frac: Double) { eval("window.__seek && window.__seek(\(frac))") }
    /// Set the real audio volume (0…1).
    func setVolume(_ v: Double) { eval("window.__setvol && window.__setvol(\(v))") }

    private func eval(_ js: String) {
        DispatchQueue.main.async { [weak self] in self?.webView.evaluateJavaScript(js) }
    }

    deinit {
        webView.configuration.userContentController.removeScriptMessageHandler(forName: "nativeengine")
    }

    /// Nudge the page to (re)acquire FairPlay EME. macOS only grants it while the
    /// app is frontmost, so the controller calls this on launch and every time the
    /// app becomes active, until one attempt lands.
    func warm() {
        DispatchQueue.main.async { [weak self] in
            self?.webView.evaluateJavaScript("window.__warm && window.__warm()")
        }
    }

    /// Replay the last track (used when the app becomes active and native never
    /// managed to start — e.g. it was launched into the background).
    func retry() {
        DispatchQueue.main.async { [weak self] in
            self?.webView.evaluateJavaScript("window.__retry && window.__retry()")
        }
    }

    // MARK: delegates

    func webView(_ w: WKWebView, didFinish n: WKNavigation!) {
        pageReady = true
        nativeLog("native: engine page ready")
        onStatus?("native: engine page ready")
        if let p = pending { pending = nil; drive(p) }
    }

    func userContentController(_ c: WKUserContentController, didReceive msg: WKScriptMessage) {
        let body = (msg.body as? String) ?? "\(msg.body)"
        // Position updates are frequent — report them but don't spam the status
        // log/UI with them.
        if body.hasPrefix("POS ") {
            let parts = body.split(separator: " ")
            if parts.count == 3, let pos = Int(parts[1]), let dur = Int(parts[2]) {
                onProgress?(pos, dur)
            }
            return
        }
        nativeLog("js: \(body)")
        onStatus?("native/js: \(body)")
        // Only a real 'playing' (audio actually decoding) means native is live —
        // NOT 'KEYSTATUS usable', which a stale session can emit for the wrong
        // track and prematurely disarm the retry/fallback.
        if body.hasPrefix("PLAYING") { onPlaying?() }
    }
}
