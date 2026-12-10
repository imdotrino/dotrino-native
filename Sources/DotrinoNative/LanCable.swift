import CryptoKit
import Foundation

/// THE LOCAL-NETWORK CABLE (`dotrino-proxy-client/docs/senales-locales.md`), byte for byte what
/// `src/lan/signals.js` and `src/lan/invite.js` put on UDP (golden vector `lanWire`). Pure: no
/// sockets here. Same as `LanCable.kt`.
///
/// A packet is a list of entries `tag(8) ‖ len(2) ‖ iv(12) ‖ AES-256-GCM(json)`; the tag is the
/// first 8 bytes of `HMAC(macKey, "w<window>")` with 10-minute windows, and it is also the GCM
/// additional data. Keys, one per direction: between two members of the record, ECDH of their
/// encryption keys with HKDF info `dotrino-local-{aes,tag}|<from>><to>`; for the invitation
/// channel, HKDF of the invitation `sn`, salt `dotrino-lan-invite-v1`, info `{aes,tag}|{host,guest}`.
public enum LanCable {
    public static let group = "239.255.77.68"
    public static let signalsPort: UInt16 = 47768
    public static let invitePort: UInt16 = 47769
    public static let windowMs: Int64 = 10 * 60_000
    public static let tagSize = 8
    public static let maxPacket = 60_000

    public struct Keys: Sendable { public let aes: SymmetricKey; public let mac: SymmetricKey }
    /// Both directions with a member: `send` is mine to them, `recv` theirs to me.
    public struct Pair: Sendable { public let send: Keys; public let recv: Keys }
    public struct Entry: Sendable { public let tag: Data; public let iv: Data; public let ct: Data }

    static func hkdf(_ ikm: Data, salt: Data, info: String) -> SymmetricKey {
        HKDF<SHA256>.deriveKey(inputKeyMaterial: SymmetricKey(data: ikm), salt: salt, info: Data(info.utf8), outputByteCount: 32)
    }

    /// The pair keys with a member, from the raw ECDH secret (`DeviceKeys.agree`).
    public static func pairKeys(sharedSecret: Data, myPub: String, theirPub: String) -> Pair {
        func dir(_ from: String, _ to: String) -> Keys {
            Keys(aes: hkdf(sharedSecret, salt: Data(), info: "dotrino-local-aes|\(from)>\(to)"),
                 mac: hkdf(sharedSecret, salt: Data(), info: "dotrino-local-tag|\(from)>\(to)"))
        }
        return Pair(send: dir(myPub, theirPub), recv: dir(theirPub, myPub))
    }

    /// The invitation channel keys: `host` is the vault's direction, `guest` the device's.
    public static func inviteKeys(sn: String) -> (host: Keys, guest: Keys) {
        let salt = Data("dotrino-lan-invite-v1".utf8)
        func dir(_ from: String) -> Keys {
            Keys(aes: hkdf(Data(sn.utf8), salt: salt, info: "aes|\(from)"), mac: hkdf(Data(sn.utf8), salt: salt, info: "tag|\(from)"))
        }
        return (dir("host"), dir("guest"))
    }

    public static func window(_ now: Int64 = nowMs()) -> Int64 {
        now >= 0 ? now / windowMs : (now - windowMs + 1) / windowMs
    }

    public static func tag(_ mac: SymmetricKey, window: Int64) -> Data {
        Data(HMAC<SHA256>.authenticationCode(for: Data("w\(window)".utf8), using: mac)).prefix(tagSize)
    }

    /// One sealed entry carrying [json].
    public static func seal(_ keys: Keys, _ json: String, now: Int64 = nowMs()) throws -> Data {
        let t = tag(keys.mac, window: window(now))
        let box = try AES.GCM.seal(Data(json.utf8), using: keys.aes, nonce: AES.GCM.Nonce(), authenticating: t)
        let iv = Data(box.nonce)
        let ct = box.ciphertext + box.tag
        let len = iv.count + ct.count
        return t + Data([UInt8(len >> 8), UInt8(len & 0xff)]) + iv + ct
    }

    /// The entries of a packet; what does not have the shape ends the list (someone else's noise).
    public static func unpack(_ buf: Data) -> [Entry] {
        let b = [UInt8](buf)
        var out: [Entry] = []
        var off = 0
        while off + tagSize + 2 <= b.count {
            let len = (Int(b[off + tagSize]) << 8) | Int(b[off + tagSize + 1])
            if len < 12 + 16 || off + tagSize + 2 + len > b.count { break }
            let body = off + tagSize + 2
            out.append(Entry(tag: Data(b[off..<off + tagSize]), iv: Data(b[body..<body + 12]), ct: Data(b[body + 12..<body + len])))
            off += tagSize + 2 + len
        }
        return out
    }

    /// Whether [e] carries a tag of [keys] (this window or the previous one: a clock a bit behind).
    public static func isFor(_ keys: Keys, _ e: Entry, now: Int64 = nowMs()) -> Bool {
        let w = window(now)
        return e.tag == tag(keys.mac, window: w) || e.tag == tag(keys.mac, window: w - 1)
    }

    /// The JSON text of an entry, or nil when [keys] did not seal it.
    public static func open(_ keys: Keys, _ e: Entry) -> String? {
        guard e.ct.count >= 16, let nonce = try? AES.GCM.Nonce(data: e.iv),
              let box = try? AES.GCM.SealedBox(nonce: nonce, ciphertext: e.ct.prefix(e.ct.count - 16), tag: e.ct.suffix(16)),
              let plain = try? AES.GCM.open(box, using: keys.aes, authenticating: e.tag) else { return nil }
        return String(data: plain, encoding: .utf8)
    }

    /// ANTI-REPLAY WITH A WINDOW (proxy-client 0.60.1): UDP reorders, and demanding a growing `n`
    /// dropped good packets. A number counts if it was not seen and is not too old.
    public final class Replay: @unchecked Sendable {
        private let window: Int64
        private var last: Int64 = 0
        private var seen = Set<Int64>()
        private let lock = NSLock()
        public init(window: Int64 = 4096) { self.window = window }
        public func accept(_ n: Int64) -> Bool {
            lock.lock(); defer { lock.unlock() }
            if n <= last - window || seen.contains(n) { return false }
            seen.insert(n)
            if n > last {
                last = n
                if seen.count > Int(window) { seen = seen.filter { $0 > last - window } }
            }
            return true
        }
    }
}
