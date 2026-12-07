import Foundation

/// A pending request, as the vault lists it. [ctx] is already opened with my key, when it came sealed.
public struct Approval: Equatable, Sendable, Identifiable {
    public let id: String
    public let ns: String
    public let kind: String
    public let deviceId: String
    public let label: String
    public let exp: Int64
    public let ctx: JSON?
    /// Why the context could not be read, when it came but did not open (or was not sealed to me).
    public let ctxError: String?
}

/// Something that happened and the vault tells its approvers about (vaultd ≥ 0.147.0). Today only
/// `ev == "updated"`: something now runs `version`, and ran `from` before. It asks for nothing.
///
/// WHO updated: the vault itself when `product` is missing or is the vault's own; otherwise a
/// device of the record (an agent from npm), named by `label` / `deviceId`.
public struct VaultNotice: Equatable, Sendable, Identifiable {
    public static let vaultProduct = "@dotrino/vaultd"

    public let id: String
    public let ev: String
    public let version: String
    public let from: String
    public let ts: Int64
    public let product: String?
    public let deviceId: String?
    public let label: String?
    /// `log-anchor` only: the vault's log head (`logSeq` + its hash), sealed by the signer.
    public let logSeq: Int64?
    public let head: String?
    /// `log-anchor` only (vaultd ≥ 0.199.7): WHICH vault of the account it is (the ID of its master).
    public let vault: String?
    /// `delivered` only (vaultd ≥ 0.190.0): what an unattended device took — `secrets` of drawer `ns`, or `passwords`.
    public let ns: String?
    public let kind: String?
    /// `answered` only (vaultd ≥ 0.193.0): a request that was closed — `approved`, `denied`,
    /// `blocked`, `ignored`, `withdrawn` or `expired` — and who answered it (`by`, a device ID;
    /// `nil` when nobody did). `kind` is the kind of request, `ns` its drawer.
    public let outcome: String?
    public let by: String?
    /// `answered` only: the alias of who answered (`by` is its ID).
    public let byLabel: String?

    public init(id: String, ev: String, version: String, from: String, ts: Int64,
                product: String? = nil, deviceId: String? = nil, label: String? = nil,
                logSeq: Int64? = nil, head: String? = nil, vault: String? = nil, ns: String? = nil, kind: String? = nil,
                outcome: String? = nil, by: String? = nil, byLabel: String? = nil) {
        self.id = id; self.ev = ev; self.version = version; self.from = from; self.ts = ts
        self.product = product; self.deviceId = deviceId; self.label = label
        self.logSeq = logSeq; self.head = head; self.vault = vault; self.ns = ns; self.kind = kind
        self.outcome = outcome; self.by = by; self.byLabel = byLabel
    }

    /// «laptop (AB12-CD34)»: alias AND id (the owner, 2026-11-05); the one that exists if only one does.
    private static func named(_ label: String?, _ id: String?) -> String? {
        let l = (label?.isEmpty ?? true) ? nil : label
        let i = (id?.isEmpty ?? true) ? nil : id
        if let l, let i { return "\(l) (\(i))" }
        return l ?? i
    }

    /// Who answered a closed request (`answered`), alias and id; `nil` when nobody did (it expired).
    public var approver: String? { Self.named(byLabel, by) }

    /// The device that updated (or, for `delivered`, that took the keys; for `answered`, that asked), as it
    /// is shown: alias and id, «laptop (AB12-CD34)»; `nil` when it was the vault itself.
    public var device: String? {
        if ev != "delivered" && ev != "answered" { guard let product, !product.isEmpty, product != Self.vaultProduct else { return nil } }
        return Self.named(label, deviceId)
    }

    /// The `notices` of an `approvals` answer. A vault that does not send the field has no
    /// notices: that is an older vault, not an error. An entry without `id` or `ev` is dropped.
    public static func list(from body: JSON) -> [VaultNotice] {
        (body["notices"]?.array ?? []).compactMap { o in
            guard let id = o["id"]?.string, let ev = o["ev"]?.string else { return nil }
            return VaultNotice(id: id, ev: ev, version: o["version"]?.string ?? "", from: o["from"]?.string ?? "", ts: o["ts"]?.int ?? 0,
                               product: o["product"]?.string, deviceId: o["deviceId"]?.string, label: o["label"]?.string,
                               logSeq: o["logSeq"]?.int, head: o["head"]?.string, vault: o["vault"]?.string, ns: o["ns"]?.string, kind: o["kind"]?.string,
                               outcome: o["outcome"]?.string, by: o["by"]?.string, byLabel: o["byLabel"]?.string)
        }
    }
}

public struct Grant: Equatable, Sendable, Identifiable {
    public let id: String
    public let ns: String
    public let deviceId: String
    public let label: String
    public let exp: Int64
    public let uses: Int64
    public let ctx: JSON?
}

public struct VaultError: Error, CustomStringConvertible {
    public let description: String
    public let code: String
    public init(_ d: String, code: String) { description = d; self.code = code }
}

/// Calls go one at a time (see [VaultClient]).
actor AsyncLock {
    private var busy = false
    private var waiters: [CheckedContinuation<Void, Never>] = []

    func lock() async {
        if !busy { busy = true; return }
        await withCheckedContinuation { waiters.append($0) }
    }

    func unlock() {
        if waiters.isEmpty { busy = false } else { waiters.removeFirst().resume() }
    }
}

/// Talks to ONE account's vault over one [ProxyConnection]. Same messages as `vaultRpc` in
/// `@dotrino/identity/vault/remote.js`: `{ type, data: {…, publickey, ts}, signature, cert }`
/// to the vault's key, and the answer comes back to this connection.
///
/// The vault's answers carry no request id, so calls on one account go ONE AT A TIME (the
/// lock): with two in flight, the first answer would settle whichever asked first.
public final class VaultClient: @unchecked Sendable {
    public static let secrets = "vault.secrets"
    public static let secretsResult = "vault.secrets.result"
    public static let renewType = "vault.renew"
    public static let renewed = "vault.renewed"
    public static let errorType = "vault.error"
    public static let adminEvent = "vault.admin.event"
    public static let scopeApprove = "vault:approve"
    /// What the `transport` permission puts in the paper.
    public static let scopeTransport = "vault:secrets:transport"
    /// A drawer reply older (or newer) than this is refused: `DRAWER_FRESH_MS` of identity.
    public static let drawerFreshMs: Int64 = 5 * 60 * 1000
    /// The record does not let this key approve (yet): the owner has to give it `+approve`.
    public static let noApprove = "no-approve"

    private let keys: DeviceKeys
    private let conn: ProxyConnection
    private let onRenewed: (Account) -> Void
    /// Where a migration line goes (the request or the answer went in the clear). Defaults to stderr.
    public var onWarn: @Sendable (String) -> Void = { FileHandle.standardError.write(Data(($0 + "\n").utf8)) }
    private let gate = AsyncLock()
    private let stateLock = NSLock()
    private var _account: Account

    public var account: Account { stateLock.lock(); defer { stateLock.unlock() }; return _account }

    /// The record this phone already holds: the vaults to seal to come from the newer of it and the proxy's.
    private let knownActa: () -> JSON?

    /// [onRenewed] is called with the renewed account so the caller persists the new paper.
    public init(account: Account, keys: DeviceKeys, conn: ProxyConnection, knownActa: @escaping () -> JSON? = { nil },
                onRenewed: @escaping (Account) -> Void = { _ in }) {
        _account = account; self.keys = keys; self.conn = conn; self.onRenewed = onRenewed; self.knownActa = knownActa
    }

    private func rpc(_ sendType: String, _ okType: String, _ data: [String: JSON], timeout: TimeInterval = 15) async throws -> JSON {
        await gate.lock()
        do {
            let r = try await rpcUnlocked(sendType, okType, data, timeout: timeout)
            await gate.unlock()
            return r
        } catch {
            await gate.unlock()
            throw error
        }
    }

    private func rpcUnlocked(_ sendType: String, _ okType: String, _ data: [String: JSON], timeout: TimeInterval) async throws -> JSON {
        // SEALED (`VaultSeal`): the whole request to the account's vaults, the answer to `rek`.
        let replyKey = VaultSeal.ReplyKey()
        let a = account
        var d = data
        d["rek"] = .string(replyKey.encPub)
        d["publickey"] = .string(keys.publickey)
        d["ts"] = .int(nowMs())
        // `machine`: where this phone runs, so the vault shows it in its device list (vaultd ≥ 0.155.0).
        if let m = Machine.current { d["machine"] = m }
        let signed = JSON.object(d)
        let answer = OneShot<JSON>()
        let onWarn = self.onWarn
        // A BIG ANSWER COMES IN PARTS (`sendSealedTo` splits what passes 512 K, each part sealed on
        // its own): rejoined here. Until 0.54.1 a part had no `type`, was dropped, and the call
        // ended in «the vault did not reply» with the vault up (Seyacat's tablet, 2026-12-05).
        let parts = MessageParts()
        let off = conn.onMessage { m in
            var p = m.payload
            let sealed = VaultSeal.isSealed(p)
            if sealed {
                guard let opened = replyKey.open(p) else { return }   // sealed to someone else
                p = opened
                if MessageParts.isPart(p) {
                    do {
                        guard let whole = try parts.add(sender: m.from ?? "?", json: p) else { return }   // more to come
                        guard whole.object != nil else {
                            answer.finish(.failure(VaultError("the vault's answer in parts is not an object", code: "bad-part"))); return
                        }
                        p = whole
                    } catch let e as MessageParts.PartError {
                        answer.finish(.failure(VaultError("the vault's answer came in parts that did not join: \(e.description)", code: e.code))); return
                    } catch {
                        answer.finish(.failure(VaultError("the vault's answer came in parts that did not join: \(error)", code: "bad-part"))); return
                    }
                }
            }
            switch p["type"]?.string {
            case okType:
                // MIGRATION (expires 2026-12-15): an old vault answers in the clear.
                if !sealed {
                    guard VaultSeal.plainAllowed() else { return }
                    onWarn("[vault] reply \(okType) arrived UNSEALED from an old vault: tolerated only until 2026-12-15 — update the vault")
                }
                answer.finish(.success(p))
            case VaultClient.errorType:
                let msg = p["error"]?.string ?? "vault error"
                answer.finish(.failure(VaultError(msg, code: VaultClient.codeOf(msg))))
            default: break
            }
        }
        defer { off() }
        // The newer of the record this phone holds and the one the proxy keeps (verified): with only
        // the proxy's, an empty cache left nobody to seal to and the request went in the clear to a
        // single vault (Seyacat's tablet, 2026-12-05).
        var record = knownActa()
        if let kept = try await VaultSeal.accountRecord(conn, profileId: a.profileId ?? a.vault),
           (kept["seq"]?.int ?? 0) > (record?["seq"]?.int ?? 0) { record = kept }
        try await VaultSeal.send(conn, dest: a.vault, acta: record,
                                 payload: ["type": .string(sendType), "data": signed,
                                           "signature": .string(keys.sign(Canonical.stringify(signed))), "cert": a.cert],
                                 onWarn: onWarn)
        return try await answer.wait(timeout: timeout, onTimeout: VaultError("the vault did not reply (is it running?)", code: "vault-no-reply"))
    }

    /// THE STORE IN THE VAULT: [method] with [args] ENCRYPTED with the profile's content key,
    /// and the answer opened with the keyring. Without the key it stops (`no-content-key`).
    public func store(_ profile: Profile, _ method: String, _ args: JSON) async throws -> JSON {
        guard let (gen, cek) = profile.contentKey() else { throw VaultError("this device does not hold the profile content key yet", code: "no-content-key") }
        let enc = try Crypto.encryptWithCek(cek, gen: gen, args.text)
        let res = try await rpc("vault.store", "vault.store.result", ["op": "store", "method": .string(method), "enc": enc])
        guard let sealed = res["result"]?["__enc"], sealed.object != nil else {
            throw VaultError("the vault replied to the store without encrypting it", code: "vault-reply-unsealed")
        }
        return try JSON.parse(try profile.decryptWithKeyring(sealed))
    }

    /// `unauthorized: <reason>` → the reason, which is what can be acted on.
    static func codeOf(_ msg: String) -> String {
        guard let r = msg.range(of: #"^unauthorized: ([\w-]+)"#, options: .regularExpression) else { return "vault-error" }
        return String(msg[r].dropFirst("unauthorized: ".count))
    }

    /// Once, and only for a paper problem: after `+approve` the old paper does not carry
    /// `vault:approve`, and after a record change it is behind. A revoked device or one the
    /// record no longer lets approve is NOT retried — renewing cannot fix that, and retrying
    /// would only hide the reason.
    private func withPaper<T>(needs: String = VaultClient.scopeApprove, _ block: () async throws -> T) async throws -> T {
        do { return try await block() } catch let e as VaultError
            where ["scope", "stale-record", "untrusted-issuer", "expired", "legacy-cert-retired", "no-record"].contains(e.code) {
            _ = try await renew(needs: needs)
            return try await block()
        }
    }

    /// A new paper for my key. Accepted only if it is from the vault I enrolled with, for my key,
    /// and carries `needs` (`vault:approve` by default; `vault:secrets:transport` for the drawer).
    @discardableResult
    public func renew(needs: String = VaultClient.scopeApprove) async throws -> Account {
        let res = try await rpc(Self.renewType, Self.renewed, ["op": "renew"])
        guard let cert = res["cert"], cert.object != nil else { throw VaultError("the vault did not send a paper", code: "no-cert") }
        let a = account
        if let why = Delegation.check(cert, vault: a.vault, sub: keys.publickey, expectedScope: needs) {
            // A good paper without `vault:approve` is not a broken paper: the record simply
            // does not let this key approve yet (`+approve` is missing). Said as such, so the
            // screen can tell the owner what to do instead of «invalid renewed paper: scope».
            if why == "scope" && needs == Self.scopeApprove { throw VaultError("the record does not let this device approve", code: Self.noApprove) }
            if why == "scope" && needs == Self.scopeTransport { throw Self.noTransport() }
            throw VaultError("invalid renewed paper: \(why)", code: why)
        }
        var n = a
        n.cert = cert
        stateLock.withLock { _account = n }
        onRenewed(n)
        return n
    }

    private static func noTransport() -> VaultError {
        VaultError("the vault did not give this device the transport drawer: it serves it to every device of the account from vaultd 0.202.0", code: "no-transport-permission")
    }

    /// THE `transport` DRAWER, OPENED (`dotrino-proxy-client/docs/transporte-del-perfil.md` §3): the
    /// port of `requestDrawer` of `@dotrino/identity` (same as `VaultClient.kt`). Through
    /// `vault.secrets` with `publicOnly` (it does not ring the phone), the answer sealed to a fresh
    /// key and checked like a service checks it before anything in it is used. A paper older than
    /// the scope is renewed once (a vault before 0.202.0 still asks for it); refused, `no-transport-permission`.
    public func transportVars(ns: String = ProfileTransport.drawer) async throws -> [String: String] {
        do {
            return try await withPaper(needs: Self.scopeTransport) {
                let eph = VaultSeal.ReplyKey()
                let res = try await rpc(Self.secrets, Self.secretsResult,
                                        ["op": "secrets", "ns": .string(ns), "ek": .string(eph.encPub), "publicOnly": true], timeout: 20)
                guard let body = res["body"], body["op"]?.string == "secrets.result", body["ns"]?.string == ns else {
                    throw VaultDrawer.DrawerError("malformed drawer reply", code: "drawer-malformed")
                }
                guard let ts = body["ts"]?.int, abs(nowMs() - ts) <= Self.drawerFreshMs else { throw VaultDrawer.DrawerError("stale drawer reply", code: "drawer-stale") }
                // Opened BEFORE checking the signature: the outer envelope is to the fresh key, and the
                // record the signature is checked with travels inside. Nothing is used before that check.
                guard let enc = body["enc"], let payload = eph.openWrap(enc) else {
                    throw VaultDrawer.DrawerError("the drawer reply does not open with my key", code: "drawer-malformed")
                }
                let known = knownActa()
                let sealers = known.map { Acta.sealersOf($0) }
                let master = account.vault
                try VaultDrawer.verifyResponder(body: body, seal: res["seal"], acta: payload["acta"], master: master,
                                                knownSeq: known?["seq"]?.int, knownSealers: sealers)
                guard let sealed = payload["sealed"], sealed.object != nil else {
                    throw VaultDrawer.DrawerError("the vault served the drawer without envelopes (it is too old)", code: "drawer-unsealed")
                }
                return try VaultDrawer.open(sealed, acta: payload["acta"], master: master, sealers: sealers, ns: ns) { try Crypto.openWrap($0, keys: self.keys) }
            }
        } catch let e as VaultError where e.code == "scope" { throw Self.noTransport() }
    }

    private func secretsCall(_ data: [String: JSON]) async throws -> JSON {
        try await withPaper {
            let res = try await rpc(Self.secrets, Self.secretsResult, data)
            guard let body = res["body"], body.object != nil else { throw VaultError("the vault answered without a body", code: "no-body") }
            return body
        }
    }

    /// `notify`: whether this device receives request notifications. The vault records it and, to update itself, only asks for approval when some approver can actually find out (vaultd ≥ 0.145.0). `nil` says nothing and changes nothing.
    public func approvals(notify: Bool? = nil) async throws -> [Approval] {
        try await approvalsWithNotices(notify: notify).items
    }

    /// The same list, plus the vault's notices (e.g. «I updated myself»): one question, both answers.
    public func approvalsWithNotices(notify: Bool? = nil) async throws -> (items: [Approval], notices: [VaultNotice]) {
        var data: [String: JSON] = ["op": "approvals"]
        if let notify { data["notify"] = .bool(notify) }
        let body = try await secretsCall(data)
        return ((body["items"]?.array ?? []).compactMap(approvalOf), VaultNotice.list(from: body))
    }

    public func approve(_ id: String) async throws { try await answer("approve", id) }
    public func deny(_ id: String) async throws { try await answer("deny", id) }
    /// An INCIDENT (kind `incident`) is answered with block or deny (= ignore). Blocking keeps that device out of the vault and of every agent until the vault unblocks it (vaultd ≥ 0.142.0).
    public func block(_ id: String) async throws { try await answer("block", id) }

    private func answer(_ op: String, _ id: String) async throws {
        let body = try await secretsCall(["op": .string(op), "id": .string(id)])
        if body["ok"]?.bool != true { throw VaultError("the vault did not confirm the \(op)", code: "not-confirmed") }
    }

    public func grants() async throws -> [Grant] {
        let body = try await secretsCall(["op": "grants"])
        return (body["items"]?.array ?? []).compactMap { o in
            guard let id = o["id"]?.string else { return nil }
            return Grant(id: id, ns: o["ns"]?.string ?? "", deviceId: o["deviceId"]?.string ?? "", label: o["label"]?.string ?? "",
                         exp: o["exp"]?.int ?? 0, uses: o["uses"]?.int ?? 0, ctx: openCtx(o).0)
        }
    }

    public func revokeGrant(_ id: String) async throws {
        let body = try await secretsCall(["op": "grant-revoke", "id": .string(id)])
        if body["ok"]?.bool != true { throw VaultError("that approval was no longer active", code: "not-found") }
    }

    private func approvalOf(_ o: JSON) -> Approval? {
        guard let id = o["id"]?.string else { return nil }
        let (ctx, err) = openCtx(o)
        return Approval(id: id, ns: o["ns"]?.string ?? "", kind: o["kind"]?.string ?? "read", deviceId: o["deviceId"]?.string ?? "",
                        label: o["label"]?.string ?? "", exp: o["exp"]?.int ?? 0, ctx: ctx, ctxError: err)
    }

    /// The context comes sealed to MY encryption key; open it here. Not opening is said, never hidden.
    private func openCtx(_ o: JSON) -> (JSON?, String?) {
        if let c = o["ctx"], c.object != nil { return (c, nil) }
        if let wrap = o["ctxWrap"], wrap.object != nil, let env = o["ctxEnvelope"], env.object != nil {
            do {
                let c = try JSON.parse(Crypto.openSealed(wrap: wrap, envelope: env, keys: keys))
                return c.object != nil ? (c, nil) : (nil, "cannot-open")
            } catch { return (nil, "cannot-open") }
        }
        if o["ctxSealed"]?.bool == false { return (nil, o["ctxReason"]?.string ?? "not-sealed") }
        return (nil, nil)
    }
}

extension Profile {
    /// A client for this profile's vault over `conn` (already identified), or nil if this phone is not
    /// paired. `id` names the account in logs. The same one the backups and the profile's TURN use.
    public func vaultClient(_ conn: ProxyConnection, id: String = "app") -> VaultClient? {
        guard let link = vault else { return nil }
        let account = Account(id: id, name: "", profileId: profileId, vault: link.master, proxy: link.proxy, cert: link.cert, deviceId: link.deviceId)
        return VaultClient(account: account, keys: deviceKeys, conn: conn, knownActa: { [self] in self.record })
    }
}
