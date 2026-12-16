import Foundation
import CryptoKit

public struct ProxyError: Error, CustomStringConvertible {
    public let description: String
    public let code: String
    public init(_ d: String, code: String) { description = d; self.code = code }
}

/// A value that arrives once, awaited with a deadline. The first `finish` wins; later ones
/// (a late answer, a timeout after the answer) are ignored.
final class OneShot<T>: @unchecked Sendable {
    private let lock = NSLock()
    private var cont: CheckedContinuation<T, Error>?
    private var result: Result<T, Error>?

    func finish(_ r: Result<T, Error>) {
        lock.lock()
        if result != nil { lock.unlock(); return }
        result = r
        let c = cont; cont = nil
        lock.unlock()
        c?.resume(with: r)
    }

    func wait(timeout: TimeInterval, onTimeout: @autoclosure @escaping () -> Error) async throws -> T {
        try await withCheckedThrowingContinuation { (c: CheckedContinuation<T, Error>) in
            lock.lock()
            if let r = result { lock.unlock(); c.resume(with: r); return }
            cont = c
            lock.unlock()
            Task { [weak self] in
                try? await Task.sleep(nanoseconds: UInt64(timeout * 1_000_000_000))
                self?.finish(.failure(onTimeout()))
            }
        }
    }
}

/// ONE connection to the proxy, speaking the same frames as `@dotrino/proxy-client`
/// (`src/client.js`): `connected` gives the token, `identify` binds my key, a directed
/// message goes `{ to_publickey, message }` and arrives as `{ type:'message', from, message }`.
///
/// EVERY MESSAGE LEAVES BINARY (0.42.0): a binary frame whose body is the package of the payload
/// (`BinPack`), or a binary sealed envelope. Only the transport's control frames that the JS client
/// reads as text — the greeting and the direct road's signalling — stay text. The whole network
/// speaks binary, so nothing asks the proxy first.
///
/// It does not reconnect by itself: whoever owns it (one per account, while the requests
/// screen is open) decides what a dropped connection means. A dead socket fails every
/// pending request with its reason instead of leaving it to time out.
public final class ProxyConnection: NSObject, URLSessionWebSocketDelegate, @unchecked Sendable {
    /// A directed message: who sent it (connection token and, if identified, key) and its payload.
    public struct Incoming: Sendable {
        public let from: String?
        public let fromPubkey: String?
        public let payload: JSON
        /// It waited in the proxy's offline queue (and since when).
        public var queued: Bool = false
        public var queuedAt: Int64? = nil
        /// The package it came in, when it came binary (`BinPack`); a binary sealed envelope is opened from here.
        public var packed: BinPack.Packed? = nil
        /// The queue's acknowledgement, when it came from the queue with a `qid` (`QueueAck`).
        public var ack: QueueAck? = nil
        /// The road it came by: `proxy`, `webrtc`, `bluetooth` or `cdn` (another device of the account).
        /// The chat says it in its «receiving…» (owner, 2026-12-16).
        public var via: String = "proxy"
    }

    /// The road of a direct channel, as an `Incoming.via`: `bluetooth`, or `webrtc` (direct or through the profile's TURN).
    public static func directVia(_ route: String?) -> String { route == "bluetooth" ? "bluetooth" : "webrtc" }

    /// THE QUEUE'S ACKNOWLEDGEMENT (websocket-proxy ≥ 1.16.0; dueño, 2026-12-15: the phone woken by
    /// the ring died with the queue in memory and the message was gone). What comes from the queue with
    /// a `qid` stays in the proxy until it is acknowledged. It goes when the last hold is released: the
    /// connection holds it while its listeners run, and whoever finishes later (opening the envelope,
    /// the mailbox, the parts) holds it too. `keep` cancels it: the proxy hands it over again on the
    /// next connection (a passing failure, like the mailbox with no network).
    public final class QueueAck: @unchecked Sendable {
        private let lock = NSLock()
        private var holds = 1
        private var over = false
        private let send: () -> Void
        init(_ send: @escaping () -> Void) { self.send = send }
        public func hold() { lock.withLock { holds += 1 } }
        public func release() {
            let go: Bool = lock.withLock {
                holds -= 1
                guard holds <= 0, !over else { return false }
                over = true
                return true
            }
            if go { send() }
        }
        public func keep() { lock.withLock { over = true } }
    }

    private var ackIds: [Int64] = []
    private var ackScheduled = false

    private func ackFor(_ o: JSON) -> QueueAck? {
        guard let qid = o["qid"]?.int else { return nil }
        return QueueAck { [weak self] in self?.ackQueued(qid) }
    }

    /// The acknowledgements go together, in one frame. With the connection gone they do not: the proxy hands it over again.
    private func ackQueued(_ qid: Int64) {
        let schedule: Bool = lock.withLock {
            ackIds.append(qid)
            if ackScheduled { return false }
            ackScheduled = true
            return true
        }
        guard schedule else { return }
        Task { [weak self] in
            try? await Task.sleep(nanoseconds: 50_000_000)
            guard let self else { return }
            let ids: [Int64] = self.lock.withLock { let i = self.ackIds; self.ackIds = []; self.ackScheduled = false; return i }
            guard !ids.isEmpty else { return }
            try? self.send(["type": "queue-ack", "ids": .array(ids.map { .int($0) })])
        }
    }

    /// What this library understands, said in the greeting (`SPEAKS` of the JS client). `binary`:
    /// packages and binary frames (`BinPack`); a JS client ≥ 0.36 only sends bytes to whoever said it.
    public static let speaks = ["binary"]

    /// A message that arrived as a PACKAGE (a binary frame, or binary over the direct road). A
    /// binary sealed envelope keeps its references for `IdentitySealing.openBinary`; anything else
    /// reaches the app with its bytes as base64. Nil if it is not a package of an object.
    public static func incomingPackage(from: String?, fromPubkey: String?, body: Data, queued: Bool = false, queuedAt: Int64? = nil, via: String = "proxy") throws -> Incoming? {
        let p = try BinPack.unpack(body)
        let payload = BinPack.isBinSealed(p) ? p.json : p.resolved()
        guard payload.object != nil else { return nil }
        return Incoming(from: from, fromPubkey: fromPubkey, payload: payload, queued: queued, queuedAt: queuedAt, packed: p, via: via)
    }

    private let url: URL
    private let lock = NSLock()
    private var session: URLSession!
    private var ws: URLSessionWebSocketTask?
    private let connected = OneShot<String>()
    private let ended = OneShot<String>()
    private var pending: [String: OneShot<JSON>] = [:]
    private var nextId = 1
    /// What went to a token and waits to know if that token still exists (`sendToOrElse`).
    private var tokenWatch: [String: (token: String, at: Date, onGone: () -> Void)] = [:]
    private var listeners: [UUID: (Incoming) -> Void] = [:]
    /// The direct road (`useDirect`), for a connection that no `SealedSession` wraps.
    private var direct: DirectTransport?
    /// The WebRTC signals over the local network, between members of the record (`enableLanSignals`).
    private var lan: LanSignals?
    private var turn: ProfileTransport.Turn?
    private var _closed: String?
    public private(set) var token: String?
    /// The proxy node this connection lives on (12 chars), from `connected`.
    public private(set) var node: String?
    /// What this proxy says it can do (`caps`), or nil for a proxy older than that.
    public private(set) var caps: [String]?

    public static let helloTag = "__cc_hello__"
    /// The account's CDN (`@dotrino/proxy-client` docs/cdn-de-la-cuenta.md): the transport's, never the app's.
    public static let cdnTag = "__dotrino_cdn__"
    /// The `app` of an `ask` from a connection with no app of its own.
    public static let cdnApp = "cdn"
    public static let cdnMaxHashes = 500
    private static let cdnSeenMax = 5000
    private static let cdnConfirmNs: UInt64 = 30_000_000_000

    /// The fingerprint of a wire (docs/cdn-de-la-cuenta.md): sha-256 of `"s" + text` (UTF-8) or of
    /// `0x62 + bytes`, its first 16 bytes in lowercase hex. The same in JS and Kotlin.
    public static func cdnHash(text: String) -> String { cdnDigest(Data(("s" + text).utf8)) }
    public static func cdnHash(bytes: Data) -> String { var d = Data([0x62]); d.append(bytes); return cdnDigest(d) }
    private static func cdnDigest(_ d: Data) -> String { SHA256.hash(data: d).prefix(16).map { String(format: "%02x", $0) }.joined() }

    /// Transport events besides messages: a peer left, a channel changed, a token said whose it is.
    public enum Event: Sendable {
        case peerGone(token: String, channel: String?)
        case joined(channel: String, token: String)
        case left(channel: String, token: String)
        case peerIdentity(token: String, publickey: String)
        /// Something arrived that is not a frame or package this library knows (`bad-frame`, `bad-pack`).
        case undecodable(code: String, reason: String)
        /// Something about the account's CDN went wrong (`cdn-…`); it is said, not swallowed.
        case cdn(code: String, reason: String)
    }
    private var eventListeners: [UUID: (Event) -> Void] = [:]
    public func onEvent(_ l: @escaping (Event) -> Void) -> () -> Void {
        let key = UUID()
        lock.withLock { eventListeners[key] = l }
        return { [weak self] in self?.lock.withLock { self?.eventListeners[key] = nil } }
    }
    private func emit(_ e: Event) { lock.withLock { Array(eventListeners.values) }.forEach { $0(e) } }

    // THE GREETING (`helloTo` of the JS client): «this token is this identity». A control frame
    // of the transport, in the clear on purpose: it only carries a PUBLIC key.
    private var tokenPubkeys: [String: String] = [:]
    private var helloSent = Set<String>()
    /// The identity I identified as; the greeting says it.
    public private(set) var myPublickey: String?
    private var encPubs: [String: String] = [:]

    public var closed: String? { lock.lock(); defer { lock.unlock() }; return _closed }

    /// The audience that goes inside `identify`: the proxy URL without trailing slashes.
    public let audience: String

    /// WHICH app this connection is (`vault`, `messenger`…; websocket-proxy ≥ 1.4.0). Every
    /// Dotrino app on a phone speaks with the same key, so the proxy needs to know which one to
    /// ring and whose queued messages to hand over. Routing, not content. `nil`: everything.
    public let app: String?
    /// Where the traffic is counted. A session passes ONE for all its reconnections.
    public let traffic: TrafficStats

    public init(_ urlString: String, app: String? = nil, traffic: TrafficStats = TrafficStats()) throws {
        self.traffic = traffic
        guard let u = URL(string: urlString) else { throw ProxyError("invalid proxy url", code: "bad-url") }
        if let app, app.range(of: "^[a-z0-9][a-z0-9-]{0,31}$", options: .regularExpression) == nil {
            throw ProxyError("app: \"\(app)\" is not a valid app name", code: "bad-app")
        }
        self.app = app
        url = u
        var a = urlString
        while a.hasSuffix("/") { a.removeLast() }
        audience = a
        super.init()
        session = URLSession(configuration: .default, delegate: self, delegateQueue: nil)
    }

    @discardableResult
    public func connect(timeout: TimeInterval = 10) async throws -> String {
        let t = session.webSocketTask(with: url)
        t.maximumMessageSize = 4 * 1024 * 1024
        lock.withLock { ws = t }
        t.resume()
        receive(t)
        ping()
        return try await connected.wait(timeout: timeout, onTimeout: ProxyError("the proxy did not greet in time", code: "timeout"))
    }

    public func onMessage(_ l: @escaping (Incoming) -> Void) -> () -> Void {
        let key = UUID()
        lock.lock(); listeners[key] = l; lock.unlock()
        return { [weak self] in self?.lock.lock(); self?.listeners[key] = nil; self?.lock.unlock() }
    }

    public func close() {
        lock.withLock { () -> LanSignals? in let l = lan; lan = nil; return l }?.stop()
        lock.withLock { turn }?.stop()
        ws?.cancel(with: .normalClosure, reason: nil)
        die("closed by us")
    }

    /// Suspends until this connection dies, and says why.
    public func awaitClosed() async -> String {
        (try? await ended.wait(timeout: 300_000_000 /* ~10 years: no deadline, and it must fit UInt64 in ns */, onTimeout: ProxyError("never", code: "timeout"))) ?? "closed"
    }

    private func die(_ reason: String) {
        lock.lock()
        if _closed != nil { lock.unlock(); return }
        _closed = reason
        let d = direct
        let all = pending.values
        pending.removeAll()
        lock.unlock()
        let e = ProxyError(reason, code: "disconnected")
        ended.finish(.success(reason))
        d?.closeAll()
        connected.finish(.failure(e))
        all.forEach { $0.finish(.failure(e)) }
        // The session holds its delegate (this object) until invalidated: without this every
        // dropped connection would stay in memory.
        session.invalidateAndCancel()
    }

    private func receive(_ t: URLSessionWebSocketTask) {
        t.receive { [weak self] r in
            guard let self else { return }
            switch r {
            case .failure(let e): self.die("transport: \(e.localizedDescription)")
            case .success(let m):
                switch m {
                case .string(let s): self.handle(s)
                case .data(let d): self.handleBinary(d)
                @unknown default: break
                }
                if self.closed == nil { self.receive(t) }
            }
        }
    }

    /// Keeps NATs and the proxy from dropping an idle socket (okhttp's `pingInterval` on Android).
    private func ping() {
        Task { [weak self] in
            while true {
                try? await Task.sleep(nanoseconds: 20_000_000_000)
                guard let self, self.closed == nil, let t = self.ws else { return }
                t.sendPing { e in if let e { self.die("ping: \(e.localizedDescription)") } }
            }
        }
    }

    public func urlSession(_ session: URLSession, webSocketTask: URLSessionWebSocketTask, didCloseWith closeCode: URLSessionWebSocketTask.CloseCode, reason: Data?) {
        die("closed: \(closeCode.rawValue) \(reason.flatMap { String(data: $0, encoding: .utf8) } ?? "")")
    }

    /// A BINARY frame (websocket-proxy ≥ 1.6): the usual header and the `message` raw. The proxy
    /// only sends messages this way; what does not open is dropped and said, never guessed.
    private func handleBinary(_ raw: Data) {
        traffic.frame(incoming: true, bytes: raw.count)
        var inc: Incoming?
        var ack: QueueAck?
        defer { ack?.release() }
        do {
            let (o, body) = try BinPack.decodeFrame(raw)
            guard o["type"]?.string == "message" else { return }
            ack = ackFor(o)
            let from = o["from"]?.string
            let fromPk = o["from_publickey"]?.string
            traffic.peer(incoming: true, path: "proxy", token: from, pubkey: fromPk ?? from.flatMap { f in lock.withLock { tokenPubkeys[f] } }, bytes: body.count)
            cdnNoteSeen(Self.cdnHash(bytes: body), fromPk)
            cdnKeepReceived(text: nil, bytes: body, fromPk)
            inc = try Self.incomingPackage(from: from, fromPubkey: fromPk, body: body, queued: o["queued"]?.bool ?? false, queuedAt: o["queued_at"]?.int)
            inc?.ack = ack
        } catch let e as BinPack.BadPack {
            emit(.undecodable(code: e.code, reason: e.description)); return
        } catch { return }
        guard let inc else { return }
        lock.lock(); let ls = Array(listeners.values); lock.unlock()
        ls.forEach { $0(inc) }
    }

    private func handle(_ text: String) {
        traffic.frame(incoming: true, bytes: utf8Length(text))
        guard let o = try? JSON.parse(text), o.object != nil else { return }
        let type = o["type"]?.string
        let id = o["id"]?.string
        switch type {
        case "connected":
            guard let t = (o["instance"] ?? o["token"])?.string else { die("connected without a token"); return }
            lock.withLock {
                token = t
                node = o["node"]?.string
                caps = o["caps"]?.array?.compactMap(\.string)
            }
            connected.finish(.success(t))
        case "message":
            // The queue's acknowledgement goes after the listeners (or now, if it does not reach them).
            let ack = ackFor(o)
            defer { ack?.release() }
            if case .string(let wire)? = o["message"] {
                cdnNoteSeen(Self.cdnHash(text: wire), o["from_publickey"]?.string)
                cdnKeepReceived(text: wire, bytes: nil, o["from_publickey"]?.string)
            }
            let payload: JSON?
            switch o["message"] {
            case .object?: payload = o["message"]
            case .string(let s)?: payload = (try? JSON.parse(s))?.objectValue
            default: payload = nil
            }
            guard let payload else { return }
            let from = o["from"]?.string
            let fromPk = o["from_publickey"]?.string ?? from.flatMap { f in lock.withLock { tokenPubkeys[f] } }
            traffic.peer(incoming: true, path: "proxy", token: from, pubkey: fromPk,
                         bytes: utf8Length(o["message"]?.string ?? o["message"]?.text ?? ""))
            // The greeting is the transport's: answered here, it never reaches the app.
            if payload["t"]?.string == Self.helloTag {
                if let from = o["from"]?.string { onHello(from, payload) }
                return
            }
            // The account's CDN: the transport's too.
            if payload["t"]?.string == Self.cdnTag {
                onCdn(from: o["from"]?.string, fromPubkey: o["from_publickey"]?.string, payload)
                return
            }
            // The direct road's signalling is a transport control frame: to WebRTC, not the app.
            // With no direct road of its own (a `SealedSession` keeps it), it goes on to the
            // listeners: the session hands it to ITS road. Dropping it here left the session's
            // WebRTC deaf (the `start` and the SDP never arrived) and nothing ever went direct.
            if payload["t"]?.string == rtcTag || payload["t"]?.string == BleWire.tag, let d = lock.withLock({ direct }) {
                if let from = o["from"]?.string { d.handleSignal(from: from, payload) }
                return
            }
            let inc = Incoming(from: o["from"]?.string, fromPubkey: o["from_publickey"]?.string, payload: payload,
                               queued: o["queued"]?.bool ?? false, queuedAt: o["queued_at"]?.int, ack: ack)
            lock.lock(); let ls = Array(listeners.values); lock.unlock()
            ls.forEach { $0(inc) }
        case "disconnected":
            guard let t = o["token"]?.string else { return }
            // The token dies with the connection and is never reused: what it said is forgotten.
            lock.withLock { tokenPubkeys[t] = nil; helloSent.remove(t); tokenSpeaks[t] = nil }
            emit(.peerGone(token: t, channel: o["channel"]?.string))
            if let id, let p = take(id) { p.finish(.success(o)) }
        case "joined":
            if let c = o["channel"]?.string, let t = o["token"]?.string { emit(.joined(channel: c, token: t)) }
        case "left":
            if let c = o["channel"]?.string, let t = o["token"]?.string { emit(.left(channel: c, token: t)) }
        case "message_sent":
            let w: (token: String, at: Date, onGone: () -> Void)? = id.flatMap { i in lock.withLock { tokenWatch.removeValue(forKey: i) } }
            if let w, (o["failed"]?.array ?? []).contains(where: { $0.string == w.token }) {
                lock.withLock { tokenPubkeys[w.token] = nil; helloSent.remove(w.token); tokenSpeaks[w.token] = nil }
                emit(.peerGone(token: w.token, channel: nil))
                w.onGone()
            }
            if let id, let p = take(id) { p.finish(.success(o)) }
        case "error":
            if let id, let p = take(id) {
                p.finish(.failure(ProxyError(o["error"]?.string ?? "proxy error", code: o["code"]?.string ?? "proxy-error")))
            }
        default:
            if let id, let p = take(id) { p.finish(.success(o)) }
        }
    }

    private func take(_ id: String) -> OneShot<JSON>? {
        lock.lock(); defer { lock.unlock() }
        return pending.removeValue(forKey: id)
    }

    private func socket() throws -> URLSessionWebSocketTask {
        if let c = closed { throw ProxyError(c, code: "disconnected") }
        guard let t = ws else { throw ProxyError("not connected", code: "disconnected") }
        return t
    }

    private func send(_ frame: JSON) throws {
        let t = try socket()
        let text = frame.text
        t.send(.string(text)) { [weak self] e in if let e { self?.die("send: \(e.localizedDescription)") } }
        traffic.frame(incoming: false, bytes: utf8Length(text))
        if let msg = frame["message"]?.string { countPeers(frame, utf8Length(msg)) }
    }

    /// A message: `header` is the frame without `message`, `body` the package that goes raw.
    private func sendBinary(_ header: JSON, _ body: Data) throws {
        let t = try socket()
        let frame = BinPack.encodeFrame(header, body)
        t.send(.data(frame)) { [weak self] e in if let e { self?.die("send: \(e.localizedDescription)") } }
        traffic.frame(incoming: false, bytes: frame.count)
        countPeers(header, body.count)
    }

    /// The greeting and the direct road's signalling: the JS client only reads them as text.
    private func isControl(_ payload: JSON) -> Bool {
        let t = payload["t"]?.string
        return t == Self.helloTag || t == Self.cdnTag || t == rtcTag || t == BleWire.tag
    }

    /// A payload to the proxy: control frames as text, everything else as its package.
    private func sendPayload(_ header: [String: JSON], _ payload: JSON) throws {
        if isControl(payload) {
            var f = header; f["message"] = .string(payload.text)
            try send(.object(f))
        } else { try sendBinary(.object(header), BinPack.pack(payload)) }
    }

    /// Whom a message that left through the proxy was for, and how big it was.
    private func countPeers(_ frame: JSON, _ n: Int) {
        for t in frame["to"]?.array?.compactMap(\.string) ?? [] {
            traffic.peer(incoming: false, path: "proxy", token: t, pubkey: lock.withLock { tokenPubkeys[t] }, bytes: n)
        }
        for k in frame["to_publickey"]?.array?.compactMap(\.string) ?? [] {
            traffic.peer(incoming: false, path: "proxy", token: nil, pubkey: k, bytes: n)
        }
    }

    /// A request with an `id` whose answer comes back with the same `id`.
    @discardableResult
    private func request(_ frame: [String: JSON], timeout: TimeInterval = 10) async throws -> JSON {
        let p = OneShot<JSON>()
        let id: String = lock.withLock {
            let id = "req_\(nextId)"; nextId += 1
            pending[id] = p
            return id
        }
        defer { _ = take(id) }
        var f = frame
        f["id"] = .string(id)
        try send(.object(f))
        return try await p.wait(timeout: timeout, onTimeout: ProxyError("the proxy did not answer \(frame["type"]?.string ?? "")", code: "timeout"))
    }

    /// Binds this connection to my key: messages written to it arrive here live, and what was
    /// queued while I was away gets delivered. The token is the challenge of this connection
    /// and goes inside what is signed; `aud` says who it is meant for.
    public func identify(_ keys: DeviceKeys) async throws {
        try await identifyAs(keys.publickey) { try keys.sign(Canonical.stringify($0)) }
    }

    /// `identifyAs` of the JS client: [publickey] signs, with [sign], that it is behind this
    /// connection. A profile signs through its own policy ([Profile.signData]).
    public func identifyAs(_ publickey: String, sign: (JSON) throws -> String) async throws {
        guard let t = token else { throw ProxyError("identify before connecting", code: "disconnected") }
        let data: JSON = ["op": "identify", "aud": .string(audience), "publickey": .string(publickey),
                          "token": .string(t), "ts": .int(nowMs())]
        var msg: [String: JSON] = ["type": "identify", "data": data, "signature": .string(try sign(data))]
        if let app { msg["app"] = .string(app) }
        // What comes from the queue is acknowledged once it reached the app (proxy ≥ 1.16.0).
        msg["queueAck"] = .bool(true)
        try await request(msg)
        lock.withLock { myPublickey = publickey }
        // The queue was handed over on identifying; NOW ask the account's other devices what they
        // keep for me (docs/cdn-de-la-cuenta.md), so what came from the queue already counts as had.
        if lock.withLock({ accountMembers }) != nil {
            Task { [weak self] in
                do { try await self?.cdnAsk() } catch { self?.emit(.cdn(code: "cdn-ask-failed", reason: "\(error)")) }
            }
        }
    }

    // MARK: the account's CDN (`@dotrino/proxy-client` docs/cdn-de-la-cuenta.md)
    //
    // A device that is always on (the terminal, the vault) keeps for 7 days what it sends sealed by
    // pubkey. This side ASKS: on identifying, and 30 s after something arrives from a device of the
    // account (that confirms what I have and brings what got lost on the way). And it KEEPS, in memory
    // (`Cdn`), what arrives sealed also for another device of the account (0.70.0): two apps open are
    // the CDN of each other. What it keeps it hands over inside an `item`, with who sent it.

    private var _accountMembers: (@Sendable () async throws -> [LanSignals.Member])?
    private let cdnStore = Cdn.Store()

    /// THE DIRECT ROAD for the CDN (proxy-client 0.68.0: the CDN goes by the ladder too). Set by
    /// `SealedSession`, which keeps the direct road: whether a token has an open channel, and
    /// sending a CDN message over it (false = there is none; it goes by the proxy).
    public struct CdnDirect: Sendable {
        public let isOpen: @Sendable (String) -> Bool
        public let send: @Sendable (String, JSON) -> Bool
        public init(isOpen: @escaping @Sendable (String) -> Bool, send: @escaping @Sendable (String, JSON) -> Bool) { self.isOpen = isOpen; self.send = send }
    }
    private var _cdnDirect: CdnDirect?
    public var cdnDirect: CdnDirect? {
        get { lock.withLock { _cdnDirect } }
        set { lock.withLock { _cdnDirect = newValue } }
    }
    private var cdnFoundAt: [String: Int64] = [:]

    /// The token of `pubkey` with an open direct channel, if any.
    private func cdnDirectToken(_ pubkey: String) -> String? {
        guard let d = cdnDirect else { return nil }
        let pairs = lock.withLock { tokenPubkeys }
        return pairs.first { Delegation.samePubkey($0.value, pubkey) && d.isOpen($0.key) }?.key
    }

    /// A CDN message to `token`: over its open direct channel if there is one, else through the proxy.
    private func cdnToToken(_ token: String, _ msg: JSON) throws {
        if let d = cdnDirect, d.isOpen(token), d.send(token, msg) { return }
        try sendTo([token], msg)
    }

    /// What arrived over a DIRECT channel, before it reaches the app: a CDN message is the
    /// transport's (handled here, true); anything else counts as received and is kept for my other
    /// devices if it is also for them (false: on to the app).
    public func cdnFromDirect(from: String, text: String?, bytes: Data?, payload: JSON?) -> Bool {
        let fpk = pubkeyOfToken(from)
        if let payload, payload["t"]?.string == Self.cdnTag { onCdn(from: from, fromPubkey: fpk, payload); return true }
        guard accountMembers != nil else { return false }
        if let text { cdnNoteSeen(Self.cdnHash(text: text), fpk); cdnKeepReceived(text: text, bytes: nil, fpk) }
        else if let bytes { cdnNoteSeen(Self.cdnHash(bytes: bytes), fpk); cdnKeepReceived(text: nil, bytes: bytes, fpk) }
        return false
    }

    /// A device of my account just showed up nearby (its `hi` on the local network, sealed with its
    /// key): ask it NOW what it keeps for me. Its `hi` repeats, so at most once a minute.
    public func cdnAskFound(_ pub: String) {
        guard let members = accountMembers, let me = lock.withLock({ myPublickey }), !Delegation.samePubkey(pub, me) else { return }
        let k = Cdn.recipientKey(pub), now = Int64(Date().timeIntervalSince1970 * 1000)
        let go: Bool = lock.withLock {
            if let before = cdnFoundAt[k], now - before < 60_000 { return false }
            cdnFoundAt[k] = now; return true
        }
        guard go else { return }
        Task { [weak self] in
            guard let self else { return }
            do { if try await members().contains(where: { Delegation.samePubkey($0.pub, pub) }) { try await self.cdnAsk([pub]) } }
            catch { self.emit(.cdn(code: "cdn-ask-failed", reason: "\(error)")) }
        }
    }
    /// The other devices of my account (the acta's, as in «Your devices»), with their encryption key.
    public var accountMembers: (@Sendable () async throws -> [LanSignals.Member])? {
        get { lock.withLock { _accountMembers } }
        set { lock.withLock { _accountMembers = newValue } }
    }
    private var cdnSeen: [String] = []
    private var cdnSeenSet = Set<String>()
    private var cdnAskSoon = Set<String>()

    private func cdnNoteSeen(_ h: String, _ fromPubkey: String?) {
        let members: (@Sendable () async throws -> [LanSignals.Member])? = lock.withLock {
            if cdnSeenSet.insert(h).inserted {
                cdnSeen.append(h)
                if cdnSeen.count > Self.cdnSeenMax { cdnSeenSet.remove(cdnSeen.removeFirst()) }
            }
            return _accountMembers
        }
        guard let members, let pk = fromPubkey, !pk.isEmpty, lock.withLock({ cdnAskSoon.insert(pk).inserted }) else { return }
        Task { [weak self] in
            try? await Task.sleep(nanoseconds: Self.cdnConfirmNs)
            guard let self else { return }
            _ = self.lock.withLock { self.cdnAskSoon.remove(pk) }
            do { if try await members().contains(where: { Delegation.samePubkey($0.pub, pk) }) { try await self.cdnAsk([pk]) } }
            catch { self.emit(.cdn(code: "cdn-ask-failed", reason: "\(error)")) }
        }
    }

    /// A CDN control message by key: as text, live only (if that device is not there, nothing waits).
    private func cdnByPubkey(_ to: String, _ msg: JSON, toApp: String?) throws {
        try sendPayload(["to_publickey": [.string(to)], "ephemeral": true, "app": .string(toApp ?? Self.cdnApp)], msg)
    }

    /// ASK the account's devices (or `pubs`) what they keep for me.
    public func cdnAsk(_ pubs: [String]? = nil) async throws {
        guard let me = lock.withLock({ myPublickey }) else { throw ProxyError("cdnAsk: identify first", code: "not-identified") }
        let list: [String]
        if let pubs { list = pubs } else if let m = accountMembers { list = try await m().map(\.pub) } else { list = [] }
        for pub in list where !Delegation.samePubkey(pub, me) {
            let ask: JSON = ["t": .string(Self.cdnTag), "op": "ask", "app": app.map { .string($0) } ?? .null]
            if let t = cdnDirectToken(pub) { try cdnToToken(t, ask) } else { try cdnByPubkey(pub, ask, toApp: app) }
        }
    }

    /// KEEP what arrived (`text` or `bytes`, as it came) for the account's devices it is also sealed
    /// for: only those whose encryption key is in the envelope's `wrap`, never for the one that sent
    /// it. Behind the scenes: the message already reached the app.
    private func cdnKeepReceived(text: String?, bytes: Data?, _ fromPubkey: String?) {
        guard let members = accountMembers, let pk = fromPubkey, !pk.isEmpty else { return }
        guard let size = text.map({ $0.utf8.count }) ?? bytes?.count, size <= Cdn.relayMaxBytes else { return }
        guard let wrapped = text.map({ Cdn.sealedFor(text: $0) }) ?? bytes.map({ Cdn.sealedFor(bytes: $0) }), let wrapped else { return }
        let ts = Int64(Date().timeIntervalSince1970 * 1000)
        let myApp = app
        Task { [weak self] in
            guard let self else { return }
            do {
                let to = try await members().filter { m in
                    !Delegation.samePubkey(m.pub, pk) && ((try? Cdn.wrapKeyOf(m.encPub)).map { wrapped.contains($0) } ?? false)
                }
                guard !to.isEmpty else { return }
                let h = text.map { Self.cdnHash(text: $0) } ?? Self.cdnHash(bytes: bytes ?? Data())
                for m in to {
                    self.cdnStore.put(Cdn.Kept(h: h, to: Cdn.recipientKey(m.pub), app: myApp, ts: ts, text: text, bytes: bytes, from: pk))
                }
            } catch { self.emit(.cdn(code: "cdn-keep-failed", reason: "\(error)")) }
        }
    }

    /// Back to whoever asked, BY THE LADDER: to its token over the open direct channel or the proxy;
    /// between two federated proxies there is no token: the direct channel with that key, or its key.
    private func cdnBack(_ from: String?, _ pk: String, _ msg: JSON, toApp: String?) throws {
        if let t = from ?? cdnDirectToken(pk) { try cdnToToken(t, msg) } else { try cdnByPubkey(pk, msg, toApp: toApp) }
    }

    private static func cdnHashes(_ v: JSON?) -> [String]? {
        guard let raw = v?.array else { return nil }
        let l = raw.compactMap(\.string)
        guard raw.count == l.count, l.count <= cdnMaxHashes,
              l.allSatisfy({ $0.count == 32 && $0.allSatisfy { "0123456789abcdef".contains($0) } }) else { return nil }
        return l
    }

    /// What arrives from the CDN. `ask`: what I keep for whoever asks (the proxy says who, signed).
    /// `offer`, only from a device of my account: `want` what I did not get, `have` what I did.
    /// `reply`: what it has is forgotten, what it lacks is handed over. `item`: what another device of
    /// my account kept for me, to the listeners with who sent it.
    private func onCdn(from: String?, fromPubkey: String?, _ msg: JSON) {
        guard let pk = fromPubkey, !pk.isEmpty else { emit(.cdn(code: "cdn-no-sender", reason: "")); return }
        guard let members = accountMembers else { return }
        let op = msg["op"]?.string
        Task { [weak self] in
            guard let self else { return }
            do {
                switch op {
                case "ask":
                    let askApp = msg["app"]?.string
                    let hs = self.cdnStore.list(Cdn.recipientKey(pk), app: askApp)
                    for start in stride(from: 0, to: hs.count, by: Self.cdnMaxHashes) {
                        let part = hs[start..<min(start + Self.cdnMaxHashes, hs.count)]
                        try self.cdnBack(from, pk, ["t": .string(Self.cdnTag), "op": "offer", "h": .array(part.map { .string($0) })], toApp: askApp)
                    }
                case "offer":
                    guard let hashes = Self.cdnHashes(msg["h"]) else { self.emit(.cdn(code: "cdn-bad-offer", reason: "")); return }
                    guard try await members().contains(where: { Delegation.samePubkey($0.pub, pk) }) else {
                        self.emit(.cdn(code: "cdn-not-my-device", reason: "")); return
                    }
                    let seen = self.lock.withLock { self.cdnSeenSet }
                    try self.cdnBack(from, pk, ["t": .string(Self.cdnTag), "op": "reply",
                                                "want": .array(hashes.filter { !seen.contains($0) }.map { .string($0) }),
                                                "have": .array(hashes.filter { seen.contains($0) }.map { .string($0) })], toApp: self.app)
                case "reply":
                    guard let want = Self.cdnHashes(msg["want"]), let have = Self.cdnHashes(msg["have"]) else {
                        self.emit(.cdn(code: "cdn-bad-reply", reason: "")); return
                    }
                    let to = Cdn.recipientKey(pk)
                    self.cdnStore.drop(to, have)
                    for h in want {
                        guard let k = self.cdnStore.get(to, h) else { continue }
                        var item: [String: JSON] = ["t": .string(Self.cdnTag), "op": "item", "from": .string(k.from), "app": k.app.map { .string($0) } ?? .null]
                        if let t = k.text { item["w"] = .string(t) } else { item["b"] = .string(BleWire.b64u(k.bytes ?? Data())) }
                        try self.cdnBack(from, pk, .object(item), toApp: k.app)
                    }
                case "item":
                    guard try await members().contains(where: { Delegation.samePubkey($0.pub, pk) }) else {
                        self.emit(.cdn(code: "cdn-not-my-device", reason: "")); return
                    }
                    guard let sender = msg["from"]?.string, !sender.isEmpty else { self.emit(.cdn(code: "cdn-bad-item", reason: "")); return }
                    let w = msg["w"]?.string
                    var bytes: Data? = nil
                    if w == nil {
                        guard let b = msg["b"]?.string, let d = try? BleWire.unb64u(b) else { self.emit(.cdn(code: "cdn-bad-item", reason: "")); return }
                        bytes = d
                    }
                    let h = w.map { Self.cdnHash(text: $0) } ?? Self.cdnHash(bytes: bytes ?? Data())
                    let fresh: Bool = self.lock.withLock {
                        guard self.cdnSeenSet.insert(h).inserted else { return false }
                        self.cdnSeen.append(h)
                        if self.cdnSeen.count > Self.cdnSeenMax { self.cdnSeenSet.remove(self.cdnSeen.removeFirst()) }
                        return true
                    }
                    guard fresh else { return }
                    let inc: Incoming
                    if let w {
                        guard let payload = (try? JSON.parse(w))?.objectValue else { self.emit(.cdn(code: "cdn-bad-item", reason: "")); return }
                        inc = Incoming(from: nil, fromPubkey: sender, payload: payload, queued: true, queuedAt: nil, via: "cdn")
                    } else {
                        do {
                            guard let i = try Self.incomingPackage(from: nil, fromPubkey: sender, body: bytes ?? Data(), queued: true, via: "cdn") else { return }
                            inc = i
                        } catch let e as BinPack.BadPack { self.emit(.undecodable(code: e.code, reason: e.description)); return }
                    }
                    self.lock.lock(); let ls = Array(self.listeners.values); self.lock.unlock()
                    ls.forEach { $0(inc) }
                default:
                    self.emit(.cdn(code: "cdn-unknown-op", reason: op ?? ""))
                }
            } catch { self.emit(.cdn(code: "cdn-failed", reason: "\(error)")) }
        }
    }

    // MARK: the greeting

    public func helloTo(_ to: String) throws {
        guard let me = lock.withLock({ myPublickey }) else { throw ProxyError("helloTo: identify first", code: "not-identified") }
        if to == token { return }
        _ = lock.withLock { helloSent.insert(to) }
        try sendTo([to], ["t": .string(Self.helloTag), "publickey": .string(me), "speaks": .array(Self.speaks.map { .string($0) })])
    }

    /// WHERE IS `pubkey` CONNECTED NOW: its token, or nil if it does not answer in `timeout`.
    /// `locate` of the JS client (≥ 0.50.0): a greeting with `ask` goes to that key, real time
    /// only (`ephemeral`: nothing waits in the queue and nothing rings), to its app `app`; its
    /// answer is its own greeting, which says its token. Identify first: a greeting with no
    /// identity says nothing. Whoever is found can then go direct (send to the TOKEN).
    public func locate(_ pubkey: String, app: String? = nil, timeout: TimeInterval = 6) async throws -> String? {
        guard let me = lock.withLock({ myPublickey }) else { throw ProxyError("locate: identify first", code: "not-identified") }
        let found = OneShot<String?>()
        let off = onEvent { e in
            if case .peerIdentity(let token, let pk) = e, Delegation.samePubkey(pk, pubkey) { found.finish(.success(token)) }
        }
        defer { off() }
        var header: [String: JSON] = ["to_publickey": [.string(pubkey)], "ephemeral": true]
        if let app { header["app"] = .string(app) }
        try sendPayload(header, ["t": .string(Self.helloTag), "publickey": .string(me),
                                 "speaks": .array(Self.speaks.map { .string($0) }), "ask": true])
        do { return try await found.wait(timeout: timeout, onTimeout: ProxyError("locate: no answer", code: "timeout")) }
        catch let e as ProxyError where e.code == "timeout" { return nil }
    }

    private var tokenSpeaks: [String: Set<String>] = [:]

    /// Whether the connection behind `token` said it understands `feature` in its greeting; nil: it has not greeted.
    public func speaks(_ token: String, _ feature: String = "binary") -> Bool? {
        lock.withLock { tokenSpeaks[token]?.contains(feature) }
    }

    /// Whose this token is, if someone said it.
    public func pubkeyOfToken(_ t: String) -> String? { lock.withLock { tokenPubkeys[t] } }

    // MARK: the direct road for a BARE connection (0.28.0)
    //
    // The transport always prefers the most direct road (CLAUDE.md, 2026-09-03): WebRTC direct,
    // WebRTC through TURN, and the proxy last. `SealedSession` has this for its own; a connection
    // used on its own (the terminal's, which carries `RemoteAgent` sessions) gets it here, the
    // same way: plug the road in, send BY TOKEN, and the first message opens the channel underneath.

    /// THE WEBRTC SIGNALS GO OVER THE LOCAL NETWORK when the other end is a member of the record
    /// on the same network (proxy-client 0.59.0, `docs/senales-locales.md`): the negotiation does
    /// not touch the proxy. Anyone else, or a member elsewhere, still goes through the proxy.
    /// Throws `no-lan` when this network has no UDP; then nothing changes.
    public func enableLanSignals(keys: DeviceKeys, members: @escaping @Sendable () async -> [LanSignals.Member]) throws {
        let l = LanSignals(myPub: keys.publickey, keys: keys, members: members, myToken: { [weak self] in self?.token }, app: app,
                           onSignal: { [weak self] _, fromToken, body in
                               guard let self, let fromToken else { return }
                               self.lock.withLock { self.direct }?.handleSignal(from: fromToken, body)
                           })
        try l.start()
        lock.withLock { () -> LanSignals? in let old = lan; lan = l; return old }?.stop()
    }

    /// Plugs in the direct road (`DotrinoNativeWebRTC`). What `sendToOrUpgrade` sends by token
    /// prefers an open channel; what arrives through one is delivered like a proxy message.
    public func useDirect(_ d: DirectTransport) {
        lock.withLock { direct = d }
        d.bind(
            selfToken: { [weak self] in self?.token },
            signalSend: { [weak self] to, msg in
                guard let self else { return }
                // A member on this network gets its signals by UDP; the rest, through the proxy.
                if self.lock.withLock({ self.lan })?.sendSignal(to, msg) != true { try? self.sendTo([to], msg) }
            },
            deliver: { [weak self, weak d] from, text in
                guard let self else { return }
                self.traffic.peer(incoming: true, path: d?.route(from) ?? "webrtc", token: from, pubkey: self.pubkeyOfToken(from), bytes: utf8Length(text))
                guard let payload = try? JSON.parse(text), payload.object != nil else { return }
                var inc = Incoming(from: from, fromPubkey: self.pubkeyOfToken(from), payload: payload)
                inc.via = Self.directVia(d?.route(from))
                self.lock.lock(); let ls = Array(self.listeners.values); self.lock.unlock()
                ls.forEach { $0(inc) }
            },
            deliverBinary: { [weak self, weak d] from, data in
                guard let self else { return }
                self.traffic.peer(incoming: true, path: d?.route(from) ?? "webrtc", token: from, pubkey: self.pubkeyOfToken(from), bytes: data.count)
                let inc: Incoming?
                do { inc = try Self.incomingPackage(from: from, fromPubkey: self.pubkeyOfToken(from), body: data, via: Self.directVia(d?.route(from))) }
                catch let e as BinPack.BadPack { self.emit(.undecodable(code: e.code, reason: e.description)); return }
                catch { return }
                guard let inc else { return }
                self.lock.lock(); let ls = Array(self.listeners.values); self.lock.unlock()
                ls.forEach { $0(inc) }
            })
    }

    /// Whether a direct road is plugged in.
    public var hasDirect: Bool { lock.withLock { direct != nil } }

    /// Where `token` goes NOW (`direct` / `turn` / `webrtc` / `connecting` / `failed`), or nil: the proxy.
    public func routeOf(_ token: String) -> String? { lock.withLock { direct }?.route(token) }

    /// To ONE token by the best road there is NOW: the open channel, or the proxy — and, knowing
    /// whose the token is, a dead token (they restarted) sends the same thing by pubkey, to the
    /// queue. Then it tries to go direct for the next one, without waiting for anybody. The
    /// `sendToOrQueue` of the JS client.
    public func sendToOrUpgrade(_ token: String, _ payload: JSON, peerPubkey: String? = nil) throws {
        try sendToOrUpgrade(token, body: BinPack.pack(payload), peerPubkey: peerPubkey)
    }

    /// The same with a package already made (a binary sealed envelope).
    public func sendToOrUpgrade(_ token: String, body: Data, peerPubkey: String? = nil) throws {
        let d = lock.withLock { direct }
        if let d, d.sendBinary(token, body) {
            traffic.peer(incoming: false, path: d.route(token) ?? "webrtc", token: token, pubkey: peerPubkey ?? pubkeyOfToken(token), bytes: body.count)
            return
        }
        // A bare connection does not split in parts nor has a mailbox: more than one part needs
        // the direct channel open first, or a `SealedSession` (which goes in parts by the proxy).
        if body.count > Mailbox.proxyPartBytes { d?.upgrade(token); throw Mailbox.MailboxError("\(body.count) bytes: a bare connection does not split in parts; use a SealedSession, or open the direct channel first", code: "needs-direct-or-config") }
        if let pk = peerPubkey { try sendToOrElse(token, body: body) { [weak self] in guard let self else { return }; try? self.sendByPubkey(pk, body: body, toApp: self.app) } }
        else { try sendTo([token], body: body) }
        d?.upgrade(token)
    }

    /// TURN for the direct road: the PROFILE'S (`ProfileTransport.Turn` over `source`, usually a
    /// `ProfileTransport.VaultSource`), renewed by itself until `close`. Call after `identifyAs`;
    /// without a direct road it does nothing. There is no public TURN any more (transport design §1).
    public func enableTurn(_ source: ProfileTransport.Source, onWarn: @escaping (String, Error?) -> Void = { _, _ in }) {
        guard let d = lock.withLock({ direct }) else { return }
        let t = ProfileTransport.Turn(source: source, onWarn: onWarn)
        lock.withLock { turn?.stop(); turn = t }
        t.start(d)
    }

    /// THE PROFILE'S TURN, the short way: a `ProfileTransport.VaultSource` over this same connection
    /// (identify it first). False if this phone is not paired with a vault: no TURN, direct only.
    @discardableResult
    public func enableTurn(profile: Profile, onWarn: @escaping (String, Error?) -> Void = { _, _ in }) -> Bool {
        guard let vault = profile.vaultClient(self, id: "turn") else { return false }
        enableTurn(ProfileTransport.VaultSource(vault: vault, who: profile.vault?.deviceId ?? "device"), onWarn: onWarn)
        return true
    }

    private func onHello(_ from: String, _ msg: JSON) {
        guard let pk = msg["publickey"]?.string, !pk.isEmpty else { return }
        let (ok, answer): (Bool, Bool) = lock.withLock {
            // A TOKEN DOES NOT CHANGE OWNER: a second greeting with another identity is ignored.
            if let before = tokenPubkeys[from], !Delegation.samePubkey(before, pk) { return (false, false) }
            tokenPubkeys[from] = pk
            tokenSpeaks[from] = Set((msg["speaks"]?.array ?? []).prefix(32).compactMap(\.string))
            // Once, so it does not bounce forever; unless it asks (`ask`, from `locate` of the JS
            // client ≥ 0.50.0): whoever looks for where I am needs the answer even if I had greeted
            // it before. The answer carries no `ask`, so it does not bounce either.
            let asks = msg["ask"]?.bool == true
            return (true, (!helloSent.contains(from) || asks) && myPublickey != nil)
        }
        guard ok else { return }
        if answer { try? helloTo(from) }
        emit(.peerIdentity(token: from, publickey: pk))
    }

    // MARK: by token and in channels

    /// A message to connection tokens, `{ to, message }` like `_proxySendOne` of the JS client.
    public func sendTo(_ tokens: [String], _ payload: JSON) throws {
        try sendPayload(["to": .array(tokens.map { .string($0) })], payload)
    }

    /// The same with a package already made (a binary sealed envelope).
    public func sendTo(_ tokens: [String], body: Data) throws {
        try sendBinary(["to": .array(tokens.map { .string($0) })], body)
    }

    /// `sendTo` for ONE token, but a dead token does not swallow the message. A token is a
    /// connection: when the other side restarts its app it stops existing, and the proxy answers
    /// `message_sent` with it in `failed` (it only answers when something fails). Then `onGone`
    /// runs — the caller sends the same thing by pubkey, to the queue — and `.peerGone` is
    /// emitted. The same as `sendToOrElse` in Kotlin and `sendSealedTo` in proxy-client 0.26.
    public func sendToOrElse(_ token: String, _ payload: JSON, onGone: @escaping () -> Void) throws {
        try sendToOrElse(token, body: BinPack.pack(payload), onGone: onGone)
    }

    /// The same with a package already made (a binary sealed envelope).
    public func sendToOrElse(_ token: String, body: Data, onGone: @escaping () -> Void) throws {
        let id: String = lock.withLock {
            let now = Date()
            tokenWatch = tokenWatch.filter { now.timeIntervalSince($0.value.at) < 15 }
            let id = "msg_\(nextId)"; nextId += 1
            tokenWatch[id] = (token, now, onGone)
            return id
        }
        do {
            try sendBinary(["to": .array([.string(token)]), "id": .string(id)], body)
        } catch {
            _ = lock.withLock { tokenWatch.removeValue(forKey: id) }
            throw error
        }
    }

    /// `buildSignedChannel`: the entry is signed by the TRANSPORT key of this app, not the identity.
    private func signedChannel(_ name: String, _ transport: DeviceKeys) throws -> JSON {
        let data: JSON = ["name": .string(name), "publickey": .string(transport.publickey)]
        return ["data": data, "signature": .string(try transport.sign(Canonical.stringify(data)))]
    }

    public func publish(_ channel: String, transport: DeviceKeys) async throws {
        try await request(["type": "publish", "channel": try signedChannel(channel, transport)])
    }

    public func unpublish(_ channel: String, transport: DeviceKeys) async throws {
        try await request(["type": "unpublish", "channel": try signedChannel(channel, transport)])
    }

    // MARK: encryption keys

    /// ANNOUNCE MY ENCRYPTION KEY, signed by the identity I identified as (`encpub.js`).
    public func announceEncPub(_ publickey: String, _ encPub: String, sign: (JSON) throws -> String) async throws {
        let data: JSON = ["v": 1, "op": "encpub", "aud": "dotrino:encpub", "publickey": .string(publickey),
                          "encpub": .string(encPub), "ts": .int(nowMs())]
        try await request(["type": "encpub", "data": data, "signature": .string(try sign(data))])
        lock.withLock { encPubs[publickey] = encPub }
    }

    /// THE ENCRYPTION KEY OF AN IDENTITY, verified against that identity — or it throws with
    /// `no-encpub`, `encpub-unverified` or `no-encpub-support`. Never nil, never «send anyway».
    public func encPubOf(_ publickey: String) async throws -> String {
        if let k = lock.withLock({ encPubs[publickey] }) { return k }
        if let c = caps, !c.contains("encpub") { throw ProxyError("this proxy does not serve encryption keys", code: "no-encpub-support") }
        let res = try await request(["type": "enc-lookup", "publickeys": [.string(publickey)]])
        guard let st = res["keys"]?.array?.first(where: { Delegation.samePubkey($0["data"]?["publickey"]?.string, publickey) }) else {
            throw ProxyError("no encryption key announced for that identity", code: "no-encpub")
        }
        guard let data = st["data"], let sig = st["signature"]?.string,
              data["v"]?.int == 1, data["op"]?.string == "encpub", data["aud"]?.string == "dotrino:encpub",
              let pk = data["publickey"]?.string, Delegation.samePubkey(pk, publickey),
              let enc = data["encpub"]?.string, (try? JSON.parse(enc))?["crv"]?.string == "P-256"
        else { throw ProxyError("encpub statement: malformed or for another identity", code: "encpub-unverified") }
        guard Crypto.verify(publickey: pk, data: data, signature: sig) else {
            throw ProxyError("encpub statement: bad signature — the key is not bound to that identity", code: "encpub-unverified")
        }
        lock.withLock { encPubs[publickey] = enc }
        return enc
    }

    /// The account's latest records the proxy keeps (`acta-get`, websocket-proxy ≥ 1.10.0), newer
    /// than [sinceSeq]. Not trusted as they come: the caller verifies them (`Acta.verify`).
    public func getActas(_ profileId: String, sinceSeq: Int64? = nil) async throws -> [JSON] {
        if let c = caps, !c.contains("acta-cache") { throw ProxyError("this proxy does not keep records", code: "no-acta-cache") }
        var f: [String: JSON] = ["type": "acta-get", "profileId": .string(profileId)]
        if let sinceSeq { f["sinceSeq"] = .int(sinceSeq) }
        let res = try await request(f)
        return (res["actas"]?.array ?? []).filter { $0.object != nil }
    }

    /// A directed message to a key, as its package in a binary frame. [quiet]: queued the same,
    /// but the proxy does not ring their phone.
    /// [ephemeral]: REAL TIME only — if they are not connected it is neither queued nor rung (a presence probe).
    public func sendByPubkey(_ to: String, _ payload: JSON, quiet: Bool = false, toApp: String? = nil, ephemeral: Bool = false) throws {
        try sendByPubkey(to, body: BinPack.pack(payload), quiet: quiet, toApp: toApp, ephemeral: ephemeral)
    }

    /// The same with a package already made (a binary sealed envelope).
    public func sendByPubkey(_ to: String, body: Data, quiet: Bool = false, toApp: String? = nil, ephemeral: Bool = false) throws {
        var f: [String: JSON] = ["to_publickey": [.string(to)]]
        if quiet { f["quiet"] = true }
        if ephemeral { f["ephemeral"] = true }
        // WHICH app of theirs it is for: the proxy rings and hands it only to that app.
        if let toApp { f["app"] = .string(toApp) }
        try sendBinary(.object(f), body)
    }

    // MARK: TURN

    /// `getTurnCredentials` of the JS client: temporary ICE servers for the direct road.
    /// Empty when the proxy has no TURN.
    /// This phone's APNs token under `publickey`, signed by whoever this connection identified
    /// as (a PROFILE signs through its own policy): the proxy rings the phone — an alert with no
    /// content, the text comes from the app's own strings — when something is queued for that
    /// identity. `topic` is the bundle id; `env` is `sandbox` (Xcode builds) or `production`
    /// (TestFlight, App Store). `account`: the phone's local id of that profile; it comes back in
    /// the ring, so a phone with several accounts knows which one got the message (proxy ≥ 1.15.0).
    /// The same as `registerPushTokenAs` in Android, with APNs.
    public func registerApnsTokenAs(_ publickey: String, token: String, topic: String, env: String, account: String? = nil, sign: (JSON) throws -> String) async throws {
        var s: [String: JSON] = ["kind": "apns", "token": .string(token), "topic": .string(topic), "env": .string(env)]
        if let account { s["account"] = .string(account) }
        let sub = JSON.object(s)
        var d: [String: JSON] = ["op": "push-subscribe", "publickey": .string(publickey), "subscription": .string(try Canonical.stringify(sub)), "ts": .int(nowMs())]
        if let app { d["app"] = .string(app) }   // inside what is signed: which app gets the ring
        let data = JSON.object(d)
        try await request(["type": "push-subscribe", "data": data, "signature": .string(try sign(data))])
    }

    /// `push-prune`: this phone's push token says which identities it STILL has, and the proxy
    /// drops its other subscriptions (of this app). It is how an account that was removed stops
    /// ringing: its key went with it, so nothing can sign a `push-unsubscribe` any more. Not
    /// signed — knowing the token is what allows it, and all it does is stop ringing that token.
    /// Returns how many subscriptions the proxy dropped.
    @discardableResult
    public func prunePush(token: String, keep: [String]) async throws -> Int {
        var f: [String: JSON] = ["type": "push-prune", "target": .string(token), "keep": .array(keep.map { .string($0) })]
        if let app { f["app"] = .string(app) }
        let res = try await request(f)
        guard res["type"]?.string == "push-pruned" else {
            throw ProxyError(res["error"]?.string ?? "the proxy did not prune", code: res["code"]?.string ?? "push-prune-failed")
        }
        return res["removed"]?.int.map(Int.init) ?? 0
    }

    // MARK: the short code people read out

    public struct PairingCode: Sendable {
        public let code: String; public let expiresAt: Int64
        public init(code: String, expiresAt: Int64) { self.code = code; self.expiresAt = expiresAt }
    }

    /// `requestPairingCode`: 6 characters pointing to THIS connection; they expire in minutes
    /// and burn when used.
    public func requestPairingCode(ttlMs: Int64? = nil) async throws -> PairingCode {
        var f: [String: JSON] = ["type": "pair-code"]
        if let ttlMs { f["ttlMs"] = .int(ttlMs) }
        let res = try await request(f)
        guard let code = res["code"]?.string else { throw ProxyError("pair-code: no code in the answer", code: "pair-code-failed") }
        return PairingCode(code: code, expiresAt: res["expiresAt"]?.int ?? 0)
    }

    /// `redeemPairingCode`: the token behind someone's code. It does NOT say whose it is — ask
    /// with `helloTo` and wait for `.peerIdentity`. Throws `pair-invalid` for a bad code.
    public func redeemPairingCode(_ code: String) async throws -> String {
        let res = try await request(["type": "pair-redeem", "code": .string(code)])
        guard res["ok"]?.bool == true, let instance = res["instance"]?.string else {
            throw ProxyError(res["error"]?.string ?? "that code is not valid", code: "pair-invalid")
        }
        return instance
    }
}

/// A BARE connection shows its traffic in the topbar too (0.27.0), with the road each token goes
/// by (0.28.0: `useDirect`). The app registers it with `DotrinoNetwork` once it is identified,
/// and unregisters it when it closes — `SealedSession` does that by itself for its own.
extension ProxyConnection: DotrinoNetwork.Source {
    public func networkStats() -> NetworkStats {
        let (proxy, peers) = traffic.snapshot(routeOf: { self.routeOf($0) }, pubkeyOf: { self.pubkeyOfToken($0) })
        return NetworkStats(url: url.absoluteString, app: app, node: node, token: token, connected: closed == nil && token != nil,
                            since: traffic.since, proxy: proxy, peers: peers)
    }
}
