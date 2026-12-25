import XCTest
@testable import DotrinoNative

/// The private note, case by case, against what the WEB identity answers (`privateNotes` in
/// `vectors.json`, made by `test-vectors/private-notes.mjs`). Same cases as `PrivateNotesTest.kt`.
final class PrivateNotesTests: XCTestCase {
    private func vectors() throws -> JSON {
        let url = try XCTUnwrap(Bundle.module.url(forResource: "vectors", withExtension: "json"))
        return try XCTUnwrap(try JSON.parse(Data(contentsOf: url))["privateNotes"])
    }
    private func cases(_ k: String) throws -> [JSON] {
        let list = try XCTUnwrap(try vectors()[k]?.array)
        XCTAssertFalse(list.isEmpty)
        return list
    }
    private func subject() throws -> String { try XCTUnwrap(try vectors()["subject"]?.string) }
    private func book(_ s: PeerBook.MemoryStorage = .init()) -> PeerBook { PeerBook(storage: s, profile: Profile.of(ProfileTests.SoftKeys.fresh())) }

    /// What is missing here is written as `null` in the vectors.
    private func orNull(_ v: JSON?) -> JSON { v ?? JSON.null }
    private func only(_ v: JSON?, _ keys: [String]) -> JSON {
        guard let o = v?.object else { return JSON.null }
        return .object(o.filter { keys.contains($0.key) })
    }
    private func number(_ v: JSON?) -> Double {
        switch v {
        case .int(let n)?: return Double(n)
        case .double(let d)?: return d
        default: return .nan
        }
    }

    func testTheEnvelopeIsCleanedLikeTheWeb() throws {
        for c in try cases("envelopes") {
            let env = try XCTUnwrap(c["in"])
            XCTAssertEqual(PrivateNotes.withoutNote(env), c["clean"])
            XCTAssertEqual(orNull(PrivateNotes.shareable(env)), c["shareable"])
        }
    }

    func testARecordIsCleanedLikeTheWeb() throws {
        for c in try cases("records") {
            let rec = try XCTUnwrap(c["in"]?.object), out = try XCTUnwrap(c["out"]?.object)
            XCTAssertEqual(PrivateNotes.takeNotesOut(rec), out)
            if rec == out { XCTAssertNil(PrivateNotes.takingNotesOut(rec)) }
        }
    }

    func testBetweenTwoNotesTheSameOneWins() throws {
        for c in try cases("newer") {
            let a = try XCTUnwrap(c["a"]?.object), b = try XCTUnwrap(c["b"]?.object)
            let won = PrivateNotes.newerNote(a, b, bIsNewer: try XCTUnwrap(c["bIsNewer"]?.bool))
            XCTAssertEqual(JSON.object(won), c["out"], c.text)
        }
    }

    func testRatingAndWritingNotesDoTheSame() throws {
        let subject = try self.subject()
        for c in try cases("writes") {
            let b = book()
            for op in try XCTUnwrap(c["ops"]?.array) {
                let o = try XCTUnwrap(op.array)
                if o[0].string == "rate" {
                    try b.setRating(subject, number(o[1]), notes: try XCTUnwrap(o[2].string))
                } else {
                    try b.setPeerNotes(subject, try XCTUnwrap(o[1].string))
                }
            }
            let mine = try b.ratingsFor(subject).mine
            let rec = try XCTUnwrap(try b.get(subject))
            XCTAssertEqual(orNull(rec["notes"]), c["notes"], c.text)
            XCTAssertEqual(orNull(rec["rating"]), c["rating"], c.text)
            XCTAssertEqual(only(mine, ["rating", "notes"]), c["mine"], c.text)
            if let mine { XCTAssertEqual(try book().mergeEndorsements(subject, [mine]), 1, "others accept it") }
        }
    }

    func testStoredNotesAndOtherDevicesEndTheSame() throws {
        let subject = try self.subject()
        let note = try XCTUnwrap(try vectors()["note"]?.string)
        for c in try cases("merge") {
            let name = c["name"]?.string ?? ""
            let s = PeerBook.MemoryStorage()
            if let local = c["local"], local.object != nil { s.text = JSON.object([subject: local]).text }
            let b = book(s)
            if let remote = c["remote"], remote.object != nil { _ = try b.mergeFrom([remote]) }
            let mine = try b.ratingsFor(subject).mine
            let rec = try XCTUnwrap(try b.get(subject))
            XCTAssertEqual(orNull(rec["notes"]), c["notes"], name)
            XCTAssertEqual(orNull(rec["notesAt"]), c["notesAt"], name)
            XCTAssertEqual(orNull(rec["rating"]), c["rating"], name)
            XCTAssertEqual(only(mine, ["rating", "notes", "issuedAt"]), c["mine"], name)
            let onDisk = try JSON.parse(try XCTUnwrap(s.text))[subject]?["myRating"]?.text ?? ""
            XCTAssertFalse(onDisk.contains(note), name)
            if let mine { XCTAssertEqual(try book().mergeEndorsements(subject, [mine]), 1, name) }
        }
    }

    func testOthersOpinionsAreKeptAndPassedOnTheSame() throws {
        let subject = try self.subject()
        for c in try cases("endorsements") {
            let name = c["name"]?.string ?? ""
            let b = book()
            let merged = try b.mergeEndorsements(subject, [try XCTUnwrap(c["envelope"])])
            XCTAssertEqual(Int64(merged), c["merged"]?.int, name)
            XCTAssertEqual(try b.get(subject)?["endorsements"], c["kept"], name)
            XCTAssertEqual(JSON.array(try b.ratingsFor(subject).endorsements), c["answered"], name)
        }
    }

    /// Giving back the note that was read does not make it new: it would beat one written later elsewhere.
    func testTheSameNoteKeepsItsDate() throws {
        let subject = try self.subject()
        let b = book()
        let at = try b.setPeerNotes(subject, "x")["notesAt"]
        Thread.sleep(forTimeInterval: 0.005)
        XCTAssertEqual(try b.setRating(subject, 4, notes: "x")["notesAt"], at)
        XCTAssertEqual(try b.get(subject)?["rating"], .int(4))
    }
}
