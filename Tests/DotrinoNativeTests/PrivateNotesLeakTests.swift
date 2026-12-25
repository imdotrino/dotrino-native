import XCTest
@testable import DotrinoNative

/// PRIVATE NOTES DO NOT LEAVE THE PHONE towards other people nor the registry. Only the API of the
/// 0.81.0 is used here, so the file compiles against it: there these tests FAIL on their assertions.
/// The rules, case by case and the same as the web, are in `PrivateNotesTests`. Same cases as
/// `PrivateNotesLeakTest.kt`. Every identity is made up.
final class PrivateNotesLeakTests: XCTestCase {
    typealias SoftKeys = ProfileTests.SoftKeys

    private let note = "NOTA-SECRETA-de-prueba"
    private let otherNote = "NOTA-DE-OTRO-de-prueba"
    private let subject = SoftKeys.fresh().publickey

    private func book(_ storage: PeerBook.MemoryStorage = .init(), _ keys: SoftKeys = .fresh(), acta: JSON? = nil) -> PeerBook {
        PeerBook(storage: storage, profile: Profile.of(keys, acta: acta))
    }

    /// An envelope signed as the 0.81.0 did it: with the note inside what is signed.
    private func rated(_ by: SoftKeys, _ rating: Int64, _ notes: String, _ issuedAt: Int64) throws -> JSON {
        var e: [String: JSON] = ["subject": .string(subject), "rating": .int(rating), "notes": .string(notes),
                                 "ratedBy": .string(by.publickey), "issuedAt": .int(issuedAt)]
        let signature = try by.signBytes(Data(try Canonical.stringify(.object(e)).utf8))
        e["signature"] = .string(signature)
        return .object(e)
    }

    private func stored(_ fields: [String: JSON]) -> PeerBook.MemoryStorage {
        var rec = fields
        rec["publickey"] = .string(subject)
        rec["lastSeen"] = .int(1000)
        return PeerBook.MemoryStorage(JSON.object([subject: .object(rec)]).text)
    }

    private func onDisk(_ s: PeerBook.MemoryStorage) throws -> JSON {
        try XCTUnwrap(try JSON.parse(try XCTUnwrap(s.text))[subject])
    }

    func testANewNoteIsNotInWhatOthersGet() throws {
        let b = book()
        let rec = try b.setRating(subject, 4, notes: note)
        XCTAssertEqual(rec["notes"]?.string, note, "mine, in my record")
        let mine = try XCTUnwrap(try b.ratingsFor(subject).mine)
        XCTAssertEqual(mine["notes"]?.string, "")
        XCTAssertFalse(mine.text.contains(note))
        XCTAssertEqual(try book().mergeEndorsements(subject, [mine]), 1, "others accept the signature")
    }

    func testANoteStoredBeforeStaysHereAndTheRatingIsSignedAgain() throws {
        let me = SoftKeys.fresh()
        let s = stored(["rating": 3, "myRating": try rated(me, 3, note, 1000)])
        let b = book(s, me)
        let mine = try XCTUnwrap(try b.ratingsFor(subject).mine)
        XCTAssertEqual(mine["notes"]?.string, "")
        XCTAssertEqual(mine["issuedAt"]?.int, 1001, "it replaces the one with the note")
        XCTAssertEqual(try b.get(subject)?["notes"]?.string, note, "the note is not lost")
        XCTAssertEqual(try book().mergeEndorsements(subject, [mine]), 1)
        // On disk it is out of the envelope too: another app of the phone, not updated yet, reads the same record.
        XCTAssertFalse(try XCTUnwrap(try onDisk(s)["myRating"]).text.contains(note))
    }

    func testJustReadingTheBookCleansItOnDisk() throws {
        let s = stored(["myRating": try rated(.fresh(), 3, note, 1000), "endorsements": .array([try rated(.fresh(), 2, otherNote, 1000)])])
        _ = try book(s).contacts()
        XCTAssertFalse(try XCTUnwrap(try onDisk(s)["myRating"]).text.contains(note))
        let text = try XCTUnwrap(s.text)
        XCTAssertFalse(text.contains(otherNote))
        XCTAssertTrue(text.contains(note), "mine is kept")
    }

    func testADeviceThatMayNotSignGivesNothingUntilOneCan() throws {
        let me = SoftKeys.fresh()
        let s = stored(["rating": 3, "myRating": try rated(me, 3, note, 1000)])
        let member: JSON = ["pub": .string(me.publickey), "caps": ["read"]]
        let noSign: JSON = ["members": .array([member])]
        let waiting = book(s, me, acta: noSign)
        XCTAssertNil(try waiting.ratingsFor(subject).mine)
        XCTAssertEqual(try waiting.get(subject)?["notes"]?.string, note, "the note is still there")
        let trust = try Reputation(profile: Profile.of(me, acta: noSign), peers: waiting).trustOf(subject)
        XCTAssertEqual(try XCTUnwrap(trust), 0.6, accuracy: 1e-9, "my trust in them still counts")
        XCTAssertEqual(try book(s, me).ratingsFor(subject).mine?["notes"]?.string, "")
    }

    func testSomebodyElsesNoteCountsButIsNotKeptNorPassedOn() throws {
        let s = PeerBook.MemoryStorage(), rater = SoftKeys.fresh()
        let b = book(s)
        XCTAssertEqual(try b.mergeEndorsements(subject, [try rated(rater, 2, otherNote, 1000)]), 1)
        XCTAssertFalse(try XCTUnwrap(s.text).contains(otherNote))
        XCTAssertEqual(try b.get(subject)?["endorsements"]?.array?.first?["rating"]?.int, 2)
        XCTAssertEqual(try b.ratingsFor(subject).endorsements.count, 0)
        // Once that person updates and it comes without note, it can be passed on again.
        XCTAssertEqual(try b.mergeEndorsements(subject, [try rated(rater, 2, "", 1001)]), 1)
        XCTAssertEqual(try b.ratingsFor(subject).endorsements.count, 1)
    }

    func testAnotherDeviceNotUpdatedDoesNotBringTheNoteBackIntoTheEnvelope() throws {
        let b = book(), old = SoftKeys.fresh()
        try b.setRating(subject, 4, notes: "la de antes")
        let at = nowMs() + 1000
        var theirs: [String: JSON] = ["publickey": .string(subject), "lastSeen": .int(at), "rating": 2,
                                      "notes": .string(note), "myRating": try rated(old, 2, note, at)]
        _ = try b.mergeFrom([.object(theirs)])
        let mine = try XCTUnwrap(try b.ratingsFor(subject).mine)
        XCTAssertEqual(mine["rating"]?.int, 2, "the newest wins, as always")
        XCTAssertFalse(mine.text.contains(note))
        XCTAssertEqual(try b.get(subject)?["notes"]?.string, note)
        // It gives it back again, seen later: the envelope with the note does not win.
        theirs["lastSeen"] = .int(at + 5000)
        _ = try b.mergeFrom([.object(theirs)])
        XCTAssertEqual(try b.ratingsFor(subject).mine, mine)
    }

    func testWhatGoesUpToTheVaultHasNoEnvelopeWithANote() async throws {
        let me = SoftKeys.fresh()
        let b = book(stored(["rating": 3, "myRating": try rated(me, 3, note, 1000)]), me)
        let vault = PeerBookBackupTests.FakeVault()
        _ = try await PeerBookBackup(profile: Profile.of(me), book: b).reconcile(vault.call)
        let peer = try XCTUnwrap(vault.t.values.first?["peer"])
        XCTAssertEqual(peer["notes"]?.string, note, "my note travels to my devices")
        XCTAssertEqual(peer["myRating"]?["notes"]?.string, "")
        XCTAssertNotNil(peer["myRating"]?["signature"]?.string)
    }

    // MARK: the registry

    /// A registry of the test: keeps what it is sent and says yes.
    final class FakeRegistry: URLProtocol {
        static let host = "registry.test"
        private static let lock = NSLock()
        private static var kept: [Data] = []
        static var bodies: [Data] { lock.withLock { kept } }
        static func reset() { lock.withLock { kept = [] } }

        override class func canInit(with request: URLRequest) -> Bool { request.url?.host == host }
        override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
        override func startLoading() {
            var body = request.httpBody ?? Data()
            if let stream = request.httpBodyStream {   // URLSession hands the body over as a stream
                stream.open()
                var buffer = [UInt8](repeating: 0, count: 4096)
                while true {
                    let n = stream.read(&buffer, maxLength: buffer.count)
                    if n <= 0 { break }
                    body.append(contentsOf: buffer[0..<n])
                }
                stream.close()
            }
            Self.lock.withLock { Self.kept.append(body) }
            let res = HTTPURLResponse(url: request.url!, statusCode: 200, httpVersion: "HTTP/1.1", headerFields: nil)!
            client?.urlProtocol(self, didReceive: res, cacheStoragePolicy: .notAllowed)
            client?.urlProtocol(self, didLoad: Data("{}".utf8))
            client?.urlProtocolDidFinishLoading(self)
        }
        override func stopLoading() {}
    }

    func testTheRegistryNeverGetsTheNote() async throws {
        FakeRegistry.reset()
        URLProtocol.registerClass(FakeRegistry.self)
        defer { URLProtocol.unregisterClass(FakeRegistry.self) }
        let me = Profile.of(SoftKeys.fresh())
        let b = PeerBook(storage: PeerBook.MemoryStorage(), profile: me)
        try await Reputation(profile: me, peers: b, baseUrl: "https://\(FakeRegistry.host)").rate(subject, ["confianza": 4, "afinidad": 2], notes: note)
        XCTAssertEqual(FakeRegistry.bodies.count, 2)
        for body in FakeRegistry.bodies {
            let sent = try JSON.parse(body)
            XCTAssertFalse(sent.text.contains(note))
            XCTAssertEqual(sent["data"]?["op"]?.string, "rate")
            XCTAssertNil(sent["data"]?["notes"], "not even empty: the registry refuses the field")
        }
        XCTAssertEqual(try b.get(subject)?["notes"]?.string, note, "it stays in my record")
    }
}
