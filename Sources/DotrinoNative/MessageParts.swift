import Foundation

/// A big message, rejoined (`parts.js` of `@dotrino/proxy-client` ≥ 0.33). Same piece as
/// `MessageParts.kt`. What does not fit a road (the proxy's 1 MB frame, the direct channel's
/// 64 KiB) leaves in parts, each one SEALED on its own: `{ "__dotrino_part": { id, i, n }, d }`,
/// where `d` is a slice of the whole message's JSON (text) or of its package (bytes). Parts are
/// grouped by the key that sealed them, so nobody else can slip a part into somebody's message.
///
/// A bad part throws with `code` (`bad-part`, `parts-too-big`): it cannot vanish quietly, because
/// the whole message is lost with it.
public final class MessageParts: @unchecked Sendable {
    public static let tag = "__dotrino_part"
    static let maxPending = 512 * 1024 * 1024
    static let maxParts = 1 << 20
    /// Without a new part this long, the missing ones are asked for; `maxAsks` times, then it is lost.
    public static let idle: TimeInterval = 30
    public static let maxAsks = 3
    /// Asked at once: the rest, in the next ask.
    static let maxMiss = 1024
    /// «These parts are missing» (`PARTS_ASK_TAG` of `parts.js`): `{ __dotrino_parts_ask: { id, miss } }`, sealed.
    public static let askTag = "__dotrino_parts_ask"

    public struct PartError: Error, CustomStringConvertible {
        public let description: String
        public let code: String
    }

    private struct Pending {
        var n: Int
        var bin: Bool
        var got: [Data?]
        var count = 0
        var size = 0
        var touched: Date
        /// Asks in a row with no new part.
        var asks = 0
    }

    private let lock = NSLock()
    private var open: [String: Pending] = [:]
    private var pending = 0
    private let now: () -> Date
    /// A message that got no new part after `maxAsks` asks: dropped, and said.
    public var onExpire: (_ sender: String, _ id: String, _ parts: Int, _ missing: Int) -> Void = { _, _, _, _ in }
    /// PARTS STOPPED COMING (owner, 2026-12-18: «se debe comprobar la integridad, si dejo de bajar debe
    /// volver a solicitar»): ask `sender` for `miss` (`askTag`). `asks`: 1 to `maxAsks`.
    public var onAsk: (_ sender: String, _ id: String, _ miss: [Int], _ parts: Int, _ got: Int, _ asks: Int) -> Void = { _, _, _, _, _, _ in }

    public static func isAsk(_ p: JSON) -> Bool { p[askTag]?.object != nil }
    public static func ask(id: String, miss: [Int]) -> JSON { [askTag: ["id": .string(id), "miss": .array(miss.map { .int(Int64($0)) })]] }
    /// A valid ask: its id and the parts (no repeats), or nil.
    public static func readAsk(_ p: JSON) -> (id: String, miss: [Int])? {
        guard let a = p[askTag], let id = a["id"]?.string, id.count <= 64, let arr = a["miss"]?.array,
              !arr.isEmpty, arr.count <= maxMiss else { return nil }
        var out: [Int] = []
        for e in arr {
            guard let i = e.int.map(Int.init), i >= 0, i < maxParts else { return nil }
            if !out.contains(i) { out.append(i) }
        }
        return (id, out)
    }

    /// How many parts of a message being rejoined are in (to show «receiving…»); nil if none is open with that id.
    public func progress(sender: String, id: String) -> (got: Int, of: Int)? {
        lock.withLock { open["\(sender)|\(id)"].map { ($0.count, $0.n) } }
    }

    /// The id and count of a part (from its head), or nil if it has none.
    public static func head(of p: JSON) -> (id: String, n: Int)? {
        guard let h = p[tag], let id = h["id"]?.string, let n = h["n"]?.int.map(Int.init) else { return nil }
        return (id, n)
    }

    public init(now: @escaping () -> Date = Date.init) { self.now = now }

    public static func isPart(_ p: JSON) -> Bool { p[tag]?.object != nil }

    /// A part of a message of BYTES (its package, opened): returns the whole message, resolved
    /// (bytes as base64, `BinPack.Packed.resolved`), once the last part is in; nil until then.
    public func add(sender: String, packed p: BinPack.Packed) throws -> JSON? {
        guard let d = p.bytes(of: p.json["d"]) else { throw PartError(description: "malformed message part", code: "bad-part") }
        guard let whole = try add(sender: sender, head: p.json[Self.tag], piece: d, bin: true) else { return nil }
        do { return try BinPack.unpack(whole).resolved() }
        catch { throw PartError(description: "a message in parts did not join into a message", code: "bad-part") }
    }

    /// A part of a message of TEXT (a JSON slice in `d`).
    public func add(sender: String, json p: JSON) throws -> JSON? {
        guard let d = p["d"]?.string else { throw PartError(description: "malformed message part", code: "bad-part") }
        guard let whole = try add(sender: sender, head: p[Self.tag], piece: Data(d.utf8), bin: false) else { return nil }
        guard let s = String(data: whole, encoding: .utf8), let o = try? JSON.parse(s) else {
            throw PartError(description: "a message in parts did not join into a message", code: "bad-part")
        }
        return o
    }

    private func add(sender: String, head: JSON?, piece: Data, bin: Bool) throws -> Data? {
        guard let id = head?["id"]?.string, id.count <= 64, let n = head?["n"]?.int.map(Int.init), let i = head?["i"]?.int.map(Int.init),
              n >= 2, n <= Self.maxParts, i >= 0, i < n else {
            throw PartError(description: "malformed message part", code: "bad-part")
        }
        tick()
        return try lock.withLock {
            let key = "\(sender)|\(id)"
            var a = open[key] ?? Pending(n: n, bin: bin, got: Array(repeating: nil, count: n), touched: now())
            guard a.n == n, a.bin == bin else {
                drop(key)
                throw PartError(description: "message parts disagree on their count or kind", code: "bad-part")
            }
            if a.got[i] == nil {
                guard pending + piece.count <= Self.maxPending else {
                    drop(key)
                    throw PartError(description: "too much of a message in parts is pending", code: "parts-too-big")
                }
                a.got[i] = piece
                a.count += 1
                a.asks = 0
                a.size += piece.count
                pending += piece.count
            }
            a.touched = now()
            open[key] = a
            guard a.count == a.n else { return nil }
            drop(key)
            return a.got.reduce(into: Data()) { $0.append($1!) }
        }
    }

    /// What got no part for `idle`: its missing parts are asked for (`onAsk`); after `maxAsks` asks
    /// with no new one, dropped and said (`onExpire`). The session calls it every few seconds (and
    /// each part does): a message that stopped must not wait for another part to be noticed.
    public func tick() {
        var due: [() -> Void] = []
        lock.withLock {
            let t = now()
            for (key, var a) in open where t.timeIntervalSince(a.touched) > Self.idle {
                let cut = key.lastIndex(of: "|") ?? key.endIndex
                let sender = String(key[..<cut]), id = cut < key.endIndex ? String(key[key.index(after: cut)...]) : ""
                if a.asks >= Self.maxAsks {
                    drop(key)
                    let n = a.n, missing = a.n - a.count
                    due.append { self.onExpire(sender, id, n, missing) }
                    continue
                }
                a.asks += 1
                a.touched = t
                open[key] = a
                let miss = Array((0..<a.n).filter { a.got[$0] == nil }.prefix(Self.maxMiss))
                let n = a.n, got = a.count, asks = a.asks
                due.append { self.onAsk(sender, id, miss, n, got, asks) }
            }
        }
        // Outside the lock: the callbacks send.
        due.forEach { $0() }
    }

    private func drop(_ key: String) {
        guard let a = open.removeValue(forKey: key) else { return }
        pending -= a.size
    }
}

/// What went out in parts, SEALED, to resend what is asked for (`MessageParts.askTag`): by message
/// id, its parts and the keys they were sealed to (only a holder of one of them gets them again).
/// An hour, and `maxBytes` in all (the oldest go). Same piece as `SentParts` in Kotlin.
public final class SentParts: @unchecked Sendable {
    public struct Entry { public let parts: [Data]; public let keys: [String]; let bytes: Int; let at: Date }
    public static let keep: TimeInterval = 60 * 60
    public static let maxBytes = 256 * 1024 * 1024
    private let lock = NSLock()
    private var order: [String] = []
    private var map: [String: Entry] = [:]
    private var bytes = 0
    private let now: () -> Date
    public init(now: @escaping () -> Date = Date.init) { self.now = now }

    public func keep(id: String, parts: [Data], keys: [String]) {
        let size = parts.reduce(0) { $0 + $1.count }
        guard size <= Self.maxBytes, !keys.isEmpty else { return }
        lock.withLock {
            sweep()
            if let old = map.removeValue(forKey: id) { bytes -= old.bytes; order.removeAll { $0 == id } }
            map[id] = Entry(parts: parts, keys: keys, bytes: size, at: now())
            order.append(id)
            bytes += size
            while bytes > Self.maxBytes, let first = order.first, first != id {
                order.removeFirst()
                if let e = map.removeValue(forKey: first) { bytes -= e.bytes }
            }
        }
    }

    public func get(_ id: String) -> Entry? { lock.withLock { sweep(); return map[id] } }

    private func sweep() {
        let t = now()
        while let first = order.first, let e = map[first], t.timeIntervalSince(e.at) > Self.keep {
            order.removeFirst(); map.removeValue(forKey: first); bytes -= e.bytes
        }
    }
}
