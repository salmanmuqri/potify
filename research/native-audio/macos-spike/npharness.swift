import AppKit
import WebKit
import Foundation

let cfg = try! String(contentsOfFile: "/tmp/claude-501/resolved.json", encoding: .utf8)
let htmlPath = "/private/tmp/claude-501/s/019759003836/scratchpad/nativeplayer.html"
let html = try! String(contentsOfFile: htmlPath, encoding: .utf8)

final class H: NSObject, WKScriptMessageHandler, WKNavigationDelegate {
    func userContentController(_ c: WKUserContentController, didReceive m: WKScriptMessage) {
        let s = (m.body as? String) ?? "\(m.body)"
        print("JS> \(s)")
        if s.contains("RESULT AUDIBLE") || s.contains("RESULT PLAYING") {
            print("=== NATIVE FAIRPLAY PLAYBACK CONFIRMED ===")
        }
    }
    func webView(_ w: WKWebView, didFinish n: WKNavigation!) { print("harness: page loaded") }
}

let app = NSApplication.shared
app.setActivationPolicy(.accessory)
let h = H()
let conf = WKWebViewConfiguration()
conf.mediaTypesRequiringUserActionForPlayback = []
// inject config before document scripts
let inject = "window.__CFG = \(cfg);"
conf.userContentController.addUserScript(WKUserScript(source: inject, injectionTime: .atDocumentStart, forMainFrameOnly: true))
conf.userContentController.add(h, name: "spike")
let wv = WKWebView(frame: NSRect(x:0,y:0,width:400,height:200), configuration: conf)
wv.navigationDelegate = h
wv.customUserAgent = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Safari/605.1.15"
let win = NSWindow(contentRect: NSRect(x:0,y:0,width:400,height:200), styleMask: [.titled], backing: .buffered, defer: false)
win.contentView = wv
win.orderFrontRegardless()
wv.loadHTMLString(html, baseURL: URL(string: "https://open.spotify.com/")!)

// exit after 30s
DispatchQueue.main.asyncAfter(deadline: .now() + 30) { print("harness: timeout exit"); exit(0) }
app.run()
