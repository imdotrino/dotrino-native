import Foundation

/// THE PROFILE'S MAILBOX (`dotrino-proxy-client/docs/transporte-del-perfil.md` §4): the port of
/// `mailbox.js` (same as `Mailbox.kt`). For what passes one part (768 KB) when there is no direct
/// channel: the envelope, already sealed for the recipient, goes to the sender's bucket through a
/// signed URL, and a small sealed notice goes through the proxy.
public enum Mailbox {
    public static let tag = "__dotrino_mailbox"
    /// The most accepted from a mailbox (as much as is accepted rejoining parts).
    public static let maxBytes: Int64 = 512 * 1024 * 1024
    /// `PROXY_PART_BYTES`: what passes this never goes through the proxy.
    public static let proxyPartBytes = 768 * 1024
    /// `DIRECT_WAIT_MS`: how long something big waits for a direct channel before the mailbox.
    public static let directWait: TimeInterval = 10

    public struct MailboxError: Error, CustomStringConvertible {
        public let description: String
        public let code: String
        public init(_ d: String, code: String) { description = d; self.code = code }
    }

    /// Something big with no road (§5). It says the same network works.
    public static func needsDirectOrConfig(_ len: Int, bin: Bool) -> MailboxError {
        MailboxError("\(len) \(bin ? "bytes" : "chars"): more than 768 KB does not go through the proxy; it works on the same network (direct WebRTC), over Bluetooth, or with a TURN server or a mailbox set up in your vault",
                     code: "needs-direct-or-config")
    }

    public static func isNotice(_ o: JSON?) -> Bool { o?["t"]?.string == tag }

    /// Uploads `bytes` (a sealed envelope; `kind` `bin` or `json`) and returns the notice that goes through the proxy.
    public static func post(_ source: ProfileTransport.Source, _ bytes: Data, kind: String, http: ProfileTransport.Http = ProfileTransport.defaultHttp) async throws -> JSON {
        let box = try await source.mailbox()
        let (status, _) = try await http("PUT", box.put, [:], bytes)
        guard (200..<300).contains(status) else { throw MailboxError("mailbox: the upload failed (\(status))", code: "mailbox-upload-failed") }
        return ["t": .string(tag), "get": .string(box.get), "sha256": .string(Crypto.sha256Hex(bytes)), "size": .int(Int64(bytes.count)),
                "k": .string(kind), "expires": .int(box.expires)]
    }

    /// Downloads what `notice` says, as `(kind, bytes)`. Stops if anything does not match.
    public static func fetch(_ notice: JSON, http: ProfileTransport.Http = ProfileTransport.defaultHttp) async throws -> (String, Data) {
        guard let get = notice["get"]?.string, let u = URLComponents(string: get), u.scheme == "https", !(u.host ?? "").isEmpty else {
            throw MailboxError("mailbox: the notice has no https URL", code: "mailbox-bad-notice")
        }
        guard let sha = notice["sha256"]?.string, sha.count == 64, sha.allSatisfy({ "0123456789abcdef".contains($0) }) else {
            throw MailboxError("mailbox: the notice has no sha256", code: "mailbox-bad-notice")
        }
        guard let size = notice["size"]?.int, size > 0, size <= maxBytes else { throw MailboxError("mailbox: the notice has a bad size", code: "mailbox-bad-notice") }
        guard let kind = notice["k"]?.string, kind == "bin" || kind == "json" else { throw MailboxError("mailbox: the notice has a bad kind", code: "mailbox-bad-notice") }
        let (status, bytes) = try await http("GET", get, [:], nil)
        guard (200..<300).contains(status) else { throw MailboxError("mailbox: the download failed (\(status))", code: "mailbox-fetch-failed") }
        guard Int64(bytes.count) == size else { throw MailboxError("mailbox: got \(bytes.count) bytes, the notice said \(size)", code: "mailbox-bad-content") }
        guard Crypto.sha256Hex(bytes) == sha else { throw MailboxError("mailbox: the hash does not match", code: "mailbox-bad-content") }
        return (kind, bytes)
    }
}
