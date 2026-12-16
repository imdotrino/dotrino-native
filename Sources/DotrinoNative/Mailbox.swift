import Foundation
import CryptoKit

/// THE PROFILE'S MAILBOX (`dotrino-proxy-client/docs/transporte-del-perfil.md` §4): the port of
/// `mailbox.js` (same as `Mailbox.kt`). For what passes one part (768 KB) when there is no direct
/// channel: the message is encrypted ONCE with a fresh AES-256-GCM key and goes to the sender's
/// bucket through a signed URL; each device gets a small sealed notice with the URL, the key and the
/// hash. The bucket deletes by itself (its expiry rule).
public enum Mailbox {
    public static let tag = "__dotrino_mailbox"
    /// The most accepted from a mailbox (as much as is accepted rejoining parts).
    public static let maxBytes: Int64 = 2 * 1024 * 1024 * 1024
    /// Up to this much plain, one object; more, objects of this size, each with its own signed URL and cipher (`MAILBOX_PART_BYTES` of mailbox.js, owner 2026-12-15).
    public static let partBytes = 64 * 1024 * 1024
    /// The most taken from a single object (notices from before 0.75.0 were one, up to 512 MB).
    static let singleMaxBytes: Int64 = 512 * 1024 * 1024 + 16
    static let maxParts = 64

    /// The nonce of part `i`: the notice's iv with its last 4 bytes plus `i` (`partNonce` of mailbox.js).
    static func partNonce(_ iv: Data, _ i: Int) throws -> AES.GCM.Nonce {
        var out = [UInt8](iv)
        let v = (UInt32(out[8]) << 24 | UInt32(out[9]) << 16 | UInt32(out[10]) << 8 | UInt32(out[11])) &+ UInt32(i)
        out[8] = UInt8(v >> 24 & 0xff); out[9] = UInt8(v >> 16 & 0xff); out[10] = UInt8(v >> 8 & 0xff); out[11] = UInt8(v & 0xff)
        return try AES.GCM.Nonce(data: Data(out))
    }
    /// `i/n` authenticated in each part: a part moved or a missing last one does not open.
    static func partAad(_ i: Int, _ n: Int) -> Data { Data("\(tag):\(i)/\(n)".utf8) }
    /// `PROXY_PART_BYTES`: one message of the proxy. What passes it goes in parts (owner, 2026-12-15).
    public static let proxyPartBytes = 768 * 1024
    /// `RELAY_MAX_BYTES`: the most that goes through the proxy LIVE, in parts (25 MB of file).
    public static let relayMaxBytes = 25 * 1024 * 1024 + 64 * 1024
    /// `QUEUE_MAX_BYTES`: the most that WAITS in the proxy's queue, in parts (8 MB of file).
    public static let queueMaxBytes = 8 * 1024 * 1024 + 64 * 1024
    /// `DIRECT_WAIT_MS`: how long something big waits for a direct channel before the mailbox.
    public static let directWait: TimeInterval = 10
    /// The download is counted in blocks of 64 KiB, not bytes (`MAILBOX_PROGRESS_BLOCK` in mailbox.js).
    public static let progressBlock: Int64 = 64 * 1024

    public struct MailboxError: Error, CustomStringConvertible {
        public let description: String
        public let code: String
        public let status: Int?
        public init(_ d: String, code: String, status: Int? = nil) { description = d; self.code = code; self.status = status }
    }

    /// Did it fail for something that can pass on its own? No network, a cut halfway, or the bucket
    /// with a 5xx/429 do: the notice is tried again (the queue's is not acknowledged). A bad notice,
    /// content that does not match, or a 4xx (the URL expired, the object is gone) do not.
    public static func transient(_ e: Error) -> Bool {
        guard let m = e as? MailboxError else { return true }
        guard m.code == "mailbox-fetch-failed" else { return false }
        guard let st = m.status else { return true }
        return st >= 500 || st == 429 || st == 408
    }

    /// Something big with no road (§5). It says the same network works.
    public static func needsDirectOrConfig(_ len: Int, bin: Bool) -> MailboxError {
        MailboxError("\(len) \(bin ? "bytes" : "chars"): the proxy carries at most 25 MB live and 8 MB waiting for a device that is offline; more than that works on the same network (direct WebRTC), over Bluetooth, or with a TURN server or a mailbox set up in your vault",
                     code: "needs-direct-or-config")
    }

    public static func isNotice(_ o: JSON?) -> Bool { o?["t"]?.string == tag }

    /// «COULD NOT DOWNLOAD IT» (`MAILBOX_NACK_TAG` of mailbox.js, owner 2026-12-15): whoever cannot
    /// download a notice tells the sender, sealed, with the message id and the instance (`rid`) the
    /// notice carried; the sender resends it by the next step. `{ t, id, rid, via, code, status? }`.
    public static let nackTag = "__dotrino_mailbox_nack"
    public static func isNack(_ o: JSON?) -> Bool { o?["t"]?.string == nackTag && o?["id"]?.string != nil }

    /// The id of the message a notice points to, or nil if it brings none (senders before proxy-client 0.71.0).
    public static func messageId(_ notice: JSON) -> String? {
        notice["id"]?.string.flatMap { !$0.isEmpty && $0.count <= 64 ? $0 : nil }
    }

    /// Encrypts `plain` (the message: a package if `kind` is `bin`, its JSON if `json`) with a fresh key, uploads it once and returns the notice, unsealed.
    public static func post(_ source: ProfileTransport.Source, _ plain: Data, kind: String, http: ProfileTransport.Http = ProfileTransport.defaultHttp) async throws -> JSON {
        if plain.count > partBytes { return try await postParts(source, plain, kind: kind, http: http) }
        let box = try await source.mailbox()
        let key = SymmetricKey(size: .bits256)
        let nonce = AES.GCM.Nonce()
        let sealed = try AES.GCM.seal(plain, using: key, nonce: nonce)
        let bytes = sealed.ciphertext + sealed.tag   // como WebCrypto: el texto cifrado y la etiqueta detrás
        let (status, _) = try await http("PUT", box.put, [:], bytes)
        guard (200..<300).contains(status) else { throw MailboxError("mailbox: the upload failed (\(status))", code: "mailbox-upload-failed") }
        let raw = key.withUnsafeBytes { Data($0) }
        return ["t": .string(tag), "get": .string(box.get), "sha256": .string(Crypto.sha256Hex(bytes)), "size": .int(Int64(bytes.count)),
                "k": .string(kind), "key": .string(raw.base64EncodedString()), "iv": .string(Data(nonce).base64EncodedString()), "expires": .int(box.expires)]
    }

    /// More than `partBytes`: one signed URL and one cipher per part, the same key.
    static func postParts(_ source: ProfileTransport.Source, _ plain: Data, kind: String, http: ProfileTransport.Http) async throws -> JSON {
        let n = (plain.count + partBytes - 1) / partBytes
        guard n <= maxParts, Int64(plain.count) + 16 * Int64(n) <= maxBytes else {
            throw MailboxError("mailbox: \(plain.count) bytes is more than the mailbox takes (\(maxBytes))", code: "mailbox-too-big")
        }
        let key = SymmetricKey(size: .bits256)
        let iv = Data(AES.GCM.Nonce())
        var parts: [JSON] = []
        var expires = Int64.max
        var size: Int64 = 0
        for i in 0..<n {
            let box = try await source.mailbox()
            let lo = plain.startIndex + i * partBytes
            let chunk = plain[lo..<min(plain.endIndex, lo + partBytes)]
            let sealed = try AES.GCM.seal(chunk, using: key, nonce: try partNonce(iv, i), authenticating: partAad(i, n))
            let bytes = sealed.ciphertext + sealed.tag
            let (status, _) = try await http("PUT", box.put, [:], bytes)
            guard (200..<300).contains(status) else { throw MailboxError("mailbox: the upload of part \(i + 1) of \(n) failed (\(status))", code: "mailbox-upload-failed") }
            parts.append(["get": .string(box.get), "sha256": .string(Crypto.sha256Hex(bytes)), "size": .int(Int64(bytes.count))])
            size += Int64(bytes.count)
            expires = min(expires, box.expires)
        }
        let raw = key.withUnsafeBytes { Data($0) }
        return ["t": .string(tag), "parts": .array(parts), "size": .int(size), "k": .string(kind),
                "key": .string(raw.base64EncodedString()), "iv": .string(iv.base64EncodedString()), "expires": .int(expires)]
    }

    /// A notice in parts: checked whole before downloading anything, then each part downloaded, checked and decrypted into the message.
    static func fetchParts(_ notice: JSON, _ parts: [JSON], kind: String, raw: Data, iv: Data, http: ProfileTransport.Http,
                           download: ProfileTransport.Download?, onProgress: @escaping @Sendable (Int64) -> Void) async throws -> (String, Data) {
        guard parts.count >= 2, parts.count <= maxParts else { throw MailboxError("mailbox: the notice has bad parts", code: "mailbox-bad-notice") }
        let list: [(String, String, Int64)] = try parts.map { p in
            guard let get = p["get"]?.string, let u = URLComponents(string: get), u.scheme == "https", !(u.host ?? "").isEmpty else {
                throw MailboxError("mailbox: a part has no https URL", code: "mailbox-bad-notice")
            }
            guard let sha = p["sha256"]?.string, sha.count == 64, sha.allSatisfy({ "0123456789abcdef".contains($0) }) else {
                throw MailboxError("mailbox: a part has no sha256", code: "mailbox-bad-notice")
            }
            guard let size = p["size"]?.int, size > 16, size <= Int64(partBytes) + 16 else { throw MailboxError("mailbox: a part has a bad size", code: "mailbox-bad-notice") }
            return (get, sha, size)
        }
        let total = list.reduce(Int64(0)) { $0 + $1.2 }
        guard total == notice["size"]?.int, total <= maxBytes else { throw MailboxError("mailbox: the notice has a bad size", code: "mailbox-bad-notice") }
        let n = list.count
        let key = SymmetricKey(data: raw)
        var plain = Data(capacity: Int(total) - 16 * n)
        var done: Int64 = 0
        for (i, (get, sha, size)) in list.enumerated() {
            let base = done
            let (status, bytes): (Int, Data)
            if let download { (status, bytes) = try await download(get, size, { onProgress(base + $0) }) }
            else { (status, bytes) = try await http("GET", get, [:], nil); onProgress(base + Int64(bytes.count)) }
            guard (200..<300).contains(status) else { throw MailboxError("mailbox: the download of part \(i + 1) of \(n) failed (\(status))", code: "mailbox-fetch-failed", status: status) }
            guard Int64(bytes.count) == size else { throw MailboxError("mailbox: part \(i + 1) has \(bytes.count) bytes, the notice said \(size)", code: "mailbox-bad-content") }
            guard Crypto.sha256Hex(bytes) == sha else { throw MailboxError("mailbox: the hash of part \(i + 1) does not match", code: "mailbox-bad-content") }
            guard let box = try? AES.GCM.SealedBox(nonce: try partNonce(iv, i), ciphertext: bytes.dropLast(16), tag: bytes.suffix(16)),
                  let chunk = try? AES.GCM.open(box, using: key, authenticating: partAad(i, n)) else {
                throw MailboxError("mailbox: part \(i + 1) does not open with the notice key", code: "mailbox-bad-content")
            }
            plain.append(chunk)
            done += size
        }
        return (kind, plain)
    }

    /// Downloads what `notice` says and decrypts it, as `(kind, plain)`. Stops if anything does not match.
    /// With `download` it is read as it comes and `onProgress(got)` says how much; without it, `http` all at once.
    public static func fetch(_ notice: JSON, http: ProfileTransport.Http = ProfileTransport.defaultHttp,
                             download: ProfileTransport.Download? = nil,
                             onProgress: @escaping @Sendable (Int64) -> Void = { _ in }) async throws -> (String, Data) {
        if let parts = notice["parts"] {
            guard let kind = notice["k"]?.string, kind == "bin" || kind == "json" else { throw MailboxError("mailbox: the notice has a bad kind", code: "mailbox-bad-notice") }
            guard let raw = notice["key"]?.string.flatMap({ Data(base64Encoded: $0) }), raw.count == 32,
                  let iv = notice["iv"]?.string.flatMap({ Data(base64Encoded: $0) }), iv.count == 12 else {
                throw MailboxError("mailbox: the notice has a bad key", code: "mailbox-bad-notice")
            }
            guard let list = parts.array else { throw MailboxError("mailbox: the notice has bad parts", code: "mailbox-bad-notice") }
            return try await fetchParts(notice, list, kind: kind, raw: raw, iv: iv, http: http, download: download, onProgress: onProgress)
        }
        guard let get = notice["get"]?.string, let u = URLComponents(string: get), u.scheme == "https", !(u.host ?? "").isEmpty else {
            throw MailboxError("mailbox: the notice has no https URL", code: "mailbox-bad-notice")
        }
        guard let sha = notice["sha256"]?.string, sha.count == 64, sha.allSatisfy({ "0123456789abcdef".contains($0) }) else {
            throw MailboxError("mailbox: the notice has no sha256", code: "mailbox-bad-notice")
        }
        guard let size = notice["size"]?.int, size > 0, size <= singleMaxBytes else { throw MailboxError("mailbox: the notice has a bad size", code: "mailbox-bad-notice") }
        guard let kind = notice["k"]?.string, kind == "bin" || kind == "json" else { throw MailboxError("mailbox: the notice has a bad kind", code: "mailbox-bad-notice") }
        guard let raw = notice["key"]?.string.flatMap({ Data(base64Encoded: $0) }), raw.count == 32,
              let iv = notice["iv"]?.string.flatMap({ Data(base64Encoded: $0) }), iv.count == 12, let nonce = try? AES.GCM.Nonce(data: iv) else {
            throw MailboxError("mailbox: the notice has a bad key", code: "mailbox-bad-notice")
        }
        let (status, bytes): (Int, Data)
        if let download { (status, bytes) = try await download(get, size, onProgress) }
        else { (status, bytes) = try await http("GET", get, [:], nil); onProgress(Int64(bytes.count)) }
        guard (200..<300).contains(status) else { throw MailboxError("mailbox: the download failed (\(status))", code: "mailbox-fetch-failed", status: status) }
        guard Int64(bytes.count) == size else { throw MailboxError("mailbox: got \(bytes.count) bytes, the notice said \(size)", code: "mailbox-bad-content") }
        guard Crypto.sha256Hex(bytes) == sha else { throw MailboxError("mailbox: the hash does not match", code: "mailbox-bad-content") }
        guard bytes.count > 16, let box = try? AES.GCM.SealedBox(nonce: nonce, ciphertext: bytes.dropLast(16), tag: bytes.suffix(16)),
              let plain = try? AES.GCM.open(box, using: SymmetricKey(data: raw)) else {
            throw MailboxError("mailbox: the content does not open with the notice key", code: "mailbox-bad-content")
        }
        return (kind, plain)
    }
}
