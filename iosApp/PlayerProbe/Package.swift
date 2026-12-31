// swift-tools-version: 6.1

import PackageDescription

// Links both players the way the app does, without the Kotlin framework, to check in minutes
// that each one calls its own FFmpeg. Only used on CI.
let package = Package(
    name: "PlayerProbe",
    platforms: [.iOS("17.4")],
    products: [.library(name: "PlayerProbe", targets: ["PlayerProbe"])],
    dependencies: [
        .package(path: "../../MPVKit"),
        .package(path: "../PlayerEngineKit"),
        .package(path: "../MpvMedia"),
    ],
    targets: [
        .target(name: "PlayerProbe"),
        .testTarget(
            name: "PlayerProbeTests",
            dependencies: [
                .product(name: "MPVKit", package: "MPVKit"),
                .product(name: "PlayerEngineKit", package: "PlayerEngineKit"),
                .product(name: "MpvMedia", package: "MpvMedia"),
            ]
        ),
    ],
    swiftLanguageModes: [.v5]
)
