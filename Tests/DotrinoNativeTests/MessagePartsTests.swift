import XCTest
@testable import DotrinoNative

/// Big messages in parts, as `@dotrino/proxy-client` (`src/parts.js`) cuts them: the vector
/// (`vectors.json` → `parts`) is made by the JS pilar itself.
final class MessagePartsTests: XCTestCase {
    private var v: JSON!
    private var bin: [BinPack.Packed] = []
    private var text: [JSON] = []

    override func setUpWithError() throws {
        let url = try XCTUnwrap(Bundle.module.url(forResource: "vectors", withExtension: "json"))
        v = try XCTUnwrap(try JSON.parse(Data(contentsOf: url))["parts"])
        bin = try XCTUnwrap(v["bin"]?.array).map { try BinPack.unpack(XCTUnwrap(Data(base64Encoded: XCTUnwrap($0.string)))) }
        text = try XCTUnwrap(v["text"]?.array)
    }

    func testBytesRejoinInAnyOrder() throws {
        let parts = MessageParts()
        for i in [2, 0, 3] { XCTAssertNil(try parts.add(sender: "A", packed: bin[i])) }
        let whole = try XCTUnwrap(try parts.add(sender: "A", packed: bin[1]))
        XCTAssertEqual(whole["type"]?.string, "DM")
        XCTAssertEqual(whole["text"]?.string, "hola")
        XCTAssertEqual(whole["file"]?["name"]?.string, "a.mp4")
        XCTAssertEqual(whole["file"]?["data"]?.string, v["binData"]?.string)
    }

    func testTextRejoins() throws {
        let parts = MessageParts()
        var whole: JSON?
        for p in text { whole = try parts.add(sender: "A", json: p) }
        XCTAssertEqual(whole?.text, v["textMsg"]?.text)
    }

    func testPartsAreGroupedByWhoSealedThem() throws {
        let parts = MessageParts()
        for i in 0..<(bin.count - 1) { _ = try parts.add(sender: "A", packed: bin[i]) }
        // The last part sealed by somebody else does not complete A's message.
        XCTAssertNil(try parts.add(sender: "B", packed: bin[bin.count - 1]))
        XCTAssertEqual(try parts.add(sender: "A", packed: bin[bin.count - 1])?["type"]?.string, "DM")
    }

    func testARepeatedPartCountsOnce() throws {
        let parts = MessageParts()
        XCTAssertNil(try parts.add(sender: "A", packed: bin[0]))
        XCTAssertNil(try parts.add(sender: "A", packed: bin[0]))
        XCTAssertNil(try parts.add(sender: "A", packed: bin[1]))
        XCTAssertNil(try parts.add(sender: "A", packed: bin[2]))
    }

    func testAMalformedPartIsSaid() throws {
        let bad = try JSON.parse(#"{"__dotrino_part":{"id":"x","i":3,"n":2},"d":"a"}"#)
        XCTAssertThrowsError(try MessageParts().add(sender: "A", json: bad)) { e in
            XCTAssertEqual((e as? MessageParts.PartError)?.code, "bad-part")
        }
    }

    func testWhatStopsGettingPartsExpiresAndIsSaid() throws {
        var t = Date(timeIntervalSince1970: 0)
        let parts = MessageParts(now: { t })
        var expired: [Int] = []
        parts.onExpire = { _, _, missing in expired.append(missing) }
        _ = try parts.add(sender: "A", packed: bin[0])
        t = t.addingTimeInterval(MessageParts.idle + 1)
        _ = try parts.add(sender: "A", json: text[0])
        XCTAssertEqual(expired, [3])
        // What was dropped does not complete with the rest.
        for i in 1..<bin.count { XCTAssertNil(try parts.add(sender: "A", packed: bin[i])) }
    }
}
