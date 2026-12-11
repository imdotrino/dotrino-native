import XCTest
@testable import DotrinoNative

/// The account's CDN (`@dotrino/proxy-client` docs/cdn-de-la-cuenta.md): the fingerprint of a wire
/// has to be the same in JS, Kotlin and Swift, or a device says it lacks what it already has.
/// Vectors: `wireHash` of `@dotrino/proxy-client` 0.66.0. The same cases as `CdnTest.kt`.
final class CdnTests: XCTestCase {
    func testTextFingerprintIsTheJsOne() {
        XCTAssertEqual(ProxyConnection.cdnHash(text: "{\"t\":\"x\"}"), "e5d7a959934d77bd6ca3c16ec1c548b2")
    }
    func testBytesFingerprintIsTheJsOne() {
        XCTAssertEqual(ProxyConnection.cdnHash(bytes: Data([1, 2, 3])), "a7886f080d29f991b24c56a3f7e64190")
    }
}
