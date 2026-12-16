import XCTest
@testable import DotrinoNative

/// The same vectors as `dotrino-proxy-client/test/profile-transport.test.mjs` and `ProfileTransportTest.kt`.
final class ProfileTransportTests: XCTestCase {
    private let now: Int64 = 1796569200000 // 2026-12-06T15:00:00Z
    private let s3 = ["MAILBOX_BUCKET": "my-box", "MAILBOX_ACCESS_KEY_ID": "AKIDEXAMPLE", "MAILBOX_SECRET_ACCESS_KEY": "wJalrXUtnFEMI/K7MDENG+bPxRfiCYEXAMPLEKEY"]
    private func sig(_ u: String) -> String { URLComponents(string: u)!.queryItems!.first { $0.name == "X-Amz-Signature" }!.value! }
    private func code(_ e: Error) -> String? { ProfileTransport.codeOf(e) }

    func testStatusWithoutValues() throws {
        let a = try ProfileTransport.status([:]); XCTAssertFalse(a.turn); XCTAssertFalse(a.mailbox)
        let b = try ProfileTransport.status(["TURN_PROVIDER": "coturn", "TURN_URLS": "turn:x", "TURN_SECRET": "s"].merging(s3) { $1 })
        XCTAssertTrue(b.turn); XCTAssertTrue(b.mailbox)
    }

    func testHalfAConfigurationIsAnError() {
        XCTAssertThrowsError(try ProfileTransport.turnProvider(["TURN_PROVIDER": "cloudflare", "TURN_KEY_ID": "k"])) { XCTAssertEqual(code($0), "transport-incomplete") }
        XCTAssertThrowsError(try ProfileTransport.turnProvider(["TURN_PROVIDER": "twilio"])) { XCTAssertEqual(code($0), "transport-unknown-provider") }
        XCTAssertThrowsError(try ProfileTransport.mailboxConfig(["MAILBOX_BUCKET": "b"])) { XCTAssertEqual(code($0), "transport-incomplete") }
        XCTAssertThrowsError(try ProfileTransport.mailboxConfig(s3.merging(["MAILBOX_TTL_HOURS": "200"]) { $1 })) { XCTAssertEqual(code($0), "transport-incomplete") }
    }

    func testCoturnCredential() async throws {
        let r = try await ProfileTransport.iceServersFrom(["TURN_PROVIDER": "coturn", "TURN_URLS": "turn:t.example.com:3478, turns:t.example.com:5349", "TURN_SECRET": "s3cret"],
                                                          who: "ABCD-1234", ttl: 0, now: now)
        XCTAssertEqual(r.iceServers, [IceServer(urls: ["turn:t.example.com:3478", "turns:t.example.com:5349"], username: "1796569200:ABCD-1234", credential: "yE+g2Rzq9+fWzmmdKkv6Vk6W7iM=")])
        XCTAssertEqual(r.expires, now)
    }

    func testCloudflareAsksGenerateIceServers() async throws {
        final class Box: @unchecked Sendable { var url = ""; var auth = ""; var body = Data() }
        let box = Box()
        let http: ProfileTransport.Http = { _, url, headers, body in
            box.url = url; box.auth = headers["Authorization"] ?? ""; box.body = body ?? Data()
            return (200, Data(#"{"iceServers":[{"urls":["turn:turn.cloudflare.com:3478"],"username":"u","credential":"c"}]}"#.utf8))
        }
        let r = try await ProfileTransport.iceServersFrom(["TURN_PROVIDER": "cloudflare", "TURN_KEY_ID": "kid", "TURN_KEY_API_TOKEN": "tok"], now: now, http: http)
        XCTAssertEqual(box.url, "https://rtc.live.cloudflare.com/v1/turn/keys/kid/credentials/generate-ice-servers")
        XCTAssertEqual(box.auth, "Bearer tok")
        XCTAssertEqual(try JSON.parse(box.body)["ttl"]?.int, 600)
        XCTAssertEqual(r.iceServers[0].credential, "c")
        XCTAssertEqual(r.expires, now + 600_000)
        do { _ = try await ProfileTransport.iceServersFrom(["TURN_PROVIDER": "cloudflare", "TURN_KEY_ID": "k", "TURN_KEY_API_TOKEN": "t"], http: { _, _, _, _ in (401, Data()) }); XCTFail() }
        catch { XCTAssertEqual(code(error), "turn-provider-error") }
    }

    func testNoTurnNoMailboxSaySo() async {
        do { _ = try await ProfileTransport.iceServersFrom([:]); XCTFail() } catch { XCTAssertEqual(code(error), "no-turn") }
        XCTAssertThrowsError(try ProfileTransport.mailboxUrlsFrom([:])) { XCTAssertEqual(code($0), "no-mailbox") }
    }

    func testSigv4MatchesBotocoreAws() throws {
        let r = try ProfileTransport.mailboxUrlsFrom(s3, now: now, key: "dotrino/abc")
        XCTAssertTrue(r.put.hasPrefix("https://s3.us-east-1.amazonaws.com/my-box/dotrino/abc?"), r.put)
        XCTAssertEqual(sig(r.put), "b2169e1005240d74d23357acbed413204f00423ee0a3b0a3e6e5be20a942c01c")
        XCTAssertEqual(sig(r.get), "aa7d4f78659044d15945aaf05ef078251af7d770993592f2be69c70b9897dbd1")
        XCTAssertEqual(r.expires, now + 24 * 3600 * 1000)
    }

    func testSigv4MatchesBotocoreR2() throws {
        let r = try ProfileTransport.mailboxUrlsFrom(s3.merging(["MAILBOX_ENDPOINT": "https://acc123.r2.cloudflarestorage.com", "MAILBOX_REGION": "auto"]) { $1 }, now: now, key: "dotrino/abc")
        XCTAssertTrue(r.get.hasPrefix("https://acc123.r2.cloudflarestorage.com/my-box/dotrino/abc?"))
        XCTAssertEqual(sig(r.put), "905ff738dcdea5c28d51f0985ca48c01d1b70f2547c461a511f29703931bfc47")
        XCTAssertEqual(sig(r.get), "4bcf3a86b5ba4a9642f16e8d105afb8756f6120a0c3e53d270c5836a6cd7925d")
    }

    func testAFreshRandomNamePerObject() throws {
        let a = try ProfileTransport.mailboxUrlsFrom(s3), b = try ProfileTransport.mailboxUrlsFrom(s3)
        XCTAssertNotNil(a.key.range(of: "^dotrino/[0-9a-f]{32}$", options: .regularExpression))
        XCTAssertNotEqual(a.key, b.key)
    }
}

final class MailboxTests: XCTestCase {
    final class Store: @unchecked Sendable { var objects: [String: Data] = [:] }
    final class Src: ProfileTransport.Source, @unchecked Sendable {
        func ice() async throws -> ProfileTransport.Ice { throw ProfileTransport.TransportError("no", code: "no-turn") }
        func mailbox() async throws -> ProfileTransport.MailboxUrls {
            ProfileTransport.MailboxUrls(put: "https://box.example/o1?sig=put", get: "https://box.example/o1?sig=get", key: "o1", expires: 99)
        }
    }
    private let store = Store()
    private var http: ProfileTransport.Http {
        let store = self.store
        return { method, url, _, body in
            let key = String(url.split(separator: "?")[0])
            switch method {
            case "PUT": store.objects[key] = body; return (200, Data())
            case "GET": return store.objects[key].map { (200, $0) } ?? (404, Data())
            default: return (405, Data())
            }
        }
    }

    private func code(_ expected: String, _ block: () async throws -> Void) async {
        do { try await block(); XCTFail("expected \(expected)") } catch let e as Mailbox.MailboxError { XCTAssertEqual(e.code, expected) } catch { XCTFail("\(error)") }
    }

    func testTheCouldNotDownloadItIsRecognised() {
        // The same shape proxy-client 0.75.0 sends (`MAILBOX_NACK_TAG`).
        let nack: JSON = ["t": "__dotrino_mailbox_nack", "id": "m1", "rid": "r", "code": "mailbox-fetch-failed"]
        XCTAssertTrue(Mailbox.isNack(nack))
        XCTAssertFalse(Mailbox.isNotice(nack))
        XCTAssertFalse(Mailbox.isNack(["t": "__dotrino_mailbox_nack"]))
    }

    func testPostThenFetchRoundTrips() async throws {
        let bytes = Data((0..<1_000_000).map { UInt8($0 % 251) })
        let notice = try await Mailbox.post(Src(), bytes, kind: "bin", http: http)
        XCTAssertTrue(Mailbox.isNotice(notice))
        XCTAssertNotEqual(notice["sha256"]?.string, Crypto.sha256Hex(bytes), "the bucket gets it encrypted")
        XCTAssertEqual(notice["key"]?.string.flatMap { Data(base64Encoded: $0) }?.count, 32)
        let (kind, got) = try await Mailbox.fetch(notice, http: http)
        XCTAssertEqual(kind, "bin"); XCTAssertEqual(got, bytes)
    }

    final class ManySrc: ProfileTransport.Source, @unchecked Sendable {
        var n = 0
        func ice() async throws -> ProfileTransport.Ice { throw ProfileTransport.TransportError("no", code: "no-turn") }
        func mailbox() async throws -> ProfileTransport.MailboxUrls {
            let k = "p\(n)"; n += 1
            return ProfileTransport.MailboxUrls(put: "https://box.example/\(k)?sig=put", get: "https://box.example/\(k)?sig=get", key: k, expires: Int64(50 + n))
        }
    }

    func testMoreThanOnePartGoesInPartsAndJoinsWhole() async throws {
        var bytes = Data(count: Mailbox.partBytes * 2 + 5)
        for i in stride(from: 0, to: bytes.count, by: 4096) { bytes[i] = UInt8(i % 253) }
        let notice = try await Mailbox.post(ManySrc(), bytes, kind: "bin", http: http)
        let parts = try XCTUnwrap(notice["parts"]?.array)
        XCTAssertEqual(parts.count, 3)
        XCTAssertEqual(notice["expires"]?.int, 51)
        let (kind, got) = try await Mailbox.fetch(notice, http: http)
        XCTAssertEqual(kind, "bin"); XCTAssertEqual(got, bytes)
        var swapped = notice.object!; swapped["parts"] = .array([parts[1], parts[0], parts[2]])
        let http = self.http
        await code("mailbox-bad-content") { _ = try await Mailbox.fetch(.object(swapped), http: http) }
    }

    func testTheDownloadSaysHowMuchHasCome() async throws {
        let bytes = Data((0..<300_000).map { UInt8($0 % 7) })
        let notice = try await Mailbox.post(Src(), bytes, kind: "bin", http: http)
        let http = self.http
        let ticks = Ticks()
        let download: ProfileTransport.Download = { url, _, onProgress in
            let (s, d) = try await http("GET", url, [:], nil)
            var i = 0; while i < d.count { i = min(d.count, i + 100_000); onProgress(Int64(i)) }
            return (s, d)
        }
        let (_, got) = try await Mailbox.fetch(notice, http: http, download: download) { ticks.add($0) }
        XCTAssertEqual(got, bytes)
        XCTAssertEqual(ticks.all.last, notice["size"]?.int)
        XCTAssertGreaterThan(ticks.all.count, 1)
    }

    func testABadNoticeOrContentStops() async throws {
        let good = try await Mailbox.post(Src(), Data("hola".utf8), kind: "json", http: http)
        func with(_ k: String, _ v: JSON) -> JSON { var o = good.object!; o[k] = v; return .object(o) }
        let http = self.http
        await code("mailbox-bad-notice") { _ = try await Mailbox.fetch(with("get", "http://box.example/o1"), http: http) }
        await code("mailbox-bad-notice") { _ = try await Mailbox.fetch(with("sha256", "xyz"), http: http) }
        await code("mailbox-bad-notice") { _ = try await Mailbox.fetch(with("size", .int(0)), http: http) }
        await code("mailbox-bad-notice") { _ = try await Mailbox.fetch(with("k", "exe"), http: http) }
        await code("mailbox-bad-content") { _ = try await Mailbox.fetch(with("size", .int(5)), http: http) }
        await code("mailbox-bad-content") { _ = try await Mailbox.fetch(with("sha256", .string(String(repeating: "0", count: 64))), http: http) }
        await code("mailbox-bad-notice") { _ = try await Mailbox.fetch(with("key", "short"), http: http) }
        await code("mailbox-bad-content") { _ = try await Mailbox.fetch(with("key", .string(Data(count: 32).base64EncodedString())), http: http) }
        await code("mailbox-fetch-failed") { _ = try await Mailbox.fetch(with("get", "https://box.example/none"), http: http) }
        await code("mailbox-upload-failed") { _ = try await Mailbox.post(Src(), Data("x".utf8), kind: "bin", http: { _, _, _, _ in (403, Data()) }) }
    }

    func testTheNoRoadErrorSaysTheSameNetworkWorks() {
        let e = Mailbox.needsDirectOrConfig(900_000, bin: true)
        XCTAssertEqual(e.code, "needs-direct-or-config")
        XCTAssertTrue(e.description.contains("works on the same network (direct WebRTC)"))
    }
}

private final class Ticks: @unchecked Sendable {
    private let lock = NSLock()
    private var list: [Int64] = []
    func add(_ v: Int64) { lock.lock(); list.append(v); lock.unlock() }
    var all: [Int64] { lock.lock(); defer { lock.unlock() }; return list }
}
