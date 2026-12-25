import Foundation

/// THE PRIVATE NOTE DOES NOT TRAVEL INSIDE THE RATING: `vault/privateNotes.js` of the identity
/// (≥ 0.146.5), and `PrivateNotes.kt` is its twin. The three give the same on the same vectors
/// (`privateNotes` in `vectors.json`).
///
/// The note used to go INSIDE the signed envelope `myRating`, which apps hand over whole to whoever
/// asks (`RATING_QUERY`). The rule: **the book never keeps an envelope with a note**.
///   · MY note moves to my record (`notes`, dated `notesAt`); the envelope is left without note and
///     WITHOUT SIGNATURE (it covered the note) until `PeerBook` signs it again. Meanwhile nobody gets it.
///   · Somebody else's note is thrown away: the number still counts for me, but without a signature
///     it is not passed on.
enum PrivateNotes {
    static let max = 500

    /// Cut to `max` UTF-16 units, as JS and Kotlin count them.
    static func clip(_ s: String) -> String {
        s.utf16.count <= max ? s : String(decoding: s.utf16.prefix(max), as: UTF16.self)
    }

    /// Anything where the note goes, also what is not text: the signature takes that as empty, so it could slip through.
    static func hasNote(_ env: JSON?) -> Bool {
        guard let n = env?["notes"] else { return false }
        return n != .null && n != .string("")
    }

    /// The envelope with its own fields and no more. If it had a note, without note and without signature.
    static func withoutNote(_ env: JSON) -> JSON {
        var out: [String: JSON] = ["notes": .string("")]
        for k in ["subject", "rating", "ratedBy", "issuedAt"] { if let v = env[k] { out[k] = v } }
        if !hasNote(env), let s = env["signature"]?.string { out["signature"] = .string(s) }
        return .object(out)
    }

    /// What may be given to another person of a kept rating: signed and without note, or nothing.
    static func shareable(_ env: JSON?) -> JSON? {
        guard let env, env.object != nil, !hasNote(env), env["signature"]?.string != nil else { return Optional<JSON>.none }
        return withoutNote(env)
    }

    /// A record without notes inside its envelopes, or no value if there was nothing to take out. The
    /// note of the envelope wins over the record's if it is later: a device not updated yet can still
    /// write one, and one you changed or erased here does not come back.
    static func takingNotesOut(_ rec: [String: JSON]) -> [String: JSON]? {
        var out = rec
        var touched = false
        let issuedAt = rec["myRating"]?["issuedAt"]?.int ?? 0
        if let mine = rec["myRating"], hasNote(mine) {
            out["myRating"] = withoutNote(mine)
            touched = true
            if let note = mine["notes"]?.string, issuedAt > rec["notesAt"]?.int ?? 0 {
                out["notes"] = .string(note)
                out["notesAt"] = .int(issuedAt)
            }
        } else if rec["notes"] != nil, (rec["notesAt"]?.int ?? 0) == 0, issuedAt != 0 {
            // Before, the note only changed when rating: that is its date, also for an erased one.
            out["notesAt"] = .int(issuedAt)
            touched = true
        }
        if let list = rec["endorsements"]?.array, list.contains(where: { hasNote($0) }) {
            out["endorsements"] = .array(list.map { hasNote($0) ? withoutNote($0) : $0 })
            touched = true
        }
        return touched ? out : nil
    }

    static func takeNotesOut(_ rec: [String: JSON]) -> [String: JSON] { takingNotesOut(rec) ?? rec }

    /// Which note stays when merging two CLEAN records: the date of the NOTE decides, not the record's
    /// (that one changes by just seeing the person). `bIsNewer` decides only between undated notes.
    static func newerNote(_ a: [String: JSON], _ b: [String: JSON], bIsNewer: Bool) -> [String: JSON] {
        let at = a["notesAt"]?.int ?? 0, bt = b["notesAt"]?.int ?? 0
        let from = (bt > at || (at == 0 && bt == 0 && bIsNewer && b["notes"] != nil)) ? b : a
        var out: [String: JSON] = [:]
        for k in ["notes", "notesAt"] { if let v = from[k] { out[k] = v } }
        return out
    }
}
