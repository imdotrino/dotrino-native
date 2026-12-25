import Foundation

/// THE PEER BOOK of the profile (`vault/peerStore.js` + the peer handlers of `vault/core.js`):
/// contacts, their profile cards, my ratings and the endorsements others sent. The SAME record
/// the identity keeps (`peers:peers.<pid>.v1`), so every app of the phone sees the same address
/// book. Same piece as `PeerBook.kt`. Every change reads the record again, applies itself and
/// writes it back, one at a time: another app may have written in between.
public final class PeerBook: @unchecked Sendable {
    public protocol Storage: AnyObject {
        func load() throws -> String?
        func save(_ text: String) throws
    }

    public final class MemoryStorage: Storage {
        public var text: String?
        public init(_ text: String? = nil) { self.text = text }
        public func load() throws -> String? { text }
        public func save(_ text: String) throws { self.text = text }
    }

    /// The phone's identity store (shared by the team's apps through the App Group).
    public final class PhoneStorage: Storage {
        private let key: String
        public init(profile: Profile) { key = "peers:" + PeerBook.key(profile.pid) }
        public func load() throws -> String? { try IdentityStore.shared.fresh()[key] }
        public func save(_ text: String) throws { try IdentityStore.shared.set(key, text) }
    }

    /// Why a card was (not) adopted: `first-time`, `higher-seq`, `same` | `invalid-signature`, `other-profile`, `lower-seq`, `master-changed`.
    public struct CardAdoption: Equatable, Sendable {
        public let adopted: Bool
        public let reason: String
        public let devices: Int
    }

    /// `peersKey()` of the identity: namespaced by profile.
    public static func key(_ pid: String?) -> String { pid.map { "peers.\($0).v1" } ?? "peers.v1" }
    private static let contactFields: Set<String> = ["nickname", "encryptionPubkey", "lastToken", "contactNotes"]
    private static let maxEndorsements = 50

    private let storage: Storage
    private let profile: Profile
    private let lock = NSLock()

    public init(storage: Storage, profile: Profile) { self.storage = storage; self.profile = profile }

    private static func isPub(_ s: String?) -> Bool {
        guard let s, let j = try? JSON.parse(s) else { return false }
        return j["kty"]?.string == "EC" && j["x"] != nil && j["y"] != nil
    }

    /// A card signed by the profile's OWN key. Only that proves the `profileId` belongs to whoever
    /// signed it: anyone can write somebody else's `profileId` in a card signed with their key.
    public static func ownCard(_ card: JSON?) -> Bool {
        guard let card else { return false }
        return Delegation.samePubkey(card["sealedBy"]?.string, card["profileId"]?.string)
    }

    /// `verifyProfileCard`: well formed and signed by whom it says (`sealedBy`).
    public static func verifyCard(_ card: JSON?) -> Bool {
        guard let card, var o = card.object, card["v"]?.int == 1,
              isPub(card["profileId"]?.string), let sealedBy = card["sealedBy"]?.string, isPub(sealedBy),
              card["seq"]?.int != nil, card["keys"]?.array != nil, let sig = card["sig"]?.string else { return false }
        o["sig"] = nil
        return Crypto.verify(publickey: sealedBy, data: .object(o), signature: sig)
    }

    /// The book, with no note left inside an envelope (`PrivateNotes`). If there was one (kept by an
    /// older version, or by another app of the phone not updated yet) the clean book is written back.
    private func read() throws -> [String: JSON] {
        guard let text = try storage.load(), let o = try JSON.parse(text).object else { return [:] }
        var peers: [String: JSON] = [:]
        var cleaned = false
        for (k, v) in o {
            guard let rec = v.object else { continue }
            if let clean = PrivateNotes.takingNotesOut(rec) {
                peers[k] = .object(clean)
                cleaned = true
            } else {
                peers[k] = v
            }
        }
        if cleaned { try write(peers) }
        return peers
    }

    private func write(_ peers: [String: JSON]) throws { try storage.save(JSON.object(peers).text) }

    /// Something in the book changed HERE (a contact added, removed, renamed…): the app backs it
    /// up right away (`PeerBookBackup`). Not called for what came FROM the vault (`mergeFrom`).
    public var onChange: (() -> Void)?

    private func change<T>(notify: Bool = true, _ f: (inout [String: JSON]) throws -> T) throws -> T {
        lock.lock()
        var peers: [String: JSON]
        let r: T
        do { peers = try read(); r = try f(&peers); try write(peers) } catch { lock.unlock(); throw error }
        lock.unlock()
        if notify { onChange?() }
        return r
    }

    /// `upsertPeer`: merge `patch` into the record and stamp `lastSeen`.
    @discardableResult
    private func upsert(_ peers: inout [String: JSON], _ publickey: String, _ patch: [String: JSON]) -> JSON {
        let now = nowMs()
        var rec = peers[publickey]?.object ?? ["publickey": .string(publickey), "firstSeen": .int(now)]
        for (k, v) in patch { rec[k] = v }
        rec["publickey"] = .string(publickey); rec["lastSeen"] = .int(now)
        peers[publickey] = .object(rec)
        return .object(rec)
    }

    /// `listPeers`: every record, most recently seen first.
    public func list() throws -> [JSON] {
        try lock.withLock { try read() }.values.sorted { ($0["lastSeen"]?.int ?? 0) > ($1["lastSeen"]?.int ?? 0) }
    }

    public func contacts() throws -> [JSON] { try list().filter { $0["isContact"]?.bool == true } }

    public func get(_ publickey: String) throws -> JSON? { try lock.withLock { try read() }[publickey] }

    @discardableResult
    public func addContact(_ publickey: String, nickname: String? = nil, encryptionPubkey: String? = nil, lastToken: String? = nil, notes: String? = nil) throws -> JSON {
        precondition(!publickey.isEmpty, "publickey required")
        var patch: [String: JSON] = ["isContact": true]
        if let nickname { patch["nickname"] = .string(String(nickname.prefix(40))) }
        if let encryptionPubkey, !encryptionPubkey.isEmpty { patch["encryptionPubkey"] = .string(encryptionPubkey) }
        if let lastToken, !lastToken.isEmpty { patch["lastToken"] = .string(lastToken) }
        if let notes { patch["contactNotes"] = .string(String(notes.prefix(300))) }
        return try change { upsert(&$0, publickey, patch) }
    }

    /// `updateContact`: only nickname, encryptionPubkey, lastToken and contactNotes.
    @discardableResult
    public func updateContact(_ publickey: String, _ patch: [String: String?]) throws -> JSON? {
        var allowed: [String: JSON] = [:]
        for (k, v) in patch where Self.contactFields.contains(k) { allowed[k] = v.map { .string($0) } ?? .null }
        guard !allowed.isEmpty else { return nil }
        return try change { upsert(&$0, publickey, allowed) }
    }

    /// `setBlocked` (@dotrino/identity ≥ 0.108): BLOCK someone — a PRIVATE flag, apart from the
    /// rating, never signed nor published. It travels with the book to the vault and the other
    /// devices; a CHANGE with a date, and unblocking leaves `false` so it travels too.
    @discardableResult
    public func setBlocked(_ publickey: String, _ blocked: Bool) throws -> JSON {
        try change { upsert(&$0, publickey, ["blocked": .bool(blocked), "changedAt": .int(nowMs())]) }
    }

    /// I blocked them (the record says `blocked: true`).
    public func isBlocked(_ publickey: String) throws -> Bool { try get(publickey)?["blocked"]?.bool == true }

    @discardableResult
    /// `removeContact`: the record stays; it just stops being a contact. It is a CHANGE with a
    /// date (`changedAt`), so it does not come back from another device (`PeerBookBackup`).
    public func removeContact(_ publickey: String) throws -> JSON? {
        try change { peers in
            guard var rec = peers[publickey]?.object else { return nil }
            rec["isContact"] = nil
            rec["changedAt"] = .int(nowMs())
            peers[publickey] = .object(rec)
            return .object(rec)
        }
    }

    /// Every record, by key (for `PeerBookBackup`): what goes up to the vault goes signed again.
    public func all() throws -> [String: JSON] {
        try signPendingRatings()
        return try lock.withLock { try read() }
    }

    /// Records from another device of the profile (the vault), MERGED like the identity does:
    /// the record changed LATER wins, also for being a contact; first/last seen and the change
    /// date keep the widest; a missing card is taken; endorsements are verified one by one. Between
    /// two private notes the last one WRITTEN stays, and an envelope that brings one is signed again
    /// without it (`PrivateNotes`). Same as `PeerBook.mergeFrom` in Kotlin. Returns how many changed here.
    public func mergeFrom(_ records: [JSON]) throws -> Int {
        var n = 0
        var endorsements: [(String, [JSON])] = []
        try change(notify: false) { peers in
            for b in records {
                guard let bo = b.object, let pk = bo["publickey"]?.string else { continue }
                let incoming = bo["endorsements"]?.array ?? []
                if !incoming.isEmpty { endorsements.append((pk, incoming)) }
                var rest = bo; rest["endorsements"] = nil
                let base = PrivateNotes.takeNotesOut(rest)
                guard let a = peers[pk]?.object else { peers[pk] = .object(base); n += 1; continue }
                var m = a
                let bNewer = PeerBookBackup.stampOf(b) > PeerBookBackup.stampOf(.object(a))
                for (k, v) in PrivateNotes.newerNote(a, base, bIsNewer: bNewer) { m[k] = v }
                if bNewer { for k in ["nickname", "contactNotes", "encryptionPubkey", "rating", "blocked"] { if let v = bo[k] { m[k] = v } } }
                let newer = bNewer ? bo : a
                if newer["isContact"]?.bool == true { m["isContact"] = true } else { m["isContact"] = nil }
                if let f = [a["firstSeen"]?.int, bo["firstSeen"]?.int].compactMap({ $0 }).min() { m["firstSeen"] = .int(f) }
                m["lastSeen"] = .int(max(a["lastSeen"]?.int ?? 0, bo["lastSeen"]?.int ?? 0))
                let changedAt = max(a["changedAt"]?.int ?? 0, bo["changedAt"]?.int ?? 0)
                if changedAt > 0 { m["changedAt"] = .int(changedAt) }
                if m["card"] == nil, let c = bo["card"], c.object != nil { m["card"] = c }
                if let mine = bo["myRating"], mine.object != nil, (a["myRating"]?["issuedAt"]?.int ?? -1) < (mine["issuedAt"]?.int ?? 0) {
                    // Without signature it is from a device of mine that could not sign it again yet: this one will.
                    // The signature is checked with the note in (it covers it); only then the note is taken out.
                    if (mine["signature"]?.string ?? "").isEmpty || Self.signatureHolds(mine) {
                        m["myRating"] = PrivateNotes.hasNote(mine) ? PrivateNotes.withoutNote(mine) : mine
                    }
                }
                if JSON.object(m) != JSON.object(a) { peers[pk] = .object(m); n += 1 }
            }
        }
        // Others' ratings: each one verified against its signer, never taken on trust.
        for (pk, list) in endorsements { _ = try mergeEndorsements(pk, list) }
        try signPendingRatings()
        return n
    }

    /// `adoptPeerCard`: first time accepted; afterwards only if it does not go back and the
    /// same master signed it. A changed master is SAID, never accepted quietly.
    @discardableResult
    public func adoptPeerCard(_ card: JSON) throws -> CardAdoption {
        try change { peers in
            guard let profileId = card["profileId"]?.string else { return CardAdoption(adopted: false, reason: "invalid-signature", devices: 0) }
            let current = peers[profileId]?["card"]?.objectValue
            let devices = current?["keys"]?.array?.count ?? 0
            let seq = card["seq"]?.int ?? 0, curSeq = current?["seq"]?.int ?? 0
            let reason: String
            if !Self.verifyCard(card) { reason = "invalid-signature" }
            else if let current, current["profileId"]?.string != profileId { reason = "other-profile" }
            else if current == nil { reason = "first-time" }
            else if seq < curSeq { reason = "lower-seq" }
            else if card["sealedBy"]?.string != current?["sealedBy"]?.string { reason = "master-changed" }
            else if seq > curSeq { reason = "higher-seq" }
            else { reason = "same" }
            if ["invalid-signature", "other-profile", "lower-seq", "master-changed"].contains(reason) {
                return CardAdoption(adopted: false, reason: reason, devices: devices)
            }
            upsert(&peers, profileId, ["card": card, "profileId": .string(profileId)])
            return CardAdoption(adopted: true, reason: reason, devices: card["keys"]?.array?.count ?? 0)
        }
    }

    /// The card of a contact: under its record, under its `profileId`, or the card that lists
    /// this key among its devices.
    /// The card of a person kept by their ACCOUNT (`publickey` is their `profileId`), and only if
    /// that profile's own key signed it (`ownCard`).
    ///
    /// It used to also take ANY card that listed this key among its devices, and that was a hole:
    /// anyone can sign a card of THEIR profile that lists somebody else's key, and with it pass for
    /// that contact. A contact kept by one device's key has no card until it moves to its account
    /// (`accountFromCard`).
    public func cardOf(_ publickey: String) throws -> JSON? {
        let peers = try lock.withLock { try read() }
        var card: JSON? = nil
        if let c = peers[publickey]?["card"], c.object != nil { card = c }
        else { card = peers.values.compactMap { $0["card"] }.first { $0.object != nil && Delegation.samePubkey($0["profileId"]?.string, publickey) } }
        guard let card, Self.ownCard(card), Delegation.samePubkey(card["profileId"]?.string, publickey) else { return nil }
        return card
    }

    /// The account of the device that delivered `card`. It takes both ends: the profile signed the
    /// card (`ownCard`) AND the device that brought it is in it. A profile listing a key proves
    /// nothing (it can list somebody else's); that device bringing it does. It reads the card KEPT
    /// here (`adoptPeerCard` already decided whether to take the one that arrived).
    public func accountFromCard(_ card: JSON?, device: String) throws -> String? {
        guard Self.ownCard(card), let pid = card?["profileId"]?.string, let kept = try cardOf(pid) else { return nil }
        let listed = (kept["keys"]?.array ?? []).contains { Delegation.samePubkey($0["pub"]?.string, device) }
        return listed ? kept["profileId"]?.string : nil
    }

    /// The devices of a person's account, with their encryption keys (empty without a card).
    public func devicesOf(_ publickey: String) throws -> [(pub: String, encPub: String)] {
        (try cardOf(publickey)?["keys"]?.array ?? []).compactMap { k in
            guard let pub = k["pub"]?.string, let enc = k["encPub"]?.string else { return nil }
            return (pub, enc)
        }
    }

    /// Every encryption key I know for a person: the saved one plus all of their card.
    public func encPubsOf(_ publickey: String) throws -> [String] {
        var out: [String] = []
        if let k = try get(publickey)?["encryptionPubkey"]?.string { out.append(k) }
        for k in try cardOf(publickey)?["keys"]?.array ?? [] { if let e = k["encPub"]?.string { out.append(e) } }
        var seen = Set<String>()
        return out.filter { seen.insert($0).inserted }
    }

    // MARK: ratings (web of trust)

    private static func number(_ d: Double) -> JSON { d.rounded() == d ? .int(Int64(d)) : .double(d) }

    /// `setRating`: my rating of someone, 0–5, SIGNED by the profile so others can verify it. The
    /// private note stays in my record and is NOT in what is signed (`PrivateNotes`):
    ///   · a 0 with a note and no rating before is ONLY a note: no 0 is signed. A 0 without note, or
    ///     over a rating that was there, is a real 0. To say it plainly: `setPeerNotes`;
    ///   · an empty note does NOT erase the one there is. To erase it: `setPeerNotes(publickey, "")`.
    @discardableResult
    public func setRating(_ publickey: String, _ rating: Double, notes: String = "") throws -> JSON {
        let note = PrivateNotes.clip(notes)
        var noteOnly = rating.isNaN
        if rating <= 0, !note.isEmpty {
            let before = try get(publickey)?["myRating"]
            noteOnly = before == nil
        }
        var rated: [String: JSON] = [:]
        if !noteOnly {
            let r = Self.number(min(5, max(0, rating)))
            rated["myRating"] = try signedRating(publickey, r, issuedAt: nowMs())
            rated["rating"] = r
        }
        return try change { peers in
            var patch = rated
            // Dated only if it changes: an app giving back the note it read before does not make it new.
            if !note.isEmpty, note != peers[publickey]?["notes"]?.string {
                patch["notes"] = .string(note)
                patch["notesAt"] = .int(nowMs())
            }
            return upsert(&peers, publickey, patch)
        }
    }

    /// `setPeerNotes`: MY PRIVATE NOTE about someone (`""` erases it). It does not rate and is not
    /// signed: it travels only with my contacts, to my vault and my devices. It is read in `notes`
    /// of the record (`get`).
    @discardableResult
    public func setPeerNotes(_ publickey: String, _ notes: String) throws -> JSON {
        precondition(!publickey.isEmpty, "publickey required")
        let now = JSON.int(nowMs())
        let patch: [String: JSON] = ["notes": .string(PrivateNotes.clip(notes)), "notesAt": now, "changedAt": now]
        return try change { upsert(&$0, publickey, patch) }
    }

    /// `getRatingsForSubject`: WHAT IS ANSWERED TO SOMEBODY ELSE who asks about `subject`. Apps send
    /// it as is, so only what is signed and without note comes out. Mine, with my note: `get`.
    public func ratingsFor(_ subject: String) throws -> (mine: JSON?, endorsements: [JSON]) {
        signPendingOrWarn(subject)
        let r = try get(subject)
        let endorsements: [JSON] = (r?["endorsements"]?.array ?? []).compactMap { PrivateNotes.shareable($0) }
        return (PrivateNotes.shareable(r?["myRating"]), endorsements)
    }

    /// My envelope about `subject`, signed. The note is always empty in it.
    private func signedRating(_ subject: String, _ rating: JSON, issuedAt: Int64) throws -> JSON {
        var envelope: [String: JSON] = ["subject": .string(subject), "rating": rating, "notes": .string(""),
                                        "ratedBy": .string(profile.publickey), "issuedAt": .int(issuedAt)]
        let signature = try profile.signData(.object(envelope))
        envelope["signature"] = .string(signature)
        return .object(envelope)
    }

    /// Does the signature of a rating hold? It covers the note it came with.
    private static func signatureHolds(_ env: JSON) -> Bool {
        guard let ratedBy = env["ratedBy"]?.string, let signature = env["signature"]?.string else { return false }
        let body: [String: JSON] = ["subject": env["subject"] ?? .null, "rating": env["rating"] ?? .null,
                                    "notes": .string(env["notes"]?.string ?? ""),
                                    "ratedBy": .string(ratedBy), "issuedAt": env["issuedAt"] ?? .null]
        return Crypto.verify(publickey: ratedBy, data: .object(body), signature: signature)
    }

    /// My rating whose note was taken out, so it has no signature: it waits to be signed again.
    private static func pendingRating(_ rec: JSON?) -> (envelope: JSON, rating: JSON)? {
        guard let env = rec?["myRating"], env.object != nil, (env["signature"]?.string ?? "").isEmpty,
              let rating = env["rating"] else { return nil }
        switch rating {
        case .int, .double: return (envelope: env, rating: rating)
        default: return nil
        }
    }

    /// `signPendingRating`: SIGNS AGAIN WITHOUT NOTE the rating that had one. Its date is the original
    /// PLUS ONE MILLISECOND, not now: it replaces the one with the note (on my devices and at whoever
    /// has it, who keep the newest) and does not beat a later rating made on another device. The same
    /// for the record. A device that may not sign for the profile leaves it waiting: nobody gets it.
    private func signPendingRating(_ publickey: String) throws {
        guard profile.canSign else { return }
        let before = try get(publickey)
        guard let pending = Self.pendingRating(before) else { return }
        let signed = try signedRating(publickey, pending.rating, issuedAt: (pending.envelope["issuedAt"]?.int ?? 0) + 1)
        try lock.withLock {
            // The record may have changed while signing.
            var peers = try read()
            guard var rec = peers[publickey]?.object, rec["myRating"] == pending.envelope else { return }
            rec["changedAt"] = .int(PeerBookBackup.stampOf(.object(rec)) + 1)
            rec["myRating"] = signed
            peers[publickey] = .object(rec)
            try write(peers)
        }
    }

    /// One that cannot be signed now stays unsigned, so nobody gets it, and it is tried again the next time.
    private func signPendingOrWarn(_ publickey: String) {
        do { try signPendingRating(publickey) } catch { print("peers: could not sign a rating again without its note: \(error)") }
    }

    /// All the ones waiting: before going up to the vault and after bringing records from another device.
    private func signPendingRatings() throws {
        guard profile.canSign else { return }
        let peers = try lock.withLock { try read() }
        for (pk, rec) in peers where Self.pendingRating(rec) != nil { signPendingOrWarn(pk) }
    }

    /// `mergeEndorsements`: ratings of `subject` that others signed. Each one is VERIFIED; the
    /// newest per signer stays; mine and malformed ones are dropped. Once verified, somebody else's
    /// private note is not kept, nor anything the signature does not cover.
    @discardableResult
    public func mergeEndorsements(_ subject: String, _ endorsements: [JSON]) throws -> Int {
        try change { peers in
            var existing = peers[subject]?.object ?? ["publickey": .string(subject), "firstSeen": .int(nowMs())]
            var byRater: [String: JSON] = [:]
            var order: [String] = []
            for e in existing["endorsements"]?.array ?? [] { if let rb = e["ratedBy"]?.string { if byRater[rb] == nil { order.append(rb) }; byRater[rb] = e } }
            var merged = 0
            for env in endorsements {
                guard env["subject"]?.string == subject, let ratedBy = env["ratedBy"]?.string, !ratedBy.isEmpty,
                      ratedBy != profile.publickey, let rating = env["rating"] else { continue }
                let value: Double
                switch rating { case .int(let n): value = Double(n); case .double(let d): value = d; default: continue }
                guard value >= 0, value <= 5 else { continue }
                let issuedAt = env["issuedAt"]?.int ?? 0
                if let prev = byRater[ratedBy], (prev["issuedAt"]?.int ?? 0) >= issuedAt { continue }
                guard Self.signatureHolds(env) else { continue }
                if byRater[ratedBy] == nil { order.append(ratedBy) }
                byRater[ratedBy] = PrivateNotes.withoutNote(env)
                merged += 1
            }
            let all = order.compactMap { byRater[$0] }.sorted { ($0["issuedAt"]?.int ?? 0) > ($1["issuedAt"]?.int ?? 0) }.prefix(Self.maxEndorsements)
            existing["publickey"] = .string(subject)
            existing["endorsements"] = .array(Array(all))
            existing["lastSeen"] = .int(nowMs())
            peers[subject] = .object(existing)
            return merged
        }
    }

    /// `recordQuery`: someone asked me about `subject`; how often they ask about people I know.
    public func recordQuery(asker: String, subject: String?) throws {
        guard asker != profile.publickey else { return }
        try change { peers in
            var rec = peers[asker]?.object ?? ["publickey": .string(asker), "firstSeen": .int(nowMs())]
            var made = rec["queryStats"]?["queriesMade"]?.int ?? 0
            var known = rec["queryStats"]?["queriesKnown"]?.int ?? 0
            made += 1
            if let subject, let s = peers[subject], s["myRating"]?.object != nil || !(s["endorsements"]?.array ?? []).isEmpty { known += 1 }
            rec["queryStats"] = ["queriesMade": .int(made), "queriesKnown": .int(known)]
            if rec["lastSeen"] == nil { rec["lastSeen"] = .int(nowMs()) }
            peers[asker] = .object(rec)
        }
    }
}
