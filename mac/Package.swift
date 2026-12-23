// swift-tools-version: 6.0
import PackageDescription

// Build with ./build.sh, which compiles the Rust engine first and makes the app bundle.
let package = Package(
    name: "Leafmark",
    platforms: [.macOS(.v15)],
    targets: [
        .target(name: "CLeafmark"),
        .executableTarget(name: "Leafmark", dependencies: ["CLeafmark"], linkerSettings: [.unsafeFlags(["../engine/target/release/libleafmark.a"]), .linkedLibrary("sqlite3")]),
    ],
    swiftLanguageModes: [.v5]
)
