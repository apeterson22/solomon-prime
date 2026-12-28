// swift-tools-version: 6.2
// Package manifest for the SolomonPrime macOS companion (menu bar app + IPC library).

import PackageDescription

let package = Package(
    name: "SolomonPrime",
    platforms: [
        .macOS(.v15),
    ],
    products: [
        .library(name: "SolomonPrimeIPC", targets: ["SolomonPrimeIPC"]),
        .library(name: "SolomonPrimeDiscovery", targets: ["SolomonPrimeDiscovery"]),
        .executable(name: "SolomonPrime", targets: ["SolomonPrime"]),
        .executable(name: "solomonprime-mac", targets: ["SolomonPrimeMacCLI"]),
    ],
    dependencies: [
        .package(url: "https://github.com/orchetect/MenuBarExtraAccess", exact: "1.2.2"),
        .package(url: "https://github.com/swiftlang/swift-subprocess.git", from: "0.1.0"),
        .package(url: "https://github.com/apple/swift-log.git", from: "1.8.0"),
        .package(url: "https://github.com/sparkle-project/Sparkle", from: "2.8.1"),
        .package(url: "https://github.com/steipete/Peekaboo.git", branch: "main"),
        .package(path: "../shared/SolomonPrimeKit"),
        .package(path: "../../Swabble"),
    ],
    targets: [
        .target(
            name: "SolomonPrimeIPC",
            dependencies: [],
            swiftSettings: [
                .enableUpcomingFeature("StrictConcurrency"),
            ]),
        .target(
            name: "SolomonPrimeDiscovery",
            dependencies: [
                .product(name: "SolomonPrimeKit", package: "SolomonPrimeKit"),
            ],
            path: "Sources/SolomonPrimeDiscovery",
            swiftSettings: [
                .enableUpcomingFeature("StrictConcurrency"),
            ]),
        .executableTarget(
            name: "SolomonPrime",
            dependencies: [
                "SolomonPrimeIPC",
                "SolomonPrimeDiscovery",
                .product(name: "SolomonPrimeKit", package: "SolomonPrimeKit"),
                .product(name: "SolomonPrimeChatUI", package: "SolomonPrimeKit"),
                .product(name: "SolomonPrimeProtocol", package: "SolomonPrimeKit"),
                .product(name: "SwabbleKit", package: "swabble"),
                .product(name: "MenuBarExtraAccess", package: "MenuBarExtraAccess"),
                .product(name: "Subprocess", package: "swift-subprocess"),
                .product(name: "Logging", package: "swift-log"),
                .product(name: "Sparkle", package: "Sparkle"),
                .product(name: "PeekabooBridge", package: "Peekaboo"),
                .product(name: "PeekabooAutomationKit", package: "Peekaboo"),
            ],
            exclude: [
                "Resources/Info.plist",
            ],
            resources: [
                .copy("Resources/SolomonPrime.icns"),
                .copy("Resources/DeviceModels"),
            ],
            swiftSettings: [
                .enableUpcomingFeature("StrictConcurrency"),
            ]),
        .executableTarget(
            name: "SolomonPrimeMacCLI",
            dependencies: [
                "SolomonPrimeDiscovery",
                .product(name: "SolomonPrimeKit", package: "SolomonPrimeKit"),
                .product(name: "SolomonPrimeProtocol", package: "SolomonPrimeKit"),
            ],
            path: "Sources/SolomonPrimeMacCLI",
            swiftSettings: [
                .enableUpcomingFeature("StrictConcurrency"),
            ]),
        .testTarget(
            name: "SolomonPrimeIPCTests",
            dependencies: [
                "SolomonPrimeIPC",
                "SolomonPrime",
                "SolomonPrimeDiscovery",
                .product(name: "SolomonPrimeProtocol", package: "SolomonPrimeKit"),
                .product(name: "SwabbleKit", package: "swabble"),
            ],
            swiftSettings: [
                .enableUpcomingFeature("StrictConcurrency"),
                .enableExperimentalFeature("SwiftTesting"),
            ]),
    ])
