import Foundation
import CryptoKit

/// THE ACCOUNT'S CDN, the part that KEEPS (`@dotrino/proxy-client` docs/cdn-de-la-cuenta.md, 0.67.0).
///
/// The owner, 2026-12-11: «if you open two messengers, one should be the CDN of the other». A device
/// keeps what ARRIVES sealed also for another device of its account, and hands it over when that
/// device asks. What it keeps is the ENVELOPE, never opened: the `wrap` of the v2 envelope says which
/// encryption keys it is for, so it is kept only for the account's devices that can open it.
///
/// In memory, while the app lives: a phone is not an always-on device.
public enum Cdn {
    /// How long it is kept (the owner, 2026-12-11).
    public static let keepMs: Int64 = 7 * 24 * 60 * 60 * 1000
    /// At most, in memory, between all the recipients; past it, the oldest goes.
    public static let maxBytes = 32 * 1024 * 1024
    /// The biggest wire kept: handing it over it travels as base64 inside an `item`, under the proxy's 768 KB.
    public static let relayMaxBytes = 512 * 1024

    /// The key of an envelope's wrap for `encPub`: SHA-256 of the canonical JWK `{crv,kty,x,y}`, hex,
    /// the first 16 characters (`encKeyId` of `@dotrino/identity`, vault/e2e.js).
    public static func wrapKeyOf(_ encPub: String) throws -> String {
        let k = try JSON.parse(encPub)
        guard let crv = k["crv"]?.string, let kty = k["kty"]?.string, let x = k["x"]?.string, let y = k["y"]?.string else {
            throw ProxyError("cdn: not an encryption key", code: "cdn-bad-key")
        }
        let canon = try Canonical.stringify(["crv": .string(crv), "kty": .string(kty), "x": .string(x), "y": .string(y)])
        return SHA256.hash(data: Data(canon.utf8)).prefix(8).map { String(format: "%02x", $0) }.joined()
    }

    /// Which encryption keys a v2 envelope is for (its `wrap`), or nil if this cannot be told.
    public static func sealedFor(text: String) -> Set<String>? {
        wrapOf((try? JSON.parse(text))?.objectValue)
    }

    /// The same for a binary sealed envelope: its `k` is the v2 envelope of the message key.
    public static func sealedFor(bytes: Data) -> Set<String>? {
        guard let p = try? BinPack.unpack(bytes), BinPack.isBinSealed(p) else { return nil }
        return wrapOf(p.json["k"])
    }

    private static func wrapOf(_ env: JSON?) -> Set<String>? {
        guard let sealed = env?["sealed"], sealed["v"]?.int == 2, let wrap = sealed["wrap"]?.object else { return nil }
        return Set(wrap.keys)
    }

    /// The one form of a public key to index by (`kty|crv|x|y` of its JWK), like `recipientKey` of the JS client.
    public static func recipientKey(_ pubkey: String) -> String {
        guard let k = try? JSON.parse(pubkey), let x = k["x"]?.string, let y = k["y"]?.string else { return pubkey }
        return "\(k["kty"]?.string ?? "nil")|\(k["crv"]?.string ?? "nil")|\(x)|\(y)"
    }

    /// What is kept: the wire as it came (`text` or `bytes`) and who sent it.
    public struct Kept: Sendable {
        public let h: String, to: String, app: String?, ts: Int64
        public let text: String?, bytes: Data?, from: String
        var size: Int { text.map { $0.utf16.count * 2 } ?? bytes?.count ?? 0 }
    }

    /// The store, in memory. Thread-safe: every call holds its lock.
    public final class Store: @unchecked Sendable {
        private let lock = NSLock()
        private var order: [String] = []
        private var items: [String: Kept] = [:]
        private var bytes = 0
        private let keepMs: Int64, maxBytes: Int
        public init(keepMs: Int64 = Cdn.keepMs, maxBytes: Int = Cdn.maxBytes) { self.keepMs = keepMs; self.maxBytes = maxBytes }

        private static func now() -> Int64 { Int64(Date().timeIntervalSince1970 * 1000) }

        public func put(_ k: Kept) {
            lock.lock(); defer { lock.unlock() }
            let key = k.to + "|" + k.h
            guard items[key] == nil else { return }
            items[key] = k; order.append(key); bytes += k.size
            let now = Self.now()
            while let first = order.first, let it = items[first], bytes > maxBytes || now - it.ts >= keepMs {
                order.removeFirst(); items[first] = nil; bytes -= it.size
            }
        }

        /// The fingerprints kept for `to`; `app` nil: of every app.
        public func list(_ to: String, app: String?) -> [String] {
            lock.lock(); defer { lock.unlock() }
            let now = Self.now()
            return order.compactMap { items[$0] }.filter { $0.to == to && (app == nil || $0.app == app) && now - $0.ts < keepMs }.map(\.h)
        }

        public func get(_ to: String, _ h: String) -> Kept? {
            lock.lock(); defer { lock.unlock() }
            guard let it = items[to + "|" + h], Self.now() - it.ts < keepMs else { return nil }
            return it
        }

        public func drop(_ to: String, _ hashes: [String]) {
            lock.lock(); defer { lock.unlock() }
            for h in hashes {
                let key = to + "|" + h
                if let it = items.removeValue(forKey: key) { bytes -= it.size; order.removeAll { $0 == key } }
            }
        }
    }
}
