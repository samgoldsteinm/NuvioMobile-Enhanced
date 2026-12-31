// swift-tools-version: 6.1

import PackageDescription

// AetherEngine in a dynamic framework of its own. MPVKit links its FFmpeg statically into the app,
// and AetherEngine, linked beside it, would call that copy instead of the one it was built for.
let package = Package(
    name: "PlayerEngineKit",
    platforms: [.iOS("17.4")],
    products: [
        .library(name: "PlayerEngineKit", type: .dynamic, targets: ["PlayerEngineKit"]),
    ],
    dependencies: [
        .package(url: "https://github.com/superuser404notfound/AetherEngine", exact: "7.87.0"),
        .package(url: "https://github.com/superuser404notfound/FFmpegBuild", exact: "4.4.0"),
    ],
    targets: [
        .target(
            name: "PlayerEngineKit",
            dependencies: [.product(name: "AetherEngine", package: "AetherEngine")]
        ),
    ]
)
