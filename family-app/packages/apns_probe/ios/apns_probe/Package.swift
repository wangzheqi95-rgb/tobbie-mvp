// swift-tools-version: 5.9
import PackageDescription

let package = Package(
    name: "apns_probe",
    platforms: [.iOS("13.0")],
    products: [
        .library(name: "apns-probe", targets: ["apns_probe"])
    ],
    dependencies: [
        .package(name: "FlutterFramework", path: "../FlutterFramework")
    ],
    targets: [
        .target(
            name: "apns_probe",
            dependencies: [
                .product(name: "FlutterFramework", package: "FlutterFramework")
            ]
        )
    ]
)
