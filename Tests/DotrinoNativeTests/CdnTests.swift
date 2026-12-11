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

    /// `encKeyId` of `@dotrino/identity` (= `wrapKeyOf` of proxy-client 0.67.0) for this key.
    private let key = "{\"kty\":\"EC\",\"crv\":\"P-256\",\"x\":\"f83OJ3D2xF1Bg8vub9tLe1gHMzV76e8Tus9uPHvRVEU\",\"y\":\"x_FEzRu9m36HLN_tue659LNpXW6pCyStikYjKIWI5a0\"}"

    func testWrapKeyIsTheIdentityOne() throws {
        XCTAssertEqual(try Cdn.wrapKeyOf(key), "a0a232c2f194a535")
    }
    func testSealedForReadsTheWrap() {
        let env = "{\"app\":\"messenger\",\"sealed\":{\"v\":2,\"iv\":\"i\",\"ct\":\"c\",\"wrap\":{\"a0a232c2f194a535\":{}}},\"from\":\"x\"}"
        XCTAssertEqual(Cdn.sealedFor(text: env), ["a0a232c2f194a535"])
        XCTAssertNil(Cdn.sealedFor(text: "{\"v\":1,\"sealed\":{\"ct\":\"x\",\"epk\":{}}}"))
        XCTAssertNil(Cdn.sealedFor(text: "not json"))
    }
    func testStoreKeepsListsAndForgets() {
        let st = Cdn.Store()
        let to = Cdn.recipientKey(key)
        st.put(Cdn.Kept(h: "h1", to: to, app: "messenger", ts: Int64(Date().timeIntervalSince1970 * 1000), text: "w", bytes: nil, from: "PK-ANA"))
        XCTAssertEqual(st.list(to, app: "messenger"), ["h1"])
        XCTAssertEqual(st.list(to, app: nil), ["h1"])
        XCTAssertEqual(st.list(to, app: "chess"), [])
        XCTAssertEqual(st.get(to, "h1")?.from, "PK-ANA")
        st.drop(to, ["h1"])
        XCTAssertNil(st.get(to, "h1"))
    }
}
