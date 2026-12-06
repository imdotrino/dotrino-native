import Foundation

/// A DRAWER THIS DEVICE MAY READ, as the vault serves it: today `transport`. The port of
/// `openDrawer` / `verifyResponder` of `@dotrino/vault/drawer` and `sealKeyAt` of the acta (same
/// as `VaultDrawer.kt`): the checks a service makes.
public enum VaultDrawer {
    public struct DrawerError: Error, CustomStringConvertible {
        public let description: String
        public let code: String
        public init(_ d: String, code: String) { description = d; self.code = code }
    }

    /// `sealKeyAt`: the key that signed envelopes when the record was at `seq`. With `vault`, the
    /// sealing key of THAT vault (it must still be allowed to seal).
    public static func sealKeyAt(_ acta: JSON?, _ seq: Int64?, vault: String? = nil) -> String? {
        guard let acta, let seq, seq >= 1, seq <= (acta["seq"]?.int ?? 0) else { return nil }
        let sealKeys = acta["sealKeys"]?.array ?? []
        if let vault {
            guard let m = (acta["members"]?.array ?? []).first(where: { Delegation.samePubkey($0["pub"]?.string, vault) }),
                  let pub = m["pub"]?.string, Acta.memberCan(acta, pub, "sealer") else { return nil }
            if let sp = m["sealPub"]?.string, seq >= (m["sealSince"]?.int ?? .max) { return sp }
            for k in sealKeys {
                guard let by = k["by"]?.string, Delegation.samePubkey(by, pub) else { continue }
                if seq >= (k["from"]?.int ?? .max) && seq <= (k["to"]?.int ?? -1) { return k["pub"]?.string }
            }
            return nil
        }
        if let sp = acta["sealPub"]?.string, seq >= (acta["sealSince"]?.int ?? .max) { return sp }
        for k in sealKeys where k["by"]?.string == nil {
            if seq >= (k["from"]?.int ?? .max) && seq <= (k["to"]?.int ?? -1) { return k["pub"]?.string }
        }
        return nil
    }

    private static func known(_ acta: JSON, _ master: String, _ sealers: [String]?) -> Bool {
        guard let by = acta["sealedBy"]?.string else { return false }
        return Delegation.samePubkey(by, master) || (sealers ?? []).contains { Delegation.samePubkey($0, by) }
    }

    /// WHO ANSWERED, AND MAY IT? The record sealed by a vault this device knows, never going back,
    /// and the body signed by the sealing key the record names for that `seq` — or, from a
    /// replica, by a member with `replica`, and only for a device that already knows the account.
    public static func verifyResponder(body: JSON, seal: JSON?, acta: JSON?, master: String, knownSeq: Int64?, knownSealers: [String]?) throws {
        guard let sig = seal?["sig"]?.string else { throw DrawerError("the reply carries no sealing signature: this vault is too old to serve (update it)", code: "no-seal") }
        guard let acta else { throw DrawerError("the reply carries no record: cannot tell which key was allowed to sign it", code: "no-record") }
        guard known(acta, master, knownSealers) else { throw DrawerError("the record was not sealed by a vault this device knows: refusing the reply", code: "unknown-sealer") }
        if let why = Acta.verify(acta) { throw DrawerError("the record does not verify (\(why))", code: "bad-record") }
        if let k = knownSeq, let s = acta["seq"]?.int, s < k { throw DrawerError("the record went backwards (#\(s) after #\(k)): refusing the reply", code: "stale-record") }
        if let by = seal?["by"]?.string {
            guard knownSeq != nil else { throw DrawerError("a replica answered, and this device has never seen the account: ask the vault itself the first time", code: "replica-unknown-account") }
            guard Acta.memberCan(acta, by, "replica") else { throw DrawerError("the reply comes from a device the record does not allow to serve as a replica", code: "not-replica") }
            guard Crypto.verify(publickey: by, data: body, signature: sig) else { throw DrawerError("the replica signature does not check out", code: "bad-signature") }
            return
        }
        guard let sealSeq = seal?["seq"]?.int else { throw DrawerError("the reply carries no sealing signature: this vault is too old to serve (update it)", code: "no-seal") }
        guard let pub = sealKeyAt(acta, sealSeq, vault: seal?["vault"]?.string) else { throw DrawerError("the record names no sealing key for #\(sealSeq)", code: "no-seal-key") }
        guard Crypto.verify(publickey: pub, data: body, signature: sig) else { throw DrawerError("the reply signature does not check out against the key the record names", code: "bad-signature") }
    }

    /// `openDrawer`: every value of the bundle, opened with this device's encryption key. One key
    /// per generation; each envelope's signature checked against the sealing key the record names.
    public static func open(_ sealed: JSON, acta: JSON?, master: String, sealers: [String]?, ns: String,
                            openWrap: (JSON) throws -> String) throws -> [String: String] {
        var byGen: [String: [Int64: JSON]] = ["ns": [:], "dev": [:]]
        func add(_ which: String, _ info: JSON?) { if let w = info?["wrap"], w.object != nil { byGen[which]![info?["gen"]?.int ?? 0] = w } }
        add("ns", sealed["ns"]); add("dev", sealed["dev"])
        for which in ["ns", "dev"] { for i in sealed["wraps"]?[which]?.array ?? [] { add(which, i) } }
        var opened: [String: [Int64: String]] = ["ns": [:], "dev": [:]]
        func cekFrom(_ which: String, _ gen: Int64) throws -> String? {
            if let c = opened[which]![gen] { return c }
            let m = byGen[which]!
            guard let wrap = m[gen] ?? (m.count == 1 ? m.values.first : nil) else { return nil }
            let c = try openWrap(wrap)
            opened[which]![gen] = c
            return c
        }
        let checkable = acta.map { known($0, master, sealers) && Acta.verify($0) == nil } ?? false
        var out: [String: String] = [:]
        for (key, e) in sealed["entries"]?.object ?? [:] {
            guard let env = e["e"], env.object != nil else {
                if e["v"]?.string == nil { throw DrawerError("\(key): the entry has no envelope", code: "bad-entry") }
                throw DrawerError("\(key) arrived in the clear: since 2026-09-02 every variable travels sealed — rewrite it in the vault (dotrino-vault unlock, then secret set \(ns) \(key) …) or remove it", code: "plaintext-var")
            }
            let owner = e["owner"]?.string
            let which = (owner ?? "").hasPrefix("dev:") ? "dev" : "ns"
            let gen = e["gen"]?.int ?? env["gen"]?.int ?? 0
            if checkable, let seal = e["seal"], let sig = seal["sig"]?.string {
                guard let pub = sealKeyAt(acta, seal["seq"]?.int, vault: seal["vault"]?.string) else {
                    throw DrawerError("\(key): the record has no sealing key for #\(seal["seq"]?.int ?? 0) (the envelope claims a record that does not exist)", code: "no-seal-key")
                }
                var data: [String: JSON] = ["key": .string(key), "gen": .int(gen), "iv": env["iv"] ?? .null, "ct": env["ct"] ?? .null]
                if let owner { data["owner"] = .string(owner) }
                guard Crypto.verify(publickey: pub, data: .object(data), signature: sig) else {
                    throw DrawerError("\(key): the envelope signature does not check out — it did not come from this vault", code: "bad-envelope")
                }
            }
            guard let cek = try cekFrom(which, gen) else {
                throw DrawerError("no key to open \(key): this device has no wrapping in its drawer — open the vault (dotrino-vault unlock) so it hands it the key", code: "no-wrapping")
            }
            out[key] = try Crypto.decryptWithCek(cek, envelope: env)
        }
        return out
    }
}
