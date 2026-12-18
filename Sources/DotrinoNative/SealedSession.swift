import Foundation

/// A connection to the proxy that STAYS UP and where EVERYTHING GOES SEALED — and binary: a
/// binary sealed envelope (`IdentitySealing.sealBinary`) in a binary frame. The native
/// counterpart of `WebSocketProxyClient` with `requireSealed: true`. Same piece as
/// `SealedSession.kt`: reconnects, re-identifies and re-announces its key every time; moves to
/// the next proxy after `failsBeforeFailover` failures; drops what arrives unsealed; delivers
/// what arrives sealed with `senderEncPub`, the key that sealed it.
public final class SealedSession: DotrinoNetwork.Source, @unchecked Sendable {
    public static let failsBeforeFailover = 3
    private static let maxBackoff: TimeInterval = 30

    public struct SessionError: Error, CustomStringConvertible {
        public let description: String
        public let code: String
    }

    /// A sealed message, opened. `fromPubkey` is who the proxy or the greeting says it is —
    /// trust it only after checking `senderEncPub`.
    public struct Message: Sendable {
        public let fromToken: String?
        public let fromPubkey: String?
        public let payload: JSON
        public let senderEncPub: String
        public let queued: Bool
        public let queuedAt: Int64?
        /// It came through the sender's mailbox (§4 of the transport design), already checked.
        public let viaMailbox: Bool
        public init(fromToken: String?, fromPubkey: String?, payload: JSON, senderEncPub: String, queued: Bool, queuedAt: Int64?, viaMailbox: Bool = false) {
            self.fromToken = fromToken; self.fromPubkey = fromPubkey; self.payload = payload
            self.senderEncPub = senderEncPub; self.queued = queued; self.queuedAt = queuedAt; self.viaMailbox = viaMailbox
        }
    }

    /// A big message on its way, in parts (`incoming` of proxy-client): `got` of `of` parts.
    /// `done` just before its `Message`; `failed` if it stopped halfway or a part was bad. Who it
    /// is from is as trustworthy as a `Message`'s: check `senderEncPub` (`Friends.sender`).
    public struct Arriving: Sendable {
        public let fromToken: String?
        public let fromPubkey: String?
        public let senderEncPub: String
        public let id: String
        public let got: Int
        public let of: Int
        public let done: Bool
        public let failed: Bool
        /// The road it comes by (owner, 2026-12-16: «a bubble that explains what is going on with the
        /// file, why it does not arrive or how it is arriving»): `proxy`, `webrtc`, `bluetooth`, `cdn`,
        /// `tunnel` (the sender's tunnel) or `mailbox` (the profile's S3 mailbox).
        public let via: String
        /// Why it failed: `mailbox-stalled`, `mailbox-fetch-failed` (with `status`), `mailbox-bad-content`, `parts-incomplete`, `bad-part`…
        public let code: String?
        public let status: Int?
        /// The sender was told and resends it by the next step: the chat keeps waiting.
        public let retrying: Bool
        /// Parts stopped coming and the missing ones were asked for: which ask (1 to 3).
        public let asking: Int
        public init(fromToken: String?, fromPubkey: String?, senderEncPub: String, id: String, got: Int, of: Int, done: Bool = false, failed: Bool = false,
                    via: String = "proxy", code: String? = nil, status: Int? = nil, retrying: Bool = false, asking: Int = 0) {
            self.fromToken = fromToken; self.fromPubkey = fromPubkey; self.senderEncPub = senderEncPub
            self.id = id; self.got = got; self.of = of; self.done = done; self.failed = failed
            self.via = via; self.code = code; self.status = status; self.retrying = retrying; self.asking = asking
        }
    }

    /// `connecting` | `online` | `offline` | `closed`.
    public struct Status: Sendable, Equatable {
        public let state: String
        public let url: String
        public let reason: String?
    }

    public let sealing: IdentitySealing
    /// The traffic of this session, across reconnections (the topbar shows it).
    private let traffic = TrafficStats()
    private let urls: [String]
    private let profile: Profile
    private let app: String
    private let lock = NSLock()
    private var conn: ProxyConnection?
    private var _accountMembers: (@Sendable () async throws -> [LanSignals.Member])?
    /// THE ACCOUNT'S CDN (`@dotrino/proxy-client` docs/cdn-de-la-cuenta.md): my other devices, with
    /// their encryption key. With them, every connection asks them on identifying what they keep for
    /// me (the terminal, the vault, another app open), and what never arrived comes now; and it keeps,
    /// while it lives, what arrives also for them. The messenger passes `Friends.ownDevices`.
    public var accountMembers: (@Sendable () async throws -> [LanSignals.Member])? {
        get { lock.withLock { _accountMembers } }
        set { lock.withLock { _accountMembers = newValue } }
    }
    private var _hasMessage: (@Sendable (Arriving) async -> Bool)?
    /// DO YOU ALREADY HAVE THIS MESSAGE? (`hasMessage` of proxy-client 0.71.0). Asked before downloading a
    /// file from the mailbox whose notice carries the message's id (`Arriving.id`): the sender resends until
    /// it is acknowledged, and each resend used to be downloaded whole, with its «receiving…», to be dropped
    /// at the end as a repeat (the owner's «ghost file», 2026-12-13). True: nothing is downloaded and nothing
    /// is delivered; the app sends the receipt. Check who it is from with `Friends.sender`.
    public var hasMessage: (@Sendable (Arriving) async -> Bool)? {
        get { lock.withLock { _hasMessage } }
        set { lock.withLock { _hasMessage = newValue } }
    }
    /// What is being downloaded from the mailbox now, by `<who sealed>|<message id>`.
    private var fetching = Set<String>()

    /// A STEP THAT FAILED IS SAID, NEVER SWALLOWED (owner, 2026-12-15: «solamente si al fallar subiera
    /// de escalón y no fallara silenciosamente»). `transport_step_failed`: a step (the mailbox) did not
    /// work and the message went on by the next one (`remote`: the receiver could not download it).
    /// `send_failed`: no step was left. Same names as the `error` events of proxy-client.
    public struct SendProblem: Sendable {
        public let type: String, id: String?, to: String?, step: String?, code: String, remote: Bool
    }
    private var problemListeners: [UUID: (SendProblem) -> Void] = [:]
    public func onSendProblem(_ l: @escaping (SendProblem) -> Void) -> () -> Void { add(l, \.problemListeners) }
    private func problem(_ p: SendProblem) {
        onWarn("\(p.type): \(p.step ?? "-") to \(p.to.map { String($0.prefix(12)) } ?? "-") (\(p.code))", nil)
        lock.withLock { Array(problemListeners.values) }.forEach { $0(p) }
    }
    /// This instance: goes in the notice and comes back with the «could not download it».
    private let instanceId = (0..<12).map { _ in String(format: "%02x", UInt8.random(in: 0...255)) }.joined()
    /// What went through the mailbox, kept an hour to resend it if the receiver cannot download it.
    private struct BigSent { let pubkey: String; let token: String?; let payload: JSON; let keys: [String]; let size: Int; let at: Date }
    private var bigSent: [String: BigSent] = [:]
    private static let bigKeep: TimeInterval = 3600
    /// The queue's acknowledgements of the parts, until the message is whole.
    private var partAcks: [String: [ProxyConnection.QueueAck]] = [:]
    /// Ask my devices again (e.g. when the app comes back to the foreground).
    public func cdnAsk() async throws { try await lock.withLock({ conn })?.cdnAsk() }
    private var closed = false
    private var loop: Task<Void, Never>?
    private var urlIndex = 0
    private var messageListeners: [UUID: (Message) -> Void] = [:]
    private var arrivingListeners: [UUID: (Arriving) -> Void] = [:]
    /// Who sent the parts still open (to say so if they expire).
    private var arrivingFrom: [String: (String?, String?, String)] = [:]
    private var statusListeners: [UUID: (Status) -> Void] = [:]
    private var eventListeners: [UUID: (ProxyConnection.Event) -> Void] = [:]
    private var onlineListeners: [UUID: () -> Void] = [:]
    public private(set) var status: Status

    public var onWarn: (String, Error?) -> Void = { _, _ in }
    private var direct: DirectTransport?
    private var lan: LanSignals?
    private var push: PushToken?
    /// THE PROFILE'S TRANSPORT: TURN for the direct road and the mailbox. Without it, only STUN,
    /// and what passes 768 KB needs a direct channel.
    private var transport: ProfileTransport.Source?
    private var turn: ProfileTransport.Turn?
    /// HTTP for the mailbox; swappable in the tests.
    var http: ProfileTransport.Http = ProfileTransport.defaultHttp
    /// The mailbox download, read as it comes (for «receiving…»); nil = `http`, all at once (tests).
    var download: ProfileTransport.Download? = ProfileTransport.defaultDownload

    /// Plugs in the profile's transport — usually `ProfileTransport.VaultSource` over the account's
    /// `VaultClient`. The `transport` option of the JS client.
    public func setTransport(_ t: ProfileTransport.Source?) {
        let (d, online): (DirectTransport?, Bool) = lock.withLock {
            turn?.stop()
            transport = t
            turn = t.map { ProfileTransport.Turn(source: $0, onWarn: { [weak self] m, e in self?.onWarn(m, e) }) }
            return (direct, conn != nil)
        }
        if online, let d { lock.withLock { turn }?.start(d) }
    }

    /// THE PROFILE'S TRANSPORT, the short way: the drawer `transport` of this profile's vault, asked
    /// over this same session (whichever connection it has now). False if this phone is not paired
    /// with a vault: then only STUN, and what passes 768 KB needs a direct channel. Every device of
    /// the account gets the drawer (no permission, 2026-12-07).
    @discardableResult
    public func useProfileTransport() -> Bool {
        guard let link = profile.vault else { return false }
        setTransport(SessionVaultSource(session: self, profile: profile, who: link.deviceId.isEmpty ? "device" : link.deviceId))
        return true
    }
    /// The connection now, for `SessionVaultSource`.
    fileprivate var currentConn: ProxyConnection? { lock.withLock { conn } }

    /// THE ACCOUNT'S RECORD, up to date from the vault over this session and kept for every app of the
    /// phone (`ActaSync.catchUp`). What `Friends.setCatchUp` wants. Nil when this phone has no vault.
    public func recordFromVault() async throws -> JSON? {
        guard profile.vault != nil else { return nil }
        guard let c = currentConn else { throw ActaSync.ActaSyncError("the session is not connected", code: "offline") }
        let next = try await ActaSync.catchUp(lock.withLock { newest } ?? profile, c)
        lock.withLock { newest = next }
        return next.record
    }
    /// My profile with the last record the vault gave: the next ask starts from it.
    private var newest: Profile?

    /// The last TURN problem (a code), or nil: for the network sheet.
    public var turnError: String? { lock.withLock { turn }?.lastError }
    /// Big messages arrive in parts (`parts.js`): rejoined here, before the app sees them.
    private let parts = MessageParts()
    /// What went out in parts, to resend what is asked for (`__dotrino_parts_ask`).
    private let sentParts = SentParts()

    /// An APNs registration: the token, the app's bundle id and the APNs environment.
    public struct PushToken: Sendable, Equatable {
        public let token: String, topic: String, env: String
        public init(token: String, topic: String, env: String) { self.token = token; self.topic = topic; self.env = env }
    }

    /// This phone's APNs token (`DotrinoPush` gets it). Registered under the profile after EVERY
    /// identify (tokens rotate, and a proxy change forgets them): the proxy rings the phone when a
    /// message is queued for this identity while the app is closed.
    public func setPushToken(_ t: PushToken) {
        let c: ProxyConnection? = lock.withLock { push = t; return conn }
        if let c { Task { [weak self] in await self?.registerPush(c) } }
    }

    private func registerPush(_ c: ProxyConnection) async {
        guard let t = lock.withLock({ push }) else { return }
        do { try await c.registerApnsTokenAs(profile.publickey, token: t.token, topic: t.topic, env: t.env, account: profile.pid) { try self.profile.signData($0) } }
        catch { onWarn("could not register the push token", error) }
    }

    /// Plugs in the DIRECT ROAD (`DotrinoNativeWebRTC`): what goes by token prefers an open
    /// channel, and the first message to someone opens one underneath. The profile's TURN
    /// (`setTransport`) is asked after every identify.
    /// THE WEBRTC SIGNALS GO OVER THE LOCAL NETWORK between devices of this profile's acta
    /// (proxy-client 0.59.0, `docs/senales-locales.md`): two of them on the same network negotiate
    /// their direct channel without the proxy; anyone else still signals through the proxy. On iOS
    /// 14+ multicast leaves the phone only with Apple's `com.apple.developer.networking.multicast`
    /// entitlement; without it no device is ever seen here and everything signals through the proxy.
    /// False, with a warning, when there is no acta with another device or no UDP.
    @discardableResult
    public func useLanSignals() -> Bool {
        let me = profile.publickey
        guard profile.lanMembers.contains(where: { $0.pub != me }) else { return false }
        let profile = self.profile
        let l = LanSignals(myPub: me, keys: profile.deviceKeys, members: { profile.lanMembers }, myToken: { [weak self] in self?.token }, app: app,
                           // A device of the account on this network: ask it now what it keeps for me (the CDN).
                           onPeer: { [weak self] pub, _, _ in
                               guard let self else { return }
                               self.lock.withLock { self.conn }?.cdnAskFound(pub)
                           },
                           onSignal: { [weak self] _, fromToken, body in
                               guard let self, let fromToken else { return }
                               self.lock.withLock { self.direct }?.handleSignal(from: fromToken, body)
                           })
        do { try l.start() } catch { onWarn("no local signals on this network", error); return false }
        lock.withLock { () -> LanSignals? in let old = lan; lan = l; return old }?.stop()
        return true
    }

    public func useDirect(_ d: DirectTransport) {
        lock.withLock { direct = d }
        d.bind(
            selfToken: { [weak self] in self?.token },
            signalSend: { [weak self] to, msg in
                guard let self else { return }
                // A device of the acta on this network gets its signals by UDP; the rest, through the proxy.
                if self.lock.withLock({ self.lan })?.sendSignal(to, msg) == true { return }
                guard let c = self.lock.withLock({ self.conn }) else { return }
                try? c.sendTo([to], msg)
            },
            deliver: { [weak self, weak d] from, text in
                guard let self else { return }
                self.traffic.peer(incoming: true, path: d?.route(from) ?? "webrtc", token: from,
                                  pubkey: self.lock.withLock({ self.conn })?.pubkeyOfToken(from), bytes: utf8Length(text))
                guard let c = self.lock.withLock({ self.conn }), let payload = try? JSON.parse(text), payload.object != nil else { return }
                // The account's CDN: its messages are the transport's, and the rest counts as received.
                if c.cdnFromDirect(from: from, text: text, bytes: nil, payload: payload) { return }
                var inc = ProxyConnection.Incoming(from: from, fromPubkey: nil, payload: payload)
                inc.via = ProxyConnection.directVia(d?.route(from))
                Task { await self.deliver(c, inc) }
            },
            deliverBinary: { [weak self, weak d] from, data in
                guard let self else { return }
                self.traffic.peer(incoming: true, path: d?.route(from) ?? "webrtc", token: from,
                                  pubkey: self.lock.withLock({ self.conn })?.pubkeyOfToken(from), bytes: data.count)
                guard let c = self.lock.withLock({ self.conn }) else { return }
                let inc: ProxyConnection.Incoming?
                do { inc = try ProxyConnection.incomingPackage(from: from, fromPubkey: nil, body: data, via: ProxyConnection.directVia(d?.route(from))) }
                catch { self.onWarn("dropped a binary message that does not unpack", error); return }
                guard let inc else { return }
                if c.cdnFromDirect(from: from, text: nil, bytes: data, payload: inc.payload) { return }
                Task { await self.deliver(c, inc) }
            })
    }

    public init(urls: [String], profile: Profile, app: String) {
        precondition(!urls.isEmpty, "at least one proxy url")
        self.urls = urls; self.profile = profile
        sealing = IdentitySealing(profile: profile, app: app)
        self.app = app
        status = Status(state: "connecting", url: urls[0], reason: nil)
        // One that stopped halfway is SAID: the whole message is lost with it.
        parts.onExpire = { [weak self] sender, id, n, missing in
            guard let self else { return }
            if let (token, pub, via) = self.lock.withLock({ self.arrivingFrom.removeValue(forKey: "\(sender)|\(id)") }) {
                self.arriving(Arriving(fromToken: token, fromPubkey: pub, senderEncPub: sender, id: id, got: n - missing, of: n, failed: true, via: via, code: "parts-incomplete"))
            }
            self.onWarn("a message in parts stopped halfway (\(missing) of \(n) missing)", nil)
        }
        // PARTS STOPPED COMING (owner, 2026-12-18): the missing ones are asked for to whoever sealed
        // them, by their connection if known, else by their key (the queue gives it to them later).
        parts.onAsk = { [weak self] sender, id, miss, n, got, asks in
            guard let self else { return }
            let from = self.lock.withLock { self.arrivingFrom["\(sender)|\(id)"] }
            if let (token, pub, via) = from {
                self.arriving(Arriving(fromToken: token, fromPubkey: pub, senderEncPub: sender, id: id, got: got, of: n, via: via, asking: asks))
            }
            Task {
                let ask = MessageParts.ask(id: id, miss: miss)
                do {
                    if let token = from?.0 { try await self.sendSealed(toToken: token, ask, recipientEncPubs: [sender], peerPubkey: from?.1) }
                    else if let pub = from?.1 { try await self.sendSealed(toPubkey: pub, ask, recipientEncPubs: [sender], quiet: true) }
                    else { self.onWarn("parts stopped coming and there is nobody to ask", nil) }
                } catch { self.onWarn("could not ask for the missing parts", error) }
            }
        }
        Task { [weak self] in
            while true {
                try? await Task.sleep(nanoseconds: 5_000_000_000)
                guard let self else { return }
                self.parts.tick()
            }
        }
    }

    /// Somebody asks for parts of something I sent: resent as they went (sealed), only to a holder
    /// of one of the keys they were sealed to; what is not kept any more is said.
    private func onPartsAsk(_ c: ProxyConnection, _ inc: ProxyConnection.Incoming, _ payload: JSON, sender: String) async {
        guard let (id, miss) = MessageParts.readAsk(payload) else { onWarn("a bad ask for parts", nil); return }
        guard let sent = sentParts.get(id), sent.keys.contains(sender) else { onWarn("asked for parts I do not have (gone, or not theirs)", nil); return }
        let pk = inc.fromPubkey ?? inc.from.flatMap { c.pubkeyOfToken($0) }
        for i in miss where i < sent.parts.count {
            let part = sent.parts[i]
            do {
                if let token = inc.from, let pk { try c.sendToOrElse(token, body: part) { try? c.sendByPubkey(pk, body: part, toApp: self.app) } }
                else if let token = inc.from { try c.sendTo([token], body: part) }
                else if let pk { try c.sendByPubkey(pk, body: part, toApp: app) }
            } catch { onWarn("could not resend a part", error); return }
            try? await Task.sleep(nanoseconds: 20_000_000)
        }
    }

    private func add<T>(_ l: T, _ path: ReferenceWritableKeyPath<SealedSession, [UUID: T]>) -> () -> Void {
        let key = UUID()
        lock.withLock { self[keyPath: path][key] = l }
        return { [weak self] in self?.lock.withLock { self?[keyPath: path][key] = nil } }
    }
    public func onMessage(_ l: @escaping (Message) -> Void) -> () -> Void { add(l, \.messageListeners) }
    /// Each part of a big message as it comes (`Arriving`): for «receiving…» in a chat.
    public func onIncoming(_ l: @escaping (Arriving) -> Void) -> () -> Void { add(l, \.arrivingListeners) }
    private func arriving(_ a: Arriving) { lock.withLock { Array(arrivingListeners.values) }.forEach { $0(a) } }

    /// A part: rejoined, and said how far it got. The whole message once the last one is in; nil until then.
    private func part(_ c: ProxyConnection, _ inc: ProxyConnection.Incoming, sender: String, head: JSON, _ add: () throws -> JSON?) throws -> JSON? {
        guard let (id, n) = MessageParts.head(of: head) else { return try add() }
        let claimed = inc.fromPubkey ?? inc.from.flatMap { c.pubkeyOfToken($0) }
        let key = "\(sender)|\(id)"
        // Each part from the queue is acknowledged once the message is whole (or failed): if the app
        // dies halfway, the proxy hands over again the ones that had arrived.
        if let a = inc.ack { a.hold(); lock.withLock { partAcks[key, default: []].append(a) } }
        let releaseParts = { [self] in (lock.withLock { partAcks.removeValue(forKey: key) } ?? []).forEach { $0.release() } }
        let whole: JSON?
        do { whole = try add() } catch {
            releaseParts()
            if lock.withLock({ arrivingFrom.removeValue(forKey: key) }) != nil {
                arriving(Arriving(fromToken: inc.from, fromPubkey: claimed, senderEncPub: sender, id: id, got: 0, of: n, failed: true,
                                  via: inc.via, code: (error as? MessageParts.PartError)?.code ?? "bad-part"))
            }
            throw error
        }
        if let whole {
            releaseParts()
            lock.withLock { _ = arrivingFrom.removeValue(forKey: key) }
            arriving(Arriving(fromToken: inc.from, fromPubkey: claimed, senderEncPub: sender, id: id, got: n, of: n, done: true, via: inc.via))
            return whole
        }
        lock.withLock { arrivingFrom[key] = (inc.from, claimed, inc.via) }
        if let p = parts.progress(sender: sender, id: id) {
            arriving(Arriving(fromToken: inc.from, fromPubkey: claimed, senderEncPub: sender, id: id, got: p.got, of: p.of, via: inc.via))
        }
        return nil
    }
    public func onStatus(_ l: @escaping (Status) -> Void) -> () -> Void { add(l, \.statusListeners) }
    public func onEvent(_ l: @escaping (ProxyConnection.Event) -> Void) -> () -> Void { add(l, \.eventListeners) }
    /// Every time the session is (again) online and identified.
    public func onOnline(_ l: @escaping () -> Void) -> () -> Void { add(l, \.onlineListeners) }

    public var url: String { lock.withLock { urls[urlIndex % urls.count] } }
    public var isOnline: Bool { lock.withLock { status.state == "online" } }
    public var token: String? { lock.withLock { conn }?.token }

    private func setStatus(_ s: Status) {
        let ls = lock.withLock { status = s; return Array(statusListeners.values) }
        ls.forEach { $0(s) }
    }

    /// Starts the loop. Returns at once; `awaitOnline` waits for the first connection.
    public func start() {
        lock.lock(); defer { lock.unlock() }
        guard loop == nil else { return }
        DotrinoNetwork.register(self)
        loop = Task { [weak self] in await self?.run() }
    }

    private func run() async {
        var fails = 0
        while !Task.isCancelled && !lock.withLock({ closed }) {
            let u = url
            setStatus(Status(state: "connecting", url: u, reason: nil))
            do {
                let c = try ProxyConnection(u, app: app, traffic: traffic)   // this app, for rings and the queue
                do {
                    try await c.connect()
                    _ = c.onMessage { [weak self, weak c] inc in
                        guard let self, let c else { return }
                        // The queue's acknowledgement waits for the envelope to be opened and handed over.
                        inc.ack?.hold()
                        Task { await self.deliver(c, inc); inc.ack?.release() }
                    }
                    _ = c.onEvent { [weak self] e in
                        guard let self else { return }
                        // A peer that left takes its direct channel with it (tokens are not reused).
                        if case .peerGone(let t, _) = e { self.lock.withLock { self.direct }?.close(t) }
                        self.lock.withLock { Array(self.eventListeners.values) }.forEach { $0(e) }
                    }
                    c.accountMembers = accountMembers
                    // The CDN goes by the ladder: over the direct road this session keeps, when open.
                    c.cdnDirect = ProxyConnection.CdnDirect(
                        isOpen: { [weak self] t in
                            guard let self, let d = self.lock.withLock({ self.direct }) else { return false }
                            return d.isOpen(t)
                        },
                        send: { [weak self] t, msg in
                            guard let self, let d = self.lock.withLock({ self.direct }) else { return false }
                            return d.sendBinary(t, BinPack.pack(msg))
                        })
                    try await c.identifyAs(profile.publickey) { try self.profile.signData($0) }
                    lock.withLock { conn = c }
                    do { try await c.announceEncPub(profile.publickey, profile.encPub) { try self.profile.signData($0) } }
                    catch { onWarn("could not announce my encryption key", error) }
                    if let d = lock.withLock({ direct }) { lock.withLock { turn }?.start(d) }
                    Task { [weak self] in await self?.registerPush(c) }
                    fails = 0
                    setStatus(Status(state: "online", url: u, reason: nil))
                    lock.withLock { Array(onlineListeners.values) }.forEach { $0() }
                    let why = await c.awaitClosed()
                    lock.withLock { conn = nil }
                    if lock.withLock({ closed }) { break }
                    setStatus(Status(state: "offline", url: u, reason: why))
                } catch {
                    lock.withLock { conn = nil }
                    c.close()
                    throw error
                }
            } catch {
                if lock.withLock({ closed }) { break }
                fails += 1
                setStatus(Status(state: "offline", url: u, reason: "\(error)"))
                onWarn("connection to \(u) failed", error)
                if fails >= Self.failsBeforeFailover && urls.count > 1 { lock.withLock { urlIndex += 1 }; fails = 0 }
            }
            let backoff = min(Self.maxBackoff, TimeInterval(1 << min(fails, 5)))
            try? await Task.sleep(nanoseconds: UInt64(backoff * 1_000_000_000))
        }
        setStatus(Status(state: "closed", url: url, reason: nil))
    }

    /// Waits until online (or `timeout` passes).
    public func awaitOnline(timeout: TimeInterval = 15) async -> Bool {
        let deadline = Date().addingTimeInterval(timeout)
        while Date() < deadline {
            if isOnline { return true }
            try? await Task.sleep(nanoseconds: 100_000_000)
        }
        return isOnline
    }

    public func close() {
        DotrinoNetwork.unregister(self)
        lock.withLock { () -> LanSignals? in let l = lan; lan = nil; return l }?.stop()
        lock.withLock { turn }?.stop()
        lock.withLock { direct }?.closeAll()
        let c: ProxyConnection? = lock.withLock { closed = true; return conn }
        c?.close()
        loop?.cancel()
    }

    private func live() throws -> ProxyConnection {
        guard let c = lock.withLock({ conn }) else { throw SessionError(description: "not connected to the proxy", code: "disconnected") }
        return c
    }

    private func deliver(_ c: ProxyConnection, _ inc: ProxyConnection.Incoming) async {
        // The direct road's signalling is a transport control frame: to WebRTC, not the app.
        if inc.payload["t"]?.string == rtcTag || inc.payload["t"]?.string == BleWire.tag {
            if let d = lock.withLock({ direct }), let from = inc.from { d.handleSignal(from: from, inc.payload) }
            return
        }
        let bin = inc.packed.flatMap { BinPack.isBinSealed($0) ? $0 : nil }
        guard bin != nil || sealing.isSealed(inc.payload) else { onWarn("dropped a message that arrived unsealed", nil); return }
        // Sealed to somebody else, or tampered with: staying quiet is the point.
        let payload: JSON, senderEncPub: String
        if let bin {
            guard let (inner, sender) = try? sealing.openBinaryPacked(bin) else { return }
            if MessageParts.isPart(inner.json) {
                // A part of a big message (`parts.js`): grouped by the key that sealed it.
                do { guard let whole = try part(c, inc, sender: sender, head: inner.json, { try parts.add(sender: sender, packed: inner) }) else { return }; payload = whole }
                catch { onWarn("dropped a bad part of a message", error); return }
            } else { payload = inner.resolved() }
            senderEncPub = sender
        } else {
            guard let opened = try? sealing.open(inc.payload) else { return }
            if MessageParts.isPart(opened.payload) {
                do { guard let whole = try part(c, inc, sender: opened.senderEncPub, head: opened.payload, { try parts.add(sender: opened.senderEncPub, json: opened.payload) }) else { return }; payload = whole }
                catch { onWarn("dropped a bad part of a message", error); return }
            } else { payload = opened.payload }
            senderEncPub = opened.senderEncPub
        }
        guard payload.object != nil else { onWarn("dropped a sealed payload that is not an object", nil); return }
        if Mailbox.isNack(payload) { await onMailboxNack(c, inc, payload); return }
        if MessageParts.isAsk(payload) { await onPartsAsk(c, inc, payload, sender: senderEncPub); return }
        if Mailbox.isNotice(payload) {
            // The notice from the queue is acknowledged when the file came down whole; a passing
            // failure (no network) keeps it in the proxy for the next connection.
            let ack = inc.ack
            ack?.hold()
            Task {
                if !(await self.fetchMailbox(c, inc, payload, sender: senderEncPub)) { ack?.keep() }
                ack?.release()
            }
            return
        }
        emit(c, inc, payload, senderEncPub: senderEncPub, viaMailbox: false)
    }

    private func emit(_ c: ProxyConnection, _ inc: ProxyConnection.Incoming, _ payload: JSON, senderEncPub: String, viaMailbox: Bool) {
        let claimed = inc.fromPubkey ?? inc.from.flatMap { c.pubkeyOfToken($0) }
        let m = Message(fromToken: inc.from, fromPubkey: claimed, payload: payload,
                        senderEncPub: senderEncPub, queued: inc.queued, queuedAt: inc.queuedAt, viaMailbox: viaMailbox)
        lock.withLock { Array(messageListeners.values) }.forEach { $0(m) }
    }

    /// Downloads what a notice points to, checks and decrypts it with the notice's key, and delivers
    /// it. The notice came sealed: it says who sent it and carries the hash and the key. What comes
    /// out is the message itself (another notice inside is not followed).
    /// True when it is over (handed over, already here, or a notice that will never come down); false on a passing failure.
    private func fetchMailbox(_ c: ProxyConnection, _ inc: ProxyConnection.Incoming, _ notice: JSON, sender: String) async -> Bool {
        // WHAT IS ALREADY HERE IS NOT DOWNLOADED AGAIN (`hasMessage`). A notice with no id (from before
        // proxy-client 0.71.0) is downloaded as always.
        guard let mid = Mailbox.messageId(notice) else { return await downloadMailbox(c, inc, notice, sender: sender) }
        let key = "\(sender)|\(mid)"
        // Already coming down (another copy of the same notice): this one is acknowledged, the other brings the file.
        guard lock.withLock({ fetching.insert(key).inserted }) else { return true }
        defer { lock.withLock { _ = fetching.remove(key) } }
        let claimed = inc.fromPubkey ?? inc.from.flatMap { c.pubkeyOfToken($0) }
        if let has = hasMessage, await has(Arriving(fromToken: inc.from, fromPubkey: claimed, senderEncPub: sender, id: mid, got: 0, of: 1)) { return true }
        return await downloadMailbox(c, inc, notice, sender: sender)
    }

    @discardableResult
    private func downloadMailbox(_ c: ProxyConnection, _ inc: ProxyConnection.Incoming, _ notice: JSON, sender: String) async -> Bool {
        // WHAT COMES DOWN IS COUNTED TOO (`Arriving`), like the parts: without this a file through the
        // mailbox showed no «receiving…» until it was whole. In blocks of 64 KiB; the id from the hash.
        let claimed = inc.fromPubkey ?? inc.from.flatMap { c.pubkeyOfToken($0) }
        let id = "mb-" + String((notice["sha256"]?.string ?? notice["parts"]?.array?.first?["sha256"]?.string ?? "").prefix(16))
        let block = Mailbox.progressBlock
        let of = max(1, Int(((notice["size"]?.int ?? 0) + block - 1) / block))
        let counter = BlockCounter()
        let from = inc.from
        let via = notice["via"]?.string == "tunnel" ? "tunnel" : "mailbox"
        let progress: @Sendable (Int64) -> Void = { [weak self] got in
            let b = min(Int((got + block - 1) / block), of)
            guard b < of, counter.advance(to: b) else { return }
            self?.arriving(Arriving(fromToken: from, fromPubkey: claimed, senderEncPub: sender, id: id, got: b, of: of, via: via))
        }
        progress(0)
        let kind: String, plain: Data
        do { (kind, plain) = try await Mailbox.fetch(notice, http: http, download: download, onProgress: progress) } catch {
            // A download that stopped sending (URLSession's timeout) is a stall, as in the JS pillar.
            let code = ProfileTransport.codeOf(error) ?? ((error as? URLError)?.code == .timedOut ? "mailbox-stalled" : "mailbox-failed")
            onWarn("could not fetch a message from the sender's mailbox (\(code))", error)
            // THE SENDER IS TOLD (owner, 2026-12-15) and resends it by the next step. Once told, this
            // notice is over even if the failure was passing; if it could not be told, as before.
            // `Arriving.retrying` tells the chat which: «resending it another way» or «did not arrive».
            let told = nackMailbox(c, inc, notice, sender: sender, error)
            arriving(Arriving(fromToken: from, fromPubkey: claimed, senderEncPub: sender, id: id, got: max(counter.last, 0), of: of, failed: true,
                              via: via, code: code, status: (error as? Mailbox.MailboxError)?.status, retrying: told))
            if told { return true }
            return !Mailbox.transient(error)
        }
        arriving(Arriving(fromToken: from, fromPubkey: claimed, senderEncPub: sender, id: id, got: of, of: of, done: true, via: via))
        let payload: JSON? = kind == "bin" ? (try? BinPack.unpack(plain))?.resolved() : (try? JSON.parse(plain))
        guard let payload, payload.object != nil, !Mailbox.isNotice(payload) else {
            onWarn("dropped a mailbox message that does not unpack (mailbox-bad-content)", nil); return true
        }
        emit(c, inc, payload, senderEncPub: sender, viaMailbox: true)
        return true
    }

    /// Tells the sender of `notice` that it did not come down. True if it went out.
    private func nackMailbox(_ c: ProxyConnection, _ inc: ProxyConnection.Incoming, _ notice: JSON, sender: String, _ e: Error) -> Bool {
        guard let mid = Mailbox.messageId(notice), let rid = notice["rid"]?.string,
              let claimed = inc.fromPubkey ?? inc.from.flatMap({ c.pubkeyOfToken($0) }) else { return false }
        var nack: [String: JSON] = ["t": .string(Mailbox.nackTag), "id": .string(mid), "rid": .string(rid),
                                    "code": .string(ProfileTransport.codeOf(e) ?? "mailbox-failed")]
        if let via = notice["via"]?.string { nack["via"] = .string(via) }
        if let st = (e as? Mailbox.MailboxError)?.status { nack["status"] = .int(Int64(st)) }
        do {
            let sealed = try sealing.sealBinary(.object(nack), to: [sender])
            if let from = inc.from { try c.sendToOrElse(from, body: sealed) { try? c.sendByPubkey(claimed, body: sealed) } }
            else { try c.sendByPubkey(claimed, body: sealed) }
            return true
        } catch { return false }
    }

    /// The receiver could not download what went through my mailbox: it goes again by the next step,
    /// the proxy in parts, if it fits. If it is no longer kept, or does not fit, `send_failed`.
    private func onMailboxNack(_ c: ProxyConnection, _ inc: ProxyConnection.Incoming, _ nack: JSON) async {
        guard nack["rid"]?.string == instanceId, let id = nack["id"]?.string else { return }   // another instance with the same key
        let code = nack["code"]?.string ?? "mailbox-failed"
        let step = nack["via"]?.string ?? "mailbox"
        let from = inc.fromPubkey ?? inc.from.flatMap { c.pubkeyOfToken($0) }
        let big: BigSent? = lock.withLock {
            guard let b = bigSent[id], from == nil || from == b.pubkey else { return nil }
            bigSent[id] = nil
            return b
        }
        guard let big else {
            problem(SendProblem(type: "send_failed", id: id, to: from, step: step, code: "mailbox-nack-gone", remote: true))
            return
        }
        problem(SendProblem(type: "transport_step_failed", id: id, to: big.pubkey, step: step, code: code, remote: true))
        do { try await sendProxyParts(c, token: inc.from ?? big.token, pubkey: big.pubkey, big.payload, keys: big.keys, size: big.size) }
        catch { problem(SendProblem(type: "send_failed", id: id, to: big.pubkey, step: "proxy", code: ProfileTransport.codeOf(error) ?? "send-failed", remote: false)) }
    }

    /// The last step: the proxy in parts. Live by `token` up to 25 MB (what is left goes to the queue
    /// if a dead token and the whole fits there), or waiting in the queue by `pubkey` up to 8 MB.
    private func sendProxyParts(_ c: ProxyConnection, token: String?, pubkey: String, _ payload: JSON, keys: [String], size: Int) async throws {
        guard size <= (token != nil ? Mailbox.relayMaxBytes : Mailbox.queueMaxBytes) else { throw Mailbox.needsDirectOrConfig(size, bin: true) }
        let toQueue = size <= Mailbox.queueMaxBytes
        for part in try sealedParts(payload, keys: keys, max: Mailbox.proxyPartBytes) {
            if let token, toQueue { try c.sendToOrElse(token, body: part) { try? c.sendByPubkey(pubkey, body: part, toApp: self.app) } }
            else if let token { try c.sendTo([token], body: part) }
            else { try c.sendByPubkey(pubkey, body: part, toApp: app) }
            try? await Task.sleep(nanoseconds: 20_000_000)
        }
    }

    /// Waits up to `seconds` for a direct channel with `token` (opening one underneath).
    private func waitDirect(_ token: String, seconds: TimeInterval = Mailbox.directWait) async -> Bool {
        guard let d = lock.withLock({ direct }) else { return false }
        if d.isOpen(token) { return true }
        d.upgrade(token)
        let end = Date().addingTimeInterval(seconds)
        while Date() < end {
            if d.isOpen(token) { return true }
            try? await Task.sleep(nanoseconds: 100_000_000)
        }
        return d.isOpen(token)
    }

    /// The message goes up ONCE to my mailbox, encrypted with a fresh key; `pubkey` gets the notice
    /// (URL, key and hash) sealed to `keys`: every device of the person opens the same upload.
    /// If the mailbox fails, the next step (the proxy in parts), saying so (`SendProblem`). Without a
    /// mailbox configured (`no-mailbox`) it just goes on. The notice carries the message id and this
    /// instance, for the «could not download it».
    private func sendViaMailbox(_ pubkey: String, token: String?, _ payload: JSON, size: Int, keys: [String]) async throws {
        let c = try live()
        let id = (0..<12).map { _ in String(format: "%02x", UInt8.random(in: 0...255)) }.joined()
        if let t = lock.withLock({ transport }) {
            do {
                let notice = try await Mailbox.post(t, Data(payload.text.utf8), kind: "json", http: http)
                var withId = notice.object ?? [:]
                withId["id"] = .string(id); withId["via"] = .string("mailbox"); withId["rid"] = .string(instanceId)
                try c.sendByPubkey(pubkey, body: try sealing.sealBinary(.object(withId), to: keys), toApp: app)
                let now = Date()
                lock.withLock {
                    bigSent = bigSent.filter { now.timeIntervalSince($0.value.at) < Self.bigKeep }
                    bigSent[id] = BigSent(pubkey: pubkey, token: token, payload: payload, keys: keys, size: size, at: now)
                }
                return
            } catch {
                let code = ProfileTransport.codeOf(error) ?? "mailbox-failed"
                if code != "no-mailbox" && code != "no-transport-permission" {
                    problem(SendProblem(type: "transport_step_failed", id: id, to: pubkey, step: "mailbox", code: code, remote: false))
                }
            }
        }
        try await sendProxyParts(c, token: token, pubkey: pubkey, payload, keys: keys, size: size)
        if let token { lock.withLock { direct }?.upgrade(token) }
    }

    /// The encryption key of an identity, VERIFIED against its signature. Throws with `code`.
    public func encPubOf(_ publickey: String) async throws -> String { try await live().encPubOf(publickey) }

    /// WHERE IS `pubkey` CONNECTED NOW, in this session's app (`ProxyConnection.locate`): its
    /// token, to send to it BY TOKEN (the road that can go direct), or nil if it is not connected.
    public func locate(_ pubkey: String, timeout: TimeInterval = 6) async throws -> String? {
        try await live().locate(pubkey, app: app, timeout: timeout)
    }

    /// Whose this token is, according to its transport greeting (does not authenticate).
    public func pubkeyOfToken(_ token: String) -> String? { lock.withLock { conn }?.pubkeyOfToken(token) }

    /// Sealed, BY TOKEN (live, and the road that can go direct). Empty keys = the one their
    /// identity announced, found through the greeting of that token.
    public func sendSealed(toToken token: String, _ payload: JSON, recipientEncPubs: [String] = [], peerPubkey: String? = nil) async throws {
        let c = try live()
        let pk = peerPubkey ?? c.pubkeyOfToken(token)
        var keys = recipientEncPubs
        if keys.isEmpty {
            guard let pk else {
                throw SessionError(description: "nobody has said whose this token is — greet it first", code: "no-peer-identity")
            }
            keys = [try await c.encPubOf(pk)]
        }
        let sealed = try sealing.sealBinary(payload, to: keys)
        let d = lock.withLock { direct }
        if let d, d.isOpen(token) {
            // The direct channel takes up to 64 KiB per message (libwebrtc): what passes
            // `directPartBytes` goes in sealed PARTS (`parts.js`), which every pillar joins.
            if sealed.count <= Self.directPartBytes, d.sendBinary(token, sealed) {
                traffic.peer(incoming: false, path: d.route(token) ?? "webrtc", token: token, pubkey: pk, bytes: sealed.count)
                return
            }
            if sealed.count > Self.directPartBytes, try sendDirectParts(d, token, payload, keys: keys, pubkey: pk) { return }
        }
        // MORE THAN ONE PART (owner, 2026-12-15): it waits for the direct channel (or the profile's
        // TURN), then the mailbox, then the proxy in parts (25 MB live), then fails saying so.
        if sealed.count > Mailbox.proxyPartBytes {
            if let d, await waitDirect(token), try sendDirectParts(d, token, payload, keys: keys, pubkey: pk) { return }
            if lock.withLock({ transport }) != nil, let pk {
                try await sendViaMailbox(pk, token: token, payload, size: sealed.count, keys: keys)
                return
            }
            guard sealed.count <= Mailbox.relayMaxBytes else { throw Mailbox.needsDirectOrConfig(sealed.count, bin: true) }
            // A dead token sends the rest to the queue only if the whole message fits there.
            let toQueue = sealed.count <= Mailbox.queueMaxBytes ? pk : nil
            for part in try sealedParts(payload, keys: keys, max: Mailbox.proxyPartBytes) {
                if let toQueue { try c.sendToOrElse(token, body: part) { try? c.sendByPubkey(toQueue, body: part, toApp: self.app) } }
                else { try c.sendTo([token], body: part) }
                try? await Task.sleep(nanoseconds: 20_000_000)
            }
            d?.upgrade(token)
            return
        }
        // Knowing whose it is, a dead token (they restarted) sends the SAME envelope to the queue.
        if let pk { try c.sendToOrElse(token, body: sealed) { try? c.sendByPubkey(pk, body: sealed, toApp: self.app) } }
        else { try c.sendTo([token], body: sealed) }
        // And try to go direct for the next one, without waiting for anybody.
        d?.upgrade(token)
    }

    /// A sealed part over the direct channel: `DIRECT_PART_BYTES` of `parts.js`, so that sealed
    /// it stays under the channel's 64 KiB (libwebrtc).
    static let directPartBytes = 48 * 1024

    /// Sends `payload` over the open direct channel in sealed BINARY parts (`splitBinParts` of
    /// `parts.js`: the package of the message, cut in slices, each slice the bytes of a part).
    /// False if the channel took none (the caller tries the next road); once one went, a channel
    /// that drops is said (`direct-lost`): the rest cannot go by the proxy without breaking it.
    private func sendDirectParts(_ d: DirectTransport, _ token: String, _ payload: JSON, keys: [String], pubkey: String?) throws -> Bool {
        var total = 0
        for (i, sealed) in try sealedParts(payload, keys: keys, max: Self.directPartBytes).enumerated() {
            guard d.sendBinary(token, sealed) else {
                if i == 0 { return false }
                throw SessionError(description: "the direct channel dropped in the middle of a message in parts", code: "direct-lost")
            }
            total += sealed.count
        }
        traffic.peer(incoming: false, path: d.route(token) ?? "webrtc", token: token, pubkey: pubkey, bytes: total)
        return true
    }

    /// `payload` in sealed BINARY parts of up to `max` bytes (`splitBinParts` of `parts.js`): its
    /// package cut in at least two slices (the joiner wants n ≥ 2), each slice the bytes of a part
    /// `{ __dotrino_part: {id, i, n}, d }`, every part sealed on its own.
    private func sealedParts(_ payload: JSON, keys: [String], max partMax: Int) throws -> [Data] {
        let whole = BinPack.pack(payload)
        let n = max(2, (whole.count + partMax - 1) / partMax)
        let size = (whole.count + n - 1) / n
        let id = (0..<12).map { _ in String(format: "%02x", UInt8.random(in: 0...255)) }.joined()
        let out = try (0..<n).map { i in
            let slice = whole.subdata(in: (whole.startIndex + min(whole.count, i * size))..<(whole.startIndex + min(whole.count, (i + 1) * size)))
            let head: JSON = [MessageParts.tag: ["id": .string(id), "i": .int(Int64(i)), "n": .int(Int64(n))], "d": BinPack.ref(0, slice.count)]
            return try sealing.sealBinary(packed: BinPack.pack(head, [slice]), to: keys)
        }
        sentParts.keep(id: id, parts: out, keys: keys)
        return out
    }

    /// NETWORK STATS: how much came in and went out, per connection, and by which road — what
    /// `stats()` of `@dotrino/proxy-client` gives. The topbar's network sheet reads it.
    public func networkStats() -> NetworkStats {
        let c = lock.withLock { conn }
        let d = lock.withLock { direct }
        let (proxy, peers) = traffic.snapshot(routeOf: { d?.route($0) }, pubkeyOf: { c?.pubkeyOfToken($0) })
        return NetworkStats(url: url, app: app, node: c?.node, token: c?.token, connected: isOnline,
                            since: traffic.since, proxy: proxy, peers: peers)
    }

    /// Sealed, BY PUBKEY (the proxy's 24 h offline queue). `quiet`: queue without ringing. More
    /// than one part (768 KB) goes through the profile's mailbox; without one, in parts through the
    /// proxy up to 8 MB; more than that fails with `needs-direct-or-config` (send it by token to go direct).
    public func sendSealed(toPubkey pubkey: String, _ payload: JSON, recipientEncPubs: [String] = [], quiet: Bool = false) async throws {
        let c = try live()
        let keys = recipientEncPubs.isEmpty ? [try await c.encPubOf(pubkey)] : recipientEncPubs
        let sealed = try sealing.sealBinary(payload, to: keys)
        if sealed.count > Mailbox.proxyPartBytes {
            if lock.withLock({ transport }) != nil { try await sendViaMailbox(pubkey, token: nil, payload, size: sealed.count, keys: keys); return }
            guard sealed.count <= Mailbox.queueMaxBytes else { throw Mailbox.needsDirectOrConfig(sealed.count, bin: true) }
            for part in try sealedParts(payload, keys: keys, max: Mailbox.proxyPartBytes) {
                try c.sendByPubkey(pubkey, body: part, quiet: quiet, toApp: app)
                try? await Task.sleep(nanoseconds: 20_000_000)
            }
            return
        }
        try c.sendByPubkey(pubkey, body: sealed, quiet: quiet, toApp: app)   // to the SAME app on their side
    }

    public func requestPairingCode(ttlMs: Int64? = nil) async throws -> ProxyConnection.PairingCode {
        try await live().requestPairingCode(ttlMs: ttlMs)
    }

    public func redeemPairingCode(_ code: String) async throws -> String { try await live().redeemPairingCode(code) }

    /// WHOSE IS THIS TOKEN: greets it and waits for its answer (does not authenticate — what
    /// is sent afterwards goes sealed to the key THAT identity announced signed).
    public func whoIs(_ token: String, timeout: TimeInterval = 10) async throws -> String? {
        let c = try live()
        if let pk = c.pubkeyOfToken(token) { return pk }
        try c.helloTo(token)
        let deadline = Date().addingTimeInterval(timeout)
        while Date() < deadline {
            if let pk = c.pubkeyOfToken(token) { return pk }
            try? await Task.sleep(nanoseconds: 100_000_000)
        }
        return nil
    }
}

/// The last block said, so a download does not repeat the same «receiving…».
private final class BlockCounter: @unchecked Sendable {
    private let lock = NSLock()
    private var value = -1
    var last: Int { lock.lock(); defer { lock.unlock() }; return value }
    /// True if `b` is new.
    func advance(to b: Int) -> Bool { lock.lock(); defer { lock.unlock() }; if b == value { return false }; value = b; return true }
}

/// The profile's transport asked over the session's connection of the moment (`useProfileTransport`).
private final class SessionVaultSource: ProfileTransport.Source, @unchecked Sendable {
    private weak var session: SealedSession?
    private let profile: Profile
    private let who: String
    private let lock = NSLock()
    private var at: ProxyConnection?
    private var src: ProfileTransport.VaultSource?
    init(session: SealedSession, profile: Profile, who: String) { self.session = session; self.profile = profile; self.who = who }
    private func current() throws -> ProfileTransport.VaultSource {
        guard let c = session?.currentConn else { throw ProfileTransport.TransportError("transport: the session is not connected", code: "offline") }
        lock.lock(); defer { lock.unlock() }
        if let src, at === c { return src }
        guard let vault = profile.vaultClient(c, id: "transport") else {
            throw ProfileTransport.TransportError("transport: this phone is not paired with a vault", code: "no-vault")
        }
        let s = ProfileTransport.VaultSource(vault: vault, who: who)
        src = s; at = c
        return s
    }
    func ice() async throws -> ProfileTransport.Ice { try await current().ice() }
    func mailbox() async throws -> ProfileTransport.MailboxUrls { try await current().mailbox() }
}
