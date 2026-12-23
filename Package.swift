// swift-tools-version: 5.9
import PackageDescription

let package = Package(
    name: "SuiStudyCore",
    platforms: [.macOS(.v13), .iOS(.v16)],
    products: [.library(name: "SuiStudy", targets: ["SuiStudy"])],
    targets: [
        .target(name: "CSuiStudy", path: "native", publicHeadersPath: "include"),
        .target(name: "SuiStudy", dependencies: ["CSuiStudy"], path: "apple", resources: [.process("Resources")]),
        .testTarget(name: "SuiStudyTests", dependencies: ["SuiStudy"], path: "tests/apple")
    ],
    cxxLanguageStandard: .cxx17
)
