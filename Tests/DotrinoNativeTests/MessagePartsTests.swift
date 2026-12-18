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

    func testProgressSaysHowManyPartsAreIn() throws {
        let parts = MessageParts()
        let (id, n) = try XCTUnwrap(MessageParts.head(of: bin[0].json))
        XCTAssertEqual(n, bin.count)
        XCTAssertNil(parts.progress(sender: "A", id: id))
        _ = try parts.add(sender: "A", packed: bin[2]); _ = try parts.add(sender: "A", packed: bin[0])
        XCTAssertEqual(parts.progress(sender: "A", id: id)?.got, 2)
        XCTAssertEqual(parts.progress(sender: "A", id: id)?.of, n)
        XCTAssertNil(parts.progress(sender: "B", id: id), "another sender's are apart")
        for p in bin { _ = try parts.add(sender: "A", packed: p) }
        XCTAssertNil(parts.progress(sender: "A", id: id), "once whole, nothing is open")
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

    func testWhatStopsGettingPartsIsAskedForThenExpiresAndIsSaid() throws {
        var t = Date(timeIntervalSince1970: 0)
        let parts = MessageParts(now: { t })
        var expired: [Int] = []
        var asked: [([Int], Int)] = []
        parts.onExpire = { _, _, _, missing in expired.append(missing) }
        parts.onAsk = { _, _, miss, _, _, asks in asked.append((miss, asks)) }
        _ = try parts.add(sender: "A", packed: bin[0])
        // Parts stop coming: the missing ones are asked for, maxAsks times.
        for _ in 0..<MessageParts.maxAsks { t = t.addingTimeInterval(MessageParts.idle + 1); parts.tick() }
        XCTAssertEqual(asked.map { $0.0 }, [[1, 2, 3], [1, 2, 3], [1, 2, 3]])
        XCTAssertEqual(asked.map { $0.1 }, [1, 2, 3])
        XCTAssertEqual(expired, [])
        // A new part starts the count again.
        _ = try parts.add(sender: "A", packed: bin[2])
        t = t.addingTimeInterval(MessageParts.idle + 1); parts.tick()
        XCTAssertEqual(asked.last?.0, [1, 3])
        XCTAssertEqual(asked.last?.1, 1)
        for _ in 0..<MessageParts.maxAsks { t = t.addingTimeInterval(MessageParts.idle + 1); parts.tick() }
        XCTAssertEqual(expired, [2])
        // What was dropped does not complete with the rest.
        XCTAssertNil(try parts.add(sender: "A", packed: bin[1]))
    }

    func testAnAskIsReadOnlyWhenWellFormed() {
        let r = MessageParts.readAsk(MessageParts.ask(id: "m", miss: [2, 2, 0]))
        XCTAssertEqual(r?.id, "m"); XCTAssertEqual(r?.miss, [2, 0])
        XCTAssertNil(MessageParts.readAsk(MessageParts.ask(id: "m", miss: [])))
        XCTAssertNil(MessageParts.readAsk(MessageParts.ask(id: "m", miss: [-1])))
    }

    func testSentPartsAreKeptForTheirKeysAndGoAfterAnHour() {
        var t = Date(timeIntervalSince1970: 0)
        let sent = SentParts(now: { t })
        sent.keep(id: "m", parts: [Data([1]), Data([2])], keys: ["K"])
        XCTAssertEqual(sent.get("m")?.keys, ["K"])
        t = t.addingTimeInterval(SentParts.keep + 1)
        XCTAssertNil(sent.get("m"))
    }
}
