// swift-tools-version: 6.1

import PackageDescription

// Everything outside mpv itself that reads MPVKit's FFmpeg. The app also imports AetherEngine, whose
// FFmpeg headers define the same C types differently, and one Swift module cannot see both.
// Library evolution plus internal imports keep these headers out of the app.
let package = Package(
    name: "MpvMedia",
    platforms: [.iOS("17.4")],
    products: [.library(name: "MpvMedia", targets: ["MpvMedia"])],
    dependencies: [.package(path: "../../MPVKit")],
    targets: [
        .target(
            name: "MpvMedia",
            dependencies: [.product(name: "MPVKit", package: "MPVKit")],
            swiftSettings: [.unsafeFlags(["-enable-library-evolution"])]
        ),
    ],
    swiftLanguageModes: [.v5]
)
