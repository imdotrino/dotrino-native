import XCTest
@testable import DotrinoNative

/// Catching up with the vault's record: the port of `verifyActa`, `canAdopt` and `actaHash`
/// against a REAL chain sealed by `@dotrino/identity` (`test-vectors/gen.mjs`, block 8). Same
/// checks as `ActaSyncTest.kt`: the reasons must be the pilar's, one by one.
final class ActaSyncTests: XCTestCase {
    private func v() throws -> JSON {
        let url = try XCTUnwrap(Bundle.module.url(forResource: "vectors", withExtension: "json"))
        return try XCTUnwrap(JSON.parse(Data(contentsOf: url))["actaSync"])
    }
    private func actas() throws -> [String: JSON] { try XCTUnwrap(try v()["actas"]?.object) }

    func testTheHashIsThePilars() throws {
        let a = try actas()
        for (name, h) in try XCTUnwrap(try v()["hashes"]?.object) { XCTAssertEqual(try Acta.hash(a[name]!), h.string, name) }
    }

    func testVerifyGivesThePilarsReasons() throws {
        let a = try actas()
        for c in try XCTUnwrap(try v()["verify"]?.array) {
            let name = c["name"]!.string!
            XCTAssertEqual(Acta.verify(a[name]!), c["reason"]?.string, name)
        }
    }

    func testAdoptGivesThePilarsDecisionAndReason() throws {
        let a = try actas()
        for c in try XCTUnwrap(try v()["adopt"]?.array) {
            let cur = c["current"]?.string.flatMap { a[$0] }
            let r = Acta.canAdopt(a[c["candidate"]!.string!]!, cur)
            let what = "\(c["candidate"]!.string!) over \(c["current"]?.string ?? "nil")"
            XCTAssertEqual(r.adopt, c["adopt"]?.bool, what)
            XCTAssertEqual(r.reason, c["reason"]?.string, what)
        }
    }

    func testAChainIsAdoptedLinkByLinkAsThePilarDoes() throws {
        let a = try actas(), c = try XCTUnwrap(try v()["chain"])
        let order = (c["order"]?.array ?? []).compactMap { $0.string.flatMap { a[$0] } }
        let won = Acta.adoptChain(order, a[c["from"]!.string!]!)
        XCTAssertEqual(try won.map(Acta.hash), try Acta.hash(a[c["won"]!.string!]!))
        XCTAssertNil(Acta.adoptChain([a["g2"]!, a["g1"]!], a["g3"]!), "nothing newer than mine")
    }

    func testASiblingVaultThatJoinedLaterIsReachedByTheSealerChain() throws {
        // The sibling vault does not keep the phone's record: its answer alone does not enter
        // (what the tablet showed, 2026-12-05), and the sealer chain it carries does, as in the pilar.
        let a = try actas(), vv = try v()
        XCTAssertEqual(Acta.canAdopt(a["w5"]!, a["g2"]!).reason, vv["shortFromSibling"]?.string)
        XCTAssertNil(Acta.adoptChain([a["w5"]!], a["g2"]!))
        for c in try XCTUnwrap(vv["sealerChain"]?.array) {
            let names = c["chain"]!.array!.compactMap { $0.string }
            let r = Acta.adoptSealerChain(names.map { a[$0]! }, a[c["from"]!.string!]!)
            let what = names.joined(separator: ",")
            XCTAssertEqual(r.reason, c["reason"]?.string, what)
            XCTAssertEqual(try r.record.map(Acta.hash), try c["won"]?.string.map { try Acta.hash(a[$0]!) }, what)
        }
    }
}
