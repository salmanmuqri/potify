// swift-tools-version:5.9
import PackageDescription

let package = Package(
    name: "Spotifyre",
    platforms: [.macOS(.v13)],
    targets: [
        .executableTarget(
            name: "Spotifyre",
            path: "Sources/Spotifyre",
            resources: [.process("Resources")]
        )
    ]
)
