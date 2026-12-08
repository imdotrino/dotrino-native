import Foundation
import CryptoKit

/// THE PROFILE'S TRANSPORT: what comes out of the vault's `transport` drawer
/// (`dotrino-proxy-client/docs/transporte-del-perfil.md`). The port of `profileTransport.js`, byte
/// for byte (same vectors as `ProfileTransport.kt`): short TURN credentials and signed mailbox URLs,
/// never the keys.
public enum ProfileTransport {
    /// The drawer's name, and the acta permission's.
    public static let drawer = "transport"
    /// Life of a TURN credential, in seconds.
    public static let turnTtlS: Int64 = 600
    /// Life of a mailbox URL when the drawer says nothing.
    public static let mailboxDefaultTtlH: Double = 24
    private static let cfApi = "https://rtc.live.cloudflare.com/v1/turn/keys"

    public struct TransportError: Error, CustomStringConvertible {
        public let description: String
        public let code: String
        public init(_ d: String, code: String) { description = d; self.code = code }
    }

    public struct Ice: Sendable, Equatable { public let iceServers: [IceServer]; public let expires: Int64 }
    public struct MailboxUrls: Sendable, Equatable {
        public let put: String, get: String, key: String, expires: Int64
        public init(put: String, get: String, key: String, expires: Int64) { self.put = put; self.get = get; self.key = key; self.expires = expires }
    }
    public struct MailboxConfig: Sendable { public let bucket, keyId, secret, region, endpoint: String; public let ttlH: Double }

    /// An HTTP call (Cloudflare, the mailbox): `(status, body)`. Swappable in the tests.
    public typealias Http = @Sendable (_ method: String, _ url: String, _ headers: [String: String], _ body: Data?) async throws -> (Int, Data)

    public static let defaultHttp: Http = { method, url, headers, body in
        guard let u = URL(string: url) else { throw TransportError("bad url", code: "bad-url") }
        var req = URLRequest(url: u)
        req.httpMethod = method
        for (k, v) in headers { req.setValue(v, forHTTPHeaderField: k) }
        req.httpBody = body
        let (data, res) = try await URLSession.shared.data(for: req)
        return ((res as? HTTPURLResponse)?.statusCode ?? 0, data)
    }

    /// A GET that says how much has come (`onProgress(got)`), for the «receiving…» of a mailbox
    /// download. More than `max` bytes stops it.
    public typealias Download = @Sendable (_ url: String, _ max: Int64, _ onProgress: @escaping @Sendable (Int64) -> Void) async throws -> (Int, Data)

    /// URLSession, read as it comes and counted every 64 KiB.
    public static let defaultDownload: Download = { url, max, onProgress in
        guard let u = URL(string: url) else { throw TransportError("bad url", code: "bad-url") }
        let (stream, res) = try await URLSession.shared.bytes(for: URLRequest(url: u))
        let status = (res as? HTTPURLResponse)?.statusCode ?? 0
        guard (200..<300).contains(status) else { return (status, Data()) }
        var out = Data()
        if res.expectedContentLength > 0, res.expectedContentLength <= max { out.reserveCapacity(Int(res.expectedContentLength)) }
        var chunk = [UInt8](); chunk.reserveCapacity(64 * 1024)
        for try await b in stream {
            chunk.append(b)
            if chunk.count == 64 * 1024 {
                out.append(contentsOf: chunk); chunk.removeAll(keepingCapacity: true)
                if Int64(out.count) > max { throw Mailbox.MailboxError("mailbox: got more than the \(max) bytes the notice said", code: "mailbox-bad-content") }
                onProgress(Int64(out.count))
            }
        }
        out.append(contentsOf: chunk)
        if Int64(out.count) > max { throw Mailbox.MailboxError("mailbox: got more than the \(max) bytes the notice said", code: "mailbox-bad-content") }
        onProgress(Int64(out.count))
        return (status, out)
    }

    /// WHERE THE TRANSPORT COMES FROM: the `transport` option of the JS client. What the app hands
    /// to `SealedSession.setTransport`; `VaultSource` is the one that asks the vault.
    public protocol Source: AnyObject, Sendable {
        func ice() async throws -> Ice
        func mailbox() async throws -> MailboxUrls
    }

    /// The drawer from the vault (`VaultClient.transportVars`), kept open in memory 5 minutes —
    /// with the vault off, that is how long TURN and the mailbox last (§3). `who` goes in the
    /// coturn username: the device's short ID, as identity does.
    public final class VaultSource: Source, @unchecked Sendable {
        private let vault: VaultClient
        private let who: String
        private let cacheMs: Int64
        private let http: Http
        private let gate = AsyncLock()
        private var vars: [String: String]?
        private var at: Int64 = 0
        public init(vault: VaultClient, who: String, cacheMs: Int64 = 5 * 60_000, http: @escaping Http = ProfileTransport.defaultHttp) {
            self.vault = vault; self.who = who; self.cacheMs = cacheMs; self.http = http
        }
        private func current() async throws -> [String: String] {
            await gate.lock()
            do {
                let now = nowMs()
                if let v = vars, now - at < cacheMs { await gate.unlock(); return v }
                let v = try await vault.transportVars()
                vars = v; at = now
                await gate.unlock()
                return v
            } catch { await gate.unlock(); throw error }
        }
        public func status() async throws -> (turn: Bool, mailbox: Bool) { try ProfileTransport.status(try await current()) }
        public func ice() async throws -> Ice { try await iceServersFrom(try await current(), who: who, http: http) }
        public func mailbox() async throws -> MailboxUrls { try mailboxUrlsFrom(try await current()) }
    }

    /// Codes that retrying does not fix: TURN is not asked again until the next identify.
    public static let permanent: Set<String> = ["no-turn", "no-transport-permission", "not-paired", "transport-incomplete", "transport-unknown-provider"]
    /// After any other failure, TURN is asked again after this long (seconds).
    public static let turnRetryS: TimeInterval = 300

    /// The `code` of any error of the ecosystem's native layer, or nil.
    public static func codeOf(_ e: Error) -> String? {
        switch e {
        case let x as TransportError: return x.code
        case let x as VaultError: return x.code
        case let x as VaultDrawer.DrawerError: return x.code
        case let x as Mailbox.MailboxError: return x.code
        default: return nil
        }
    }

    /// THE PROFILE'S TURN ON A DIRECT ROAD (step 4 of the ladder): credentials from `source` in
    /// front of the default STUN, renewed 60 s before they expire. A permanent code stops it
    /// quietly until `start` again; anything else is said through `onWarn` and retried after
    /// `turnRetryS`. `lastError` keeps the last code.
    public final class Turn: @unchecked Sendable {
        private let source: Source
        private let onWarn: (String, Error?) -> Void
        private let lock = NSLock()
        private var task: Task<Void, Never>?
        private var _lastError: String?
        public var lastError: String? { lock.withLock { _lastError } }
        public init(source: Source, onWarn: @escaping (String, Error?) -> Void = { _, _ in }) { self.source = source; self.onWarn = onWarn }

        public func start(_ d: DirectTransport) {
            lock.withLock {
                task?.cancel()
                task = Task { [weak self] in
                    while !Task.isCancelled {
                        guard let self else { return }
                        var wait: TimeInterval
                        do {
                            let ice = try await self.source.ice()
                            d.setIceServers(ice.iceServers + IceServer.defaultStun)
                            self.lock.withLock { self._lastError = nil }
                            wait = max(30, TimeInterval(ice.expires - nowMs() - 60_000) / 1000)
                        } catch {
                            if Task.isCancelled { return }
                            let code = ProfileTransport.codeOf(error) ?? "turn-failed"
                            self.lock.withLock { self._lastError = code }
                            if ProfileTransport.permanent.contains(code) {
                                if !["no-turn", "no-transport-permission", "not-paired"].contains(code) { self.onWarn("the profile's TURN is set up wrong (\(code))", error) }
                                return
                            }
                            self.onWarn("could not get the profile's TURN credentials (\(code))", error)
                            wait = ProfileTransport.turnRetryS
                        }
                        try? await Task.sleep(nanoseconds: UInt64(wait * 1_000_000_000))
                    }
                }
            }
        }

        public func stop() { lock.withLock { task?.cancel(); task = nil } }
    }

    private static func v(_ vars: [String: String]?, _ k: String) -> String { (vars?[k] ?? "").trimmingCharacters(in: .whitespacesAndNewlines) }

    /// What is set up, without values.
    public static func status(_ vars: [String: String]?) throws -> (turn: Bool, mailbox: Bool) {
        (try turnProvider(vars) != nil, try mailboxConfig(vars) != nil)
    }

    /// The drawer's TURN provider, or nil. An unknown one, or one half set up, is an error.
    public static func turnProvider(_ vars: [String: String]?) throws -> String? {
        let p = v(vars, "TURN_PROVIDER")
        if p.isEmpty { return nil }
        switch p {
        case "cloudflare":
            if v(vars, "TURN_KEY_ID").isEmpty || v(vars, "TURN_KEY_API_TOKEN").isEmpty {
                throw TransportError("transport: TURN_PROVIDER=cloudflare needs TURN_KEY_ID and TURN_KEY_API_TOKEN", code: "transport-incomplete")
            }
        case "coturn":
            if v(vars, "TURN_URLS").isEmpty || v(vars, "TURN_SECRET").isEmpty {
                throw TransportError("transport: TURN_PROVIDER=coturn needs TURN_URLS and TURN_SECRET", code: "transport-incomplete")
            }
        default:
            throw TransportError("transport: unknown TURN_PROVIDER \"\(p)\" (cloudflare or coturn)", code: "transport-unknown-provider")
        }
        return p
    }

    private static func hex(_ d: some Sequence<UInt8>) -> String { d.map { String(format: "%02x", $0) }.joined() }
    private static func hmac256(_ key: Data, _ s: String) -> Data { Data(HMAC<SHA256>.authenticationCode(for: Data(s.utf8), using: SymmetricKey(data: key))) }

    /// Short TURN credentials. `coturn` (`use-auth-secret`): `username = <expiry>:<who>`,
    /// `credential = base64(HMAC-SHA1(TURN_SECRET, username))`. `cloudflare`: its API.
    public static func iceServersFrom(_ vars: [String: String], who: String = "device", ttl: Int64 = turnTtlS,
                                      now: Int64 = nowMs(), http: Http = defaultHttp) async throws -> Ice {
        guard let provider = try turnProvider(vars) else { throw TransportError("transport: there is no TURN server in this profile", code: "no-turn") }
        let expires = now + ttl * 1000
        if provider == "coturn" {
            let urls = v(vars, "TURN_URLS").split(whereSeparator: { $0 == "," || $0.isWhitespace }).map(String.init).filter { !$0.isEmpty }
            let clean = String(who.unicodeScalars.filter { CharacterSet(charactersIn: "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_-").contains($0) }.map(Character.init).prefix(32))
            let username = "\(expires / 1000):\(clean.isEmpty ? "device" : clean)"
            let mac = HMAC<Insecure.SHA1>.authenticationCode(for: Data(username.utf8), using: SymmetricKey(data: Data(v(vars, "TURN_SECRET").utf8)))
            return Ice(iceServers: [IceServer(urls: urls, username: username, credential: Data(mac).base64EncodedString())], expires: expires)
        }
        let url = "\(cfApi)/\(uriEncode(v(vars, "TURN_KEY_ID")))/credentials/generate-ice-servers"
        let (status, body) = try await http("POST", url, ["Authorization": "Bearer \(v(vars, "TURN_KEY_API_TOKEN"))", "Content-Type": "application/json"],
                                            Data(JSON.object(["ttl": .int(ttl)]).text.utf8))
        guard (200..<300).contains(status) else { throw TransportError("transport: Cloudflare answered \(status) when asked for TURN credentials", code: "turn-provider-error") }
        let raw = (try? JSON.parse(body))?["iceServers"]
        let list: [JSON] = raw?.array ?? (raw?.object != nil ? [raw!] : [])
        let servers: [IceServer] = list.compactMap { s in
            let urls: [String]
            switch s["urls"] {
            case .string(let u)?: urls = [u]
            case .array(let a)?: urls = a.compactMap(\.string)
            default: urls = []
            }
            return urls.isEmpty ? nil : IceServer(urls: urls, username: s["username"]?.string, credential: s["credential"]?.string)
        }
        guard !servers.isEmpty else { throw TransportError("transport: Cloudflare answered without ICE servers", code: "turn-provider-error") }
        return Ice(iceServers: servers, expires: expires)
    }

    /// The mailbox configuration, or nil. Half of one is an error.
    public static func mailboxConfig(_ vars: [String: String]?) throws -> MailboxConfig? {
        let bucket = v(vars, "MAILBOX_BUCKET"), keyId = v(vars, "MAILBOX_ACCESS_KEY_ID"), secret = v(vars, "MAILBOX_SECRET_ACCESS_KEY")
        if bucket.isEmpty && keyId.isEmpty && secret.isEmpty { return nil }
        if bucket.isEmpty || keyId.isEmpty || secret.isEmpty {
            throw TransportError("transport: the mailbox needs MAILBOX_BUCKET, MAILBOX_ACCESS_KEY_ID and MAILBOX_SECRET_ACCESS_KEY", code: "transport-incomplete")
        }
        let region = v(vars, "MAILBOX_REGION").isEmpty ? "us-east-1" : v(vars, "MAILBOX_REGION")
        var endpoint = v(vars, "MAILBOX_ENDPOINT").isEmpty ? "https://s3.\(region).amazonaws.com" : v(vars, "MAILBOX_ENDPOINT")
        while endpoint.hasSuffix("/") { endpoint.removeLast() }
        guard endpoint.hasPrefix("https://") else { throw TransportError("transport: MAILBOX_ENDPOINT must be https", code: "transport-incomplete") }
        let raw = v(vars, "MAILBOX_TTL_HOURS")
        let ttlH = raw.isEmpty ? mailboxDefaultTtlH : (Double(raw) ?? .nan)
        // SigV4 signs no more than 7 days.
        guard ttlH.isFinite, ttlH > 0, ttlH <= 168 else { throw TransportError("transport: MAILBOX_TTL_HOURS must be between 1 and 168", code: "transport-incomplete") }
        return MailboxConfig(bucket: bucket, keyId: keyId, secret: secret, region: region, endpoint: endpoint, ttlH: ttlH)
    }

    private static let unreserved = Set("ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_.~".utf8)
    /// RFC 3986, as SigV4 wants it.
    static func uriEncode(_ s: String) -> String {
        var out = ""
        for b in s.utf8 { if unreserved.contains(b) { out.append(Character(UnicodeScalar(b))) } else { out += String(format: "%%%02X", b) } }
        return out
    }

    /// A signed URL (SigV4, `UNSIGNED-PAYLOAD`), path style: `<endpoint>/<bucket>/<key>`.
    private static func presign(_ cfg: MailboxConfig, _ method: String, _ key: String, _ now: Int64) -> String {
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US_POSIX"); f.timeZone = TimeZone(identifier: "UTC"); f.dateFormat = "yyyyMMdd'T'HHmmss'Z'"
        let d = f.string(from: Date(timeIntervalSince1970: TimeInterval(now / 1000)))
        let date = String(d.prefix(8))
        let u = URLComponents(string: cfg.endpoint)!
        let host = u.port.map { "\(u.host ?? ""):\($0)" } ?? (u.host ?? "")
        var basePath = u.percentEncodedPath
        while basePath.hasSuffix("/") { basePath.removeLast() }
        let path = "\(basePath)/\(uriEncode(cfg.bucket))/\(key.split(separator: "/", omittingEmptySubsequences: false).map { uriEncode(String($0)) }.joined(separator: "/"))"
        let scope = "\(date)/\(cfg.region)/s3/aws4_request"
        let q: [(String, String)] = [
            ("X-Amz-Algorithm", "AWS4-HMAC-SHA256"),
            ("X-Amz-Credential", "\(cfg.keyId)/\(scope)"),
            ("X-Amz-Date", d),
            ("X-Amz-Expires", String(Int64(cfg.ttlH * 3600))),
            ("X-Amz-SignedHeaders", "host"),
        ].sorted { $0.0 < $1.0 }
        let query = q.map { "\(uriEncode($0.0))=\(uriEncode($0.1))" }.joined(separator: "&")
        let canonical = [method, path, query, "host:\(host)\n", "host", "UNSIGNED-PAYLOAD"].joined(separator: "\n")
        let toSign = ["AWS4-HMAC-SHA256", d, scope, hex(SHA256.hash(data: Data(canonical.utf8)))].joined(separator: "\n")
        var k = hmac256(Data(("AWS4" + cfg.secret).utf8), date)
        k = hmac256(k, cfg.region); k = hmac256(k, "s3"); k = hmac256(k, "aws4_request")
        return "\(u.scheme ?? "https")://\(host)\(path)?\(query)&X-Amz-Signature=\(hex(hmac256(k, toSign)))"
    }

    /// Two signed URLs for ONE new mailbox object: `put` to upload it, `get` for the recipient. The name is random.
    public static func mailboxUrlsFrom(_ vars: [String: String], now: Int64 = nowMs(), key: String? = nil) throws -> MailboxUrls {
        guard let cfg = try mailboxConfig(vars) else { throw TransportError("transport: there is no mailbox in this profile", code: "no-mailbox") }
        let name = key ?? "dotrino/\(hex(Crypto.randomBytes(16)))"
        return MailboxUrls(put: presign(cfg, "PUT", name, now), get: presign(cfg, "GET", name, now), key: name, expires: now + Int64(cfg.ttlH * 3600 * 1000))
    }
}
