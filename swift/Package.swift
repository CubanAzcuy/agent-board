// swift-tools-version:5.9
import PackageDescription

// The agent board's server in Swift, on Foundation only, so it builds wherever Swift does: macOS, Linux, Windows.
let package = Package(
    name: "board",
    platforms: [.macOS(.v13)],
    targets: [.executableTarget(name: "board", path: "Sources/board")]
)
