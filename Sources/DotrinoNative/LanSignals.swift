import Foundation
#if canImport(Darwin)
import Darwin
#endif

/// WEBRTC SIGNALS OVER THE LOCAL NETWORK, BETWEEN MEMBERS OF THE RECORD (`src/lan/signals.js`,
/// `docs/senales-locales.md`, same as `LanSignals.kt`): two devices of the same account find each
/// other on the LAN and pass their WebRTC signals over UDP, without the proxy. Only members of the
/// record; anyone else negotiates through the proxy. The cable is `LanCable`.
///
/// iOS 14+ sends multicast only with the `com.apple.developer.networking.multicast` entitlement
/// (Apple grants it on request); without it `start()` works but nothing reaches the group.
public final class LanSignals: @unchecked Sendable {
    public struct Member: Sendable { public let pub: String; public let encPub: String
        public init(pub: String, encPub: String) { self.pub = pub; self.encPub = encPub } }

    final class Peer {
        let pub: String
        let keys: LanCable.Pair
        var addr: sockaddr_in?
        var token: String?
        var app: String?
        var seen: Int64 = 0
        let replay = LanCable.Replay()
        var parts: [Int64: (at: Int64, got: [String?])] = [:]
        init(pub: String, keys: LanCable.Pair) { self.pub = pub; self.keys = keys }
    }

    public static let hiEveryMs: Int64 = 30_000
    public static let forgetMs: Int64 = 90_000
    private static let piece = 1000
    private static let maxPieces = 64

    private let myPub: String
    private let keys: DeviceKeys
    private let members: @Sendable () async -> [Member]
    private let myToken: @Sendable () -> String?
    private let app: String?
    private let onSignal: @Sendable (String, String?, JSON) -> Void
    private let onPeer: (@Sendable (String, String?, String?) -> Void)?
    private let port: UInt16
    private let group: String

    private let lock = NSLock()
    private var peers: [String: Peer] = [:]
    private var gsock: Int32 = -1
    private var usock: Int32 = -1
    private var sources: [DispatchSourceRead] = []
    private var hiTask: Task<Void, Never>?
    private let queue = DispatchQueue(label: "dotrino.lan.signals")
    private var n = nowMs() * 1000
    public private(set) var sent = 0, received = 0, dropped = 0

    public init(myPub: String, keys: DeviceKeys, members: @escaping @Sendable () async -> [Member], myToken: @escaping @Sendable () -> String?,
                app: String? = nil, port: UInt16 = LanCable.signalsPort, group: String = LanCable.group,
                onPeer: (@Sendable (String, String?, String?) -> Void)? = nil,
                onSignal: @escaping @Sendable (String, String?, JSON) -> Void) {
        self.myPub = myPub; self.keys = keys; self.members = members; self.myToken = myToken; self.app = app
        self.port = port; self.group = group; self.onPeer = onPeer; self.onSignal = onSignal
    }

    private func next() -> Int64 { lock.lock(); defer { lock.unlock() }; n += 1; return n }

    /// The IPv4 addresses of the interfaces that are up, not loopback and do multicast.
    private static func interfaceAddrs() -> [in_addr] {
        var out: [in_addr] = []
        var list: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&list) == 0, let first = list else { return out }
        defer { freeifaddrs(list) }
        var p: UnsafeMutablePointer<ifaddrs>? = first
        while let i = p {
            let f = Int32(i.pointee.ifa_flags)
            if let a = i.pointee.ifa_addr, a.pointee.sa_family == UInt8(AF_INET), f & IFF_UP != 0, f & IFF_LOOPBACK == 0, f & IFF_MULTICAST != 0 {
                out.append(a.withMemoryRebound(to: sockaddr_in.self, capacity: 1) { $0.pointee.sin_addr })
            }
            p = i.pointee.ifa_next
        }
        return out
    }

    private static func udp(bindPort: UInt16, reuse: Bool) throws -> Int32 {
        let s = socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP)
        guard s >= 0 else { throw ProxyError("lan: no UDP here", code: "no-lan") }
        var one: Int32 = 1
        if reuse {
            setsockopt(s, SOL_SOCKET, SO_REUSEADDR, &one, socklen_t(MemoryLayout<Int32>.size))
            setsockopt(s, SOL_SOCKET, SO_REUSEPORT, &one, socklen_t(MemoryLayout<Int32>.size))
        }
        var a = sockaddr_in()
        a.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        a.sin_family = sa_family_t(AF_INET)
        a.sin_port = bindPort.bigEndian
        a.sin_addr = in_addr(s_addr: INADDR_ANY)
        let r = withUnsafePointer(to: &a) { $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { bind(s, $0, socklen_t(MemoryLayout<sockaddr_in>.size)) } }
        guard r == 0 else { close(s); throw ProxyError("lan: cannot listen for local signals (errno \(errno))", code: "no-lan") }
        var ttl: UInt8 = 1
        setsockopt(s, IPPROTO_IP, IP_MULTICAST_TTL, &ttl, socklen_t(1))
        var loop: UInt8 = 1
        setsockopt(s, IPPROTO_IP, IP_MULTICAST_LOOP, &loop, socklen_t(1))
        return s
    }

    /// Joins the group, listens and starts saying `hi`. Throws `no-lan` when this network has no UDP.
    public func start() throws {
        let g = try Self.udp(bindPort: port, reuse: true)
        var mreq = ip_mreq()
        mreq.imr_multiaddr = in_addr(s_addr: inet_addr(group))
        let ifs = Self.interfaceAddrs()
        for a in (ifs.isEmpty ? [in_addr(s_addr: INADDR_ANY)] : ifs) {
            mreq.imr_interface = a
            setsockopt(g, IPPROTO_IP, IP_ADD_MEMBERSHIP, &mreq, socklen_t(MemoryLayout<ip_mreq>.size))
        }
        // EVERYTHING GOES OUT OF A PORT OF ITS OWN (proxy-client 0.61.2): every process of the
        // machine listens on the group's port and unicast to it reaches only one of them; replies
        // go to the source port, so leaving from this one they come back here and nowhere else.
        let u: Int32
        do { u = try Self.udp(bindPort: 0, reuse: false) } catch { close(g); throw error }
        lock.withLock { gsock = g; usock = u }
        for s in [g, u] {
            let src = DispatchSource.makeReadSource(fileDescriptor: s, queue: queue)
            src.setEventHandler { [weak self] in self?.readOne(s) }
            src.resume()
            sources.append(src)
        }
        hiTask = Task { [weak self] in
            while !Task.isCancelled {
                await self?.hi()
                try? await Task.sleep(nanoseconds: UInt64(Self.hiEveryMs) * 1_000_000)
            }
        }
    }

    public func stop() {
        hiTask?.cancel(); hiTask = nil
        sources.forEach { $0.cancel() }; sources = []
        let (g, u) = lock.withLock { () -> (Int32, Int32) in let r = (gsock, usock); gsock = -1; usock = -1; return r }
        if g >= 0 { close(g) }
        if u >= 0 { close(u) }
    }

    /// One datagram; they are handled one at a time, in order, on `queue` (in parallel, a later
    /// one finishing first made the earlier one look like a replay).
    private func readOne(_ s: Int32) {
        var buf = [UInt8](repeating: 0, count: LanCable.maxPacket + 1)
        var from = sockaddr_in()
        var len = socklen_t(MemoryLayout<sockaddr_in>.size)
        let got = withUnsafeMutablePointer(to: &from) { p in
            p.withMemoryRebound(to: sockaddr.self, capacity: 1) { recvfrom(s, &buf, buf.count, 0, $0, &len) }
        }
        guard got > 0, got <= LanCable.maxPacket else { return }
        let data = Data(buf[0..<got])
        let sem = DispatchSemaphore(value: 0)
        Task { await self.onPacket(data, from: from); sem.signal() }
        sem.wait()
    }

    /// The members with their pair keys (computed once per member). Who left the record is gone.
    private func peerList() async -> [Peer] {
        let list = await members().filter { !$0.pub.isEmpty && !$0.encPub.isEmpty && !Delegation.samePubkey($0.pub, myPub) }
        var out: [Peer] = []
        for m in list {
            if let p = lock.withLock({ peers[m.pub] }) { out.append(p); continue }
            guard let pk = try? Crypto.agreementKey(jwk: m.encPub), let secret = try? keys.agree(pk) else { continue }
            let p = Peer(pub: m.pub, keys: LanCable.pairKeys(sharedSecret: secret, myPub: myPub, theirPub: m.pub))
            lock.withLock { peers[m.pub] = p }
            out.append(p)
        }
        let keep = Set(list.map(\.pub))
        lock.withLock { peers = peers.filter { keep.contains($0.key) } }
        return out
    }

    private func send(_ bytes: Data, to addr: sockaddr_in? = nil) {
        let u = lock.withLock { usock }
        guard u >= 0 else { return }
        sent += 1
        func out(_ a: sockaddr_in) {
            var a = a
            _ = bytes.withUnsafeBytes { b in
                withUnsafePointer(to: &a) { $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                    sendto(u, b.baseAddress, bytes.count, 0, $0, socklen_t(MemoryLayout<sockaddr_in>.size)) } }
            }
        }
        if let addr { out(addr); return }
        var g = sockaddr_in()
        g.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        g.sin_family = sa_family_t(AF_INET)
        g.sin_port = port.bigEndian
        g.sin_addr = in_addr(s_addr: inet_addr(group))
        let ifs = Self.interfaceAddrs()
        if ifs.isEmpty { out(g); return }
        for var i in ifs {
            setsockopt(u, IPPROTO_IP, IP_MULTICAST_IF, &i, socklen_t(MemoryLayout<in_addr>.size))
            out(g)
        }
    }

    private func alive(_ p: Peer) -> Bool { p.addr != nil && nowMs() - p.seen < Self.forgetMs }

    /// `hi` to every member (or, by unicast, to one that just arrived).
    public func hi(only: String? = nil) async {
        let list: [Peer] = only != nil ? (lock.withLock { peers[only!] }.map { [$0] } ?? []) : await peerList()
        guard !list.isEmpty else { return }
        let body: JSON = ["t": "hi", "pub": .string(myPub), "token": myToken().map { .string($0) } ?? .null,
                          "app": app.map { .string($0) } ?? .null, "n": .int(next())]
        var packet = Data()
        for p in list { if let e = try? LanCable.seal(p.keys.send, body.text) { packet += e } }
        send(packet, to: only != nil ? list[0].addr : nil)
    }

    /// Whether the member with that proxy token is on this network now.
    public func hasToken(_ token: String) -> Bool { lock.withLock { peers.values.contains { $0.token == token && alive($0) } } }

    /// Sends a signal to a member on this network; false if it is not here.
    @discardableResult
    public func sendSignal(_ token: String, _ body: JSON) -> Bool {
        guard let p = lock.withLock({ peers.values.first { $0.token == token && alive($0) } }), let addr = p.addr else { return false }
        let text = Array(body.text.utf16)
        let pieces = max(1, (text.count + Self.piece - 1) / Self.piece)
        guard pieces <= Self.maxPieces else { return false }
        let id = next()
        for i in 0..<pieces {
            // Pieces cut by UTF-16 units, as JS `slice` does.
            let d = String(decoding: text[(i * Self.piece)..<min(text.count, (i + 1) * Self.piece)], as: UTF16.self)
            let msg: JSON = ["t": "sig", "to": .string(p.pub), "n": .int(next()), "id": .int(id), "i": .int(Int64(i)), "of": .int(Int64(pieces)), "d": .string(d)]
            if let e = try? LanCable.seal(p.keys.send, msg.text) { send(e, to: addr) }
        }
        return true
    }

    private func onPacket(_ buf: Data, from: sockaddr_in) async {
        let entries = LanCable.unpack(buf)
        guard !entries.isEmpty else { return }
        let list = await peerList()
        for e in entries {
            for p in list where LanCable.isFor(p.keys.recv, e) {
                guard let text = LanCable.open(p.keys.recv, e), let body = try? JSON.parse(text), let num = body["n"]?.int, p.replay.accept(num) else {
                    dropped += 1; continue
                }
                received += 1
                onBody(p, body, from: from)
                break
            }
        }
    }

    private func onBody(_ p: Peer, _ body: JSON, from: sockaddr_in) {
        switch body["t"]?.string {
        case "hi":
            guard Delegation.samePubkey(body["pub"]?.string, p.pub) else { return }
            let fresh = lock.withLock { !alive(p) }
            lock.withLock { p.addr = from; p.token = body["token"]?.string; p.app = body["app"]?.string; p.seen = nowMs() }
            onPeer?(p.pub, p.token, p.app)
            // The one that just arrived gets an answer now, so it does not wait 30 s to see us.
            if fresh { Task { await self.hi(only: p.pub) } }
        case "sig":
            guard Delegation.samePubkey(body["to"]?.string, myPub),
                  let of = body["of"]?.int, let i = body["i"]?.int, let id = body["id"]?.int, let d = body["d"]?.string,
                  (1...Int64(Self.maxPieces)).contains(of), i >= 0, i < of else { return }
            let now = nowMs()
            let whole: String? = lock.withLock {
                p.parts = p.parts.filter { now - $0.value.at <= 30_000 }
                var acc = p.parts[id] ?? (at: now, got: [String?](repeating: nil, count: Int(of)))
                guard acc.got.count == Int(of) else { return nil }
                acc.got[Int(i)] = d
                if acc.got.contains(where: { $0 == nil }) { p.parts[id] = acc; return nil }
                p.parts[id] = nil
                return acc.got.map { $0! }.joined()
            }
            guard let whole, let parsed = try? JSON.parse(whole), parsed.object != nil else { return }
            onSignal(p.pub, p.token, parsed)
        default: return
        }
    }
}
