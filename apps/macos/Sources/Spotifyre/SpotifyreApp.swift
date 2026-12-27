// Spotifyre — branch 2 macOS app entry point.
//
// The real Spotify web player runs in a hidden WKWebView for login, browsing
// and metadata. Our own Apple Music-style UI + menubar drive it through
// control.js; the ad guard performs the §9 tail-seek skip on the media element.
// First run shows the web player for login; after that it's hidden and keeps
// playing while our UI is the face.
//
// AD-FREE engine (NativeEngine.swift, opt-in via the toolbar "Ad-free" toggle):
// resolves a track's own encrypted stream (dealer/connect-state/storage-resolve)
// and decrypts it with FairPlay via modern EME in a second WKWebView we own, so
// Spotify never injects an ad. This supersedes the old "native can't decode free
// audio" assumption — see research/native-audio/MACOS_FAIRPLAY.md (SOLVED).
//
// Files: Models.swift · PlayerController.swift · Views.swift · this.

import AppKit
import SwiftUI

// Forces a normal foreground app so the window comes to the front, takes focus
// (so typing in Search works instead of beeping), and responds to Dock clicks.
final class AppDelegate: NSObject, NSApplicationDelegate, NSWindowDelegate {
    weak var mainWindow: NSWindow?

    func applicationDidFinishLaunching(_ note: Notification) {
        NSApp.setActivationPolicy(.regular)
        NSApp.activate(ignoringOtherApps: true)
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.3) { [weak self] in
            self?.attachWindow()
        }
    }

    /// Grab the single window and take over its close behavior.
    private func attachWindow() {
        guard let w = NSApp.windows.first(where: { $0.canBecomeMain }) else { return }
        mainWindow = w
        w.delegate = self
        NSApp.activate(ignoringOtherApps: true)
        w.makeKeyAndOrderFront(nil)
    }

    // Red button / Cmd+W: HIDE the window instead of destroying it. Destroying it
    // would also tear down the hidden WebView and stop playback — so we orderOut
    // (keeps audio alive), drop the Dock icon, and keep running in the menu bar.
    func windowShouldClose(_ sender: NSWindow) -> Bool {
        sender.orderOut(nil)
        NSApp.setActivationPolicy(.accessory)
        return false
    }

    func applicationShouldTerminateAfterLastWindowClosed(_ s: NSApplication) -> Bool { false }

    /// Bring the window back to the front (from the menu bar's "Open window").
    func showWindow() {
        if mainWindow == nil {
            mainWindow = NSApp.windows.first(where: { $0.canBecomeMain || $0.contentView != nil })
            mainWindow?.delegate = self
        }
        NSApp.setActivationPolicy(.regular)
        // Policy change + activation must land on the next runloop tick or the
        // window won't come forward from the menu-bar popover context.
        DispatchQueue.main.async {
            NSApp.activate(ignoringOtherApps: true)
            if let w = self.mainWindow {
                w.setIsVisible(true)
                w.makeKeyAndOrderFront(nil)
                w.orderFrontRegardless()
            }
        }
    }

    func applicationShouldHandleReopen(_ s: NSApplication, hasVisibleWindows flag: Bool) -> Bool {
        showWindow()
        return true
    }
}

@main
struct SpotifyreApp: App {
    @NSApplicationDelegateAdaptor(AppDelegate.self) var appDelegate
    @StateObject private var controller = PlayerController()

    var body: some Scene {
        // A single Window (not WindowGroup) so only ONE window can ever exist.
        Window("Potify", id: "main") {
            ContentView(c: controller)
                .preferredColorScheme(.dark)
        }
        .windowStyle(.hiddenTitleBar)
        .windowResizability(.contentSize)

        MenuBarExtra {
            MenuBarContent(c: controller)
        } label: {
            Image(systemName: controller.isAd ? "forward.end.alt.fill"
                  : (controller.playing ? "waveform" : "pause"))
        }
        .menuBarExtraStyle(.window)
    }
}
