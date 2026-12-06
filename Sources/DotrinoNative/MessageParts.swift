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
    static let idle: TimeInterval = 5 * 60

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
    }

    private let lock = NSLock()
    private var open: [String: Pending] = [:]
    private var pending = 0
    private let now: () -> Date
    /// A message that stopped getting parts for `idle`: dropped, and said.
    public var onExpire: (_ sender: String, _ id: String, _ parts: Int, _ missing: Int) -> Void = { _, _, _, _ in }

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
        return try lock.withLock {
            expire()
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

    /// Drops what stopped getting parts. Checked on each part: no timer to keep alive.
    private func expire() {
        let t = now()
        for (key, a) in open where t.timeIntervalSince(a.touched) > Self.idle {
            drop(key)
            let cut = key.lastIndex(of: "|") ?? key.endIndex
            onExpire(String(key[..<cut]), cut < key.endIndex ? String(key[key.index(after: cut)...]) : "", a.n, a.n - a.count)
        }
    }

    private func drop(_ key: String) {
        guard let a = open.removeValue(forKey: key) else { return }
        pending -= a.size
    }
}
