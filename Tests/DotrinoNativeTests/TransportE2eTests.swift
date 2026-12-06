import CryptoKit
import XCTest
@testable import DotrinoNative

/// THE PROFILE'S TRANSPORT against a REAL proxy and vault (`test-vectors/e2e-transport.mjs`), the
/// same harness as `TransportE2eTest.kt`, served over HTTP from another machine of the LAN:
///
///   E2E_HOST=<ip> node test-vectors/e2e-transport.mjs /tmp/e2e/transport.json &
///   (cd /tmp/e2e && python3 -m http.server 8765) &
///   TEST_RUNNER_DOTRINO_E2E_TRANSPORT_URL=http://<ip>:8765/transport.json xcodebuild … test
final class TransportE2eTests: XCTestCase {
    private struct SoftKeys: DeviceKeys {
        let s: P256.Signing.PrivateKey
        let e: P256.KeyAgreement.PrivateKey
        let publickey: String
        var encPub: String { Crypto.jwk(raw: e.publicKey.rawRepresentation) }
        func signBytes(_ bytes: Data) throws -> String { Crypto.b64(try s.signature(for: bytes).rawRepresentation) }
        func agree(_ peer: P256.KeyAgreement.PublicKey) throws -> Data { try e.sharedSecretFromKeyAgreement(with: peer).withUnsafeBytes { Data($0) } }
    }

    private func harness() async throws -> JSON {
        guard let s = ProcessInfo.processInfo.environment["DOTRINO_E2E_TRANSPORT_URL"], let url = URL(string: s) else {
            throw XCTSkip("DOTRINO_E2E_TRANSPORT_URL not set: start test-vectors/e2e-transport.mjs to run this")
        }
        let (data, _) = try await URLSession.shared.data(from: url)
        return try JSON.parse(data)
    }

    private func client(_ f: JSON, _ which: String) async throws -> (VaultClient, ProxyConnection) {
        let n = f[which]!
        let k = try SoftKeys(s: .init(rawRepresentation: Crypto.fromB64url(n["privateJwk"]!["d"]!.string!)),
                             e: .init(rawRepresentation: Crypto.fromB64url(n["encPrivateJwk"]!["d"]!.string!)),
                             publickey: n["cert"]!["sub"]!.string!)
        let account = Account(id: which, name: "E2E", profileId: nil, vault: f["vault"]!.string!, proxy: f["proxyUrl"]!.string!,
                              cert: n["cert"]!, deviceId: n["deviceId"]!.string!)
        let conn = try ProxyConnection(account.proxy)
        try await conn.connect()
        try await conn.identify(k)
        return (VaultClient(account: account, keys: k, conn: conn), conn)
    }

    func testAPhoneWithTransportOpensTheDrawerAndMintsTurnAndMailbox() async throws {
        let f = try await harness()
        let (vc, conn) = try await client(f, "transport")
        defer { conn.close() }
        let vars = try await vc.transportVars()
        XCTAssertEqual(vars, f["vars"]!.object!.mapValues { $0.string! })
        let src = ProfileTransport.VaultSource(vault: vc, who: f["transport"]!["deviceId"]!.string!)
        let st = try await src.status(); XCTAssertTrue(st.turn); XCTAssertTrue(st.mailbox)
        let ice = try await src.ice()
        XCTAssertEqual(ice.iceServers.first?.urls, ["turn:t.example.com:3478", "turns:t.example.com:5349"])
        let box = try await src.mailbox()
        XCTAssertTrue(box.put.hasPrefix("https://s3.us-east-1.amazonaws.com/my-box/dotrino/"), box.put)
    }

    func testAPhoneWithoutTransportIsToldSo() async throws {
        let f = try await harness()
        let (vc, conn) = try await client(f, "noTransport")
        defer { conn.close() }
        do { _ = try await vc.transportVars(); XCTFail("a phone without the permission got the drawer") }
        catch let e as VaultError { XCTAssertEqual(e.code, "no-transport-permission") }
    }
}
