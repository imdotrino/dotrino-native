import Foundation

/// The vault's LOG ANCHOR, seen from the approver (vault ≥ 0.104.0, `lib/src/core/logAnchor.js`).
///
/// The vault's log is a hash chain, so rewriting or removing an entry in the middle shows; cutting
/// the END does not, because a prefix is still a valid chain. So every few hours the vault seals
/// its log head with the signer and sends it, quietly, to the devices with `approve`, which KEEP
/// the last one. Same piece as `LogAnchor.kt`: what an approver decides with a new anchor against
/// the last one it kept for that vault. `truncated` and `forked` are the alarm, and then the new
/// anchor is NOT kept: the good one is the old one.
public enum LogAnchor {
    public static let ev = "log-anchor"

    public enum Verdict: String, Sendable {
        case first, advanced, same, truncated, forked
        public var isAlarm: Bool { self == .truncated || self == .forked }
    }

    public static func compare(lastSeq: Int64?, lastHead: String?, seq: Int64, head: String) -> Verdict {
        guard let lastSeq, let lastHead else { return .first }
        if seq < lastSeq { return .truncated }
        if seq == lastSeq { return head == lastHead ? .same : .forked }
        return .advanced
    }

    /// The newest anchor OF EACH VAULT among the notices, by vault ID. Each vault of an account
    /// keeps its own log with its own count, so an anchor is only ever compared with one of the
    /// same vault: comparing a sibling's with another's raised a cut that did not exist
    /// (2026-12-06). An anchor that does not say its vault (vaultd < 0.199.7) is left out, for the
    /// same reason: there is nothing it can be compared with.
    public static func latestByVault(_ notices: [VaultNotice]) -> [String: VaultNotice] {
        var out: [String: VaultNotice] = [:]
        for n in notices where n.ev == ev && n.logSeq != nil && n.head != nil {
            guard let v = n.vault, !v.isEmpty else { continue }
            if let kept = out[v], kept.ts >= n.ts { continue }
            out[v] = n
        }
        return out
    }
}
