import CryptoKit
import XCTest
@testable import DotrinoNative

/// The local-network cable against packets sealed by the JS pilar (golden vector `lanWire`), and
/// two members of the record over real UDP on this machine (same as `LanCableTest.kt` and
/// `LanSignalsTest.kt`).
final class LanCableTests: XCTestCase {
    private var v: JSON!
    private var window: Int64 { v["window"]!.int! }
    private var now: Int64 { window * LanCable.windowMs + 1234 }

    override func setUpWithError() throws {
        let url = try XCTUnwrap(Bundle.module.url(forResource: "vectors", withExtension: "json"))
        v = try JSON.parse(Data(contentsOf: url))["lanWire"]
    }

    private func agree(_ priv: JSON, _ theirEncPub: String) throws -> Data {
        let k = try P256.KeyAgreement.PrivateKey(rawRepresentation: Crypto.fromB64url(priv["d"]!.string!))
        return try k.sharedSecretFromKeyAgreement(with: Crypto.agreementKey(jwk: theirEncPub)).withUnsafeBytes { Data($0) }
    }

    func testConstantsMatchThePilar() {
        XCTAssertEqual(v["group"]!.string, LanCable.group)
        XCTAssertEqual(v["sigPort"]!.int, Int64(LanCable.signalsPort))
        XCTAssertEqual(v["invitePort"]!.int, Int64(LanCable.invitePort))
        XCTAssertEqual(v["windowMs"]!.int, LanCable.windowMs)
    }

    func testMemberSignalsOpenOnTheOtherSideAndOnlyThere() throws {
        let s = v["signals"]!, a = s["a"]!, b = s["b"]!
        let atB = LanCable.pairKeys(sharedSecret: try agree(b["encPrivateJwk"]!, a["encPub"]!.string!), myPub: b["pub"]!.string!, theirPub: a["pub"]!.string!)
        XCTAssertEqual(LanCable.tag(atB.recv.mac, window: window), try Crypto.fromB64(s["tagAB"]!.string!))
        XCTAssertEqual(LanCable.tag(atB.send.mac, window: window), try Crypto.fromB64(s["tagBA"]!.string!))
        let entries = LanCable.unpack(try Crypto.fromB64(s["packetAB"]!.string!))
        XCTAssertEqual(entries.count, 2)
        for (i, e) in entries.enumerated() {
            XCTAssertTrue(LanCable.isFor(atB.recv, e, now: now))
            XCTAssertEqual(try JSON.parse(XCTUnwrap(LanCable.open(atB.recv, e))), s["bodies"]!.array![i])
            XCTAssertFalse(LanCable.isFor(atB.send, e, now: now), "a device never reads its own multicast echo")
            XCTAssertNil(LanCable.open(atB.send, e))
        }
        let atA = LanCable.pairKeys(sharedSecret: try agree(a["encPrivateJwk"]!, b["encPub"]!.string!), myPub: a["pub"]!.string!, theirPub: b["pub"]!.string!)
        let back = LanCable.unpack(try LanCable.seal(atB.send, #"{"t":"hi","n":1}"#, now: now))
        XCTAssertEqual(back.count, 1)
        XCTAssertTrue(LanCable.isFor(atA.recv, back[0], now: now))
        XCTAssertEqual(LanCable.open(atA.recv, back[0]), #"{"t":"hi","n":1}"#)
    }

    func testInvitationChannelMatchesThePilar() throws {
        let inv = v["invite"]!
        let k = LanCable.inviteKeys(sn: inv["sn"]!.string!)
        XCTAssertEqual(LanCable.tag(k.host.mac, window: window), try Crypto.fromB64(inv["tagHost"]!.string!))
        XCTAssertEqual(LanCable.tag(k.guest.mac, window: window), try Crypto.fromB64(inv["tagGuest"]!.string!))
        let e = LanCable.unpack(try Crypto.fromB64(inv["packetFromGuest"]!.string!))
        XCTAssertEqual(e.count, 1)
        XCTAssertTrue(LanCable.isFor(k.guest, e[0], now: now))
        XCTAssertEqual(try JSON.parse(XCTUnwrap(LanCable.open(k.guest, e[0]))), inv["body"]!)
        XCTAssertNil(LanCable.open(LanCable.inviteKeys(sn: "otra").guest, e[0]), "another invitation sees noise")
    }

    func testReplayWindowAcceptsReorderedButNotRepeated() {
        let r = LanCable.Replay(window: 8)
        XCTAssertTrue(r.accept(10)); XCTAssertTrue(r.accept(12)); XCTAssertTrue(r.accept(11))
        XCTAssertFalse(r.accept(11)); XCTAssertFalse(r.accept(12))
        XCTAssertTrue(r.accept(30)); XCTAssertFalse(r.accept(20), "too old")
    }

    private struct Soft: DeviceKeys {
        let enc = P256.KeyAgreement.PrivateKey()
        let name: String
        var publickey: String { #"{"kty":"EC","crv":"P-256","x":"\#(name)","y":"\#(name)"}"# }
        var encPub: String { Crypto.jwk(raw: enc.publicKey.rawRepresentation) }
        func signBytes(_ bytes: Data) throws -> String { "" }
        func agree(_ peer: P256.KeyAgreement.PublicKey) throws -> Data { try enc.sharedSecretFromKeyAgreement(with: peer).withUnsafeBytes { Data($0) } }
    }

    private func waitFor(_ secs: Double = 5, _ ok: () -> Bool) throws {
        let end = Date().addingTimeInterval(secs)
        while !ok() { if Date() > end { throw XCTSkip("timed out") }; Thread.sleep(forTimeInterval: 0.02) }
    }

    /// The acta gives the LAN members: only devices with an encryption key; with no acta, none (useLanSignals stays off).
    func testProfileGivesTheActaDevicesWithAnEncryptionKey() throws {
        let a = Soft(name: "A"), b = Soft(name: "B")
        let acta: JSON = ["members": [["pub": .string(a.publickey), "encPub": .string(a.encPub)], ["pub": .string(b.publickey), "encPub": .string(b.encPub)], ["pub": "C", "encPub": nil]]]
        XCTAssertEqual(Profile.of(a, acta: acta).lanMembers.map(\.pub), [a.publickey, b.publickey])
        XCTAssertTrue(Profile.of(a).lanMembers.isEmpty)
        XCTAssertFalse(SealedSession(urls: ["wss://127.0.0.1:1"], profile: Profile.of(a), app: "test").useLanSignals())
    }

    /// Two members over real UDP: they find each other and a big signal goes in pieces; a stranger sees no one.
    func testMembersFindEachOtherOverRealUdp() throws {
        let port = UInt16(47000 + Int.random(in: 0..<600))
        let a = Soft(name: "A"), b = Soft(name: "B"), x = Soft(name: "X")
        let record = [LanSignals.Member(pub: a.publickey, encPub: a.encPub), LanSignals.Member(pub: b.publickey, encPub: b.encPub)]
        final class Box: @unchecked Sendable { var got: [JSON] = []; var stranger: [String] = []; let lock = NSLock() }
        let box = Box()
        let la = LanSignals(myPub: a.publickey, keys: a, members: { record }, myToken: { "TOK-A" }, port: port, onSignal: { _, _, _ in })
        let lb = LanSignals(myPub: b.publickey, keys: b, members: { record }, myToken: { "TOK-B" }, port: port,
                            onSignal: { _, tok, body in XCTAssertEqual(tok, "TOK-A"); box.lock.withLock { box.got.append(body) } })
        let lx = LanSignals(myPub: x.publickey, keys: x, members: { [LanSignals.Member(pub: x.publickey, encPub: x.encPub)] + record }, myToken: { "TOK-X" }, port: port,
                            onPeer: { pub, _, _ in box.lock.withLock { box.stranger.append(pub) } }, onSignal: { _, _, _ in })
        try lx.start(); try la.start(); try lb.start()
        defer { la.stop(); lb.stop(); lx.stop() }
        let deadline = Date().addingTimeInterval(8)
        while !(la.hasToken("TOK-B") && lb.hasToken("TOK-A")) {
            XCTAssertLessThan(Date(), deadline, "they never saw each other"); if Date() > deadline { return }
            Thread.sleep(forTimeInterval: 0.05)
        }
        let sdp = "v=0 ñ " + String(repeating: "x", count: 5000)
        XCTAssertTrue(la.sendSignal("TOK-B", ["t": "__rtc", "sdp": .string(sdp)]))
        let end = Date().addingTimeInterval(5)
        while box.lock.withLock({ box.got.isEmpty }) && Date() < end { Thread.sleep(forTimeInterval: 0.02) }
        XCTAssertEqual(box.lock.withLock { box.got.first?["sdp"]?.string }, sdp)
        XCTAssertFalse(la.hasToken("TOK-X"), "a stranger is not reachable")
        XCTAssertTrue(box.lock.withLock { box.stranger.isEmpty }, "and sees no one")
    }
}
