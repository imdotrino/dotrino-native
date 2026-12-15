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
    public static let maxBytes: Int64 = 512 * 1024 * 1024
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
        public init(_ d: String, code: String) { description = d; self.code = code }
    }

    /// Something big with no road (§5). It says the same network works.
    public static func needsDirectOrConfig(_ len: Int, bin: Bool) -> MailboxError {
        MailboxError("\(len) \(bin ? "bytes" : "chars"): the proxy carries at most 25 MB live and 8 MB waiting for a device that is offline; more than that works on the same network (direct WebRTC), over Bluetooth, or with a TURN server or a mailbox set up in your vault",
                     code: "needs-direct-or-config")
    }

    public static func isNotice(_ o: JSON?) -> Bool { o?["t"]?.string == tag }

    /// The id of the message a notice points to, or nil if it brings none (senders before proxy-client 0.71.0).
    public static func messageId(_ notice: JSON) -> String? {
        notice["id"]?.string.flatMap { !$0.isEmpty && $0.count <= 64 ? $0 : nil }
    }

    /// Encrypts `plain` (the message: a package if `kind` is `bin`, its JSON if `json`) with a fresh key, uploads it once and returns the notice, unsealed.
    public static func post(_ source: ProfileTransport.Source, _ plain: Data, kind: String, http: ProfileTransport.Http = ProfileTransport.defaultHttp) async throws -> JSON {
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

    /// Downloads what `notice` says and decrypts it, as `(kind, plain)`. Stops if anything does not match.
    /// With `download` it is read as it comes and `onProgress(got)` says how much; without it, `http` all at once.
    public static func fetch(_ notice: JSON, http: ProfileTransport.Http = ProfileTransport.defaultHttp,
                             download: ProfileTransport.Download? = nil,
                             onProgress: @escaping @Sendable (Int64) -> Void = { _ in }) async throws -> (String, Data) {
        guard let get = notice["get"]?.string, let u = URLComponents(string: get), u.scheme == "https", !(u.host ?? "").isEmpty else {
            throw MailboxError("mailbox: the notice has no https URL", code: "mailbox-bad-notice")
        }
        guard let sha = notice["sha256"]?.string, sha.count == 64, sha.allSatisfy({ "0123456789abcdef".contains($0) }) else {
            throw MailboxError("mailbox: the notice has no sha256", code: "mailbox-bad-notice")
        }
        guard let size = notice["size"]?.int, size > 0, size <= maxBytes else { throw MailboxError("mailbox: the notice has a bad size", code: "mailbox-bad-notice") }
        guard let kind = notice["k"]?.string, kind == "bin" || kind == "json" else { throw MailboxError("mailbox: the notice has a bad kind", code: "mailbox-bad-notice") }
        guard let raw = notice["key"]?.string.flatMap({ Data(base64Encoded: $0) }), raw.count == 32,
              let iv = notice["iv"]?.string.flatMap({ Data(base64Encoded: $0) }), iv.count == 12, let nonce = try? AES.GCM.Nonce(data: iv) else {
            throw MailboxError("mailbox: the notice has a bad key", code: "mailbox-bad-notice")
        }
        let (status, bytes): (Int, Data)
        if let download { (status, bytes) = try await download(get, size, onProgress) }
        else { (status, bytes) = try await http("GET", get, [:], nil); onProgress(Int64(bytes.count)) }
        guard (200..<300).contains(status) else { throw MailboxError("mailbox: the download failed (\(status))", code: "mailbox-fetch-failed") }
        guard Int64(bytes.count) == size else { throw MailboxError("mailbox: got \(bytes.count) bytes, the notice said \(size)", code: "mailbox-bad-content") }
        guard Crypto.sha256Hex(bytes) == sha else { throw MailboxError("mailbox: the hash does not match", code: "mailbox-bad-content") }
        guard bytes.count > 16, let box = try? AES.GCM.SealedBox(nonce: nonce, ciphertext: bytes.dropLast(16), tag: bytes.suffix(16)),
              let plain = try? AES.GCM.open(box, using: SymmetricKey(data: raw)) else {
            throw MailboxError("mailbox: the content does not open with the notice key", code: "mailbox-bad-content")
        }
        return (kind, plain)
    }
}
