// Data models + Spotify Web API decoding for Spotifyre.

import Foundation

struct Playlist: Identifiable, Hashable {
    let id: String
    let name: String
    let image: String?
    let uri: String
}

struct QTrack: Identifiable, Hashable {
    let id = UUID()
    let title: String
    let artist: String
}

// DOM-scraped library/queue (reliable, no API rate limits).
struct DomItem: Decodable { let uri: String; let name: String; let image: String }
struct DomQItem: Decodable { let title: String; let artist: String }

// Spotify Web API decoding (internal so the controller in its own file can use it).
struct APIEnvelope: Decodable { let status: Int; let body: String }
struct SpImage: Decodable { let url: String }
struct SpArtist: Decodable { let name: String }
struct PlaylistsResponse: Decodable {
    struct Item: Decodable {
        let id: String; let name: String; let uri: String; let images: [SpImage]?
    }
    let items: [Item]
}
struct QueueResponse: Decodable {
    struct Item: Decodable { let name: String; let artists: [SpArtist] }
    let queue: [Item]
}

/// Resource lookup that works on any Mac. SwiftPM's generated `Bundle.module`
/// only checks the .app root and the build machine's .build path (then traps),
/// while package.sh puts the resource bundle in Contents/Resources.
enum AppResources {
    static func url(_ name: String, _ ext: String) -> URL? {
        if let dir = Bundle.main.resourceURL?.appendingPathComponent("Spotifyre_Spotifyre.bundle"),
           let url = Bundle(url: dir)?.url(forResource: name, withExtension: ext) {
            return url
        }
        if let url = Bundle.main.url(forResource: name, withExtension: ext) { return url }
        // Unpackaged dev runs (`swift run`) only; never reachable from a .app.
        guard Bundle.main.bundleURL.pathExtension != "app" else { return nil }
        return Bundle.module.url(forResource: name, withExtension: ext)
    }
}
