// swift-tools-version: 6.2

import PackageDescription

let package = Package(
    name: "SolomonPrimeKit",
    platforms: [
        .iOS(.v18),
        .macOS(.v15),
    ],
    products: [
        .library(name: "SolomonPrimeProtocol", targets: ["SolomonPrimeProtocol"]),
        .library(name: "SolomonPrimeKit", targets: ["SolomonPrimeKit"]),
        .library(name: "SolomonPrimeChatUI", targets: ["SolomonPrimeChatUI"]),
    ],
    dependencies: [
        .package(url: "https://github.com/steipete/ElevenLabsKit", exact: "0.1.0"),
        .package(url: "https://github.com/gonzalezreal/textual", exact: "0.3.1"),
    ],
    targets: [
        .target(
            name: "SolomonPrimeProtocol",
            path: "Sources/SolomonPrimeProtocol",
            swiftSettings: [
                .enableUpcomingFeature("StrictConcurrency"),
            ]),
        .target(
            name: "SolomonPrimeKit",
            dependencies: [
                "SolomonPrimeProtocol",
                .product(name: "ElevenLabsKit", package: "ElevenLabsKit"),
            ],
            path: "Sources/SolomonPrimeKit",
            resources: [
                .process("Resources"),
            ],
            swiftSettings: [
                .enableUpcomingFeature("StrictConcurrency"),
            ]),
        .target(
            name: "SolomonPrimeChatUI",
            dependencies: [
                "SolomonPrimeKit",
                .product(
                    name: "Textual",
                    package: "textual",
                    condition: .when(platforms: [.macOS, .iOS])),
            ],
            path: "Sources/SolomonPrimeChatUI",
            swiftSettings: [
                .enableUpcomingFeature("StrictConcurrency"),
            ]),
        .testTarget(
            name: "SolomonPrimeKitTests",
            dependencies: ["SolomonPrimeKit", "SolomonPrimeChatUI"],
            path: "Tests/SolomonPrimeKitTests",
            swiftSettings: [
                .enableUpcomingFeature("StrictConcurrency"),
                .enableExperimentalFeature("SwiftTesting"),
            ]),
    ])
