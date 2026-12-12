import Foundation

/// WHICH OF THE PHONE'S ACCOUNTS HAVE SOMETHING UNREAD IN THIS APP, by their local id. An app runs
/// with one account at a time, so what it knows of the others is what it wrote down here: the ring
/// named one (`account`), or it was left with something unread. The bar shows them
/// (`DotrinoTopbar(waiting:)`). Only ids: never who wrote nor what. Same as `WaitingAccounts.kt`.
public struct WaitingAccounts: @unchecked Sendable {
    public static let changed = Notification.Name("dotrino.waiting.changed")
    private static let key = "dotrino.waiting.accounts"
    private static let lock = NSLock()
    private let defaults: UserDefaults
    public init(defaults: UserDefaults = .standard) { self.defaults = defaults }

    public func all() -> Set<String> { Set(defaults.stringArray(forKey: Self.key) ?? []) }

    /// The ring says yes; whoever has the account open says whether something is left.
    public func set(_ pid: String, _ waiting: Bool) { write { waiting ? $0.union([pid]) : $0.subtracting([pid]) } }

    /// Accounts the phone no longer has are forgotten.
    public func keepOnly(_ pids: [String]) { write { $0.intersection(pids) } }

    private func write(_ f: (Set<String>) -> Set<String>) {
        let moved: Bool = Self.lock.withLock {
            let now = all(), next = f(now)
            if next == now { return false }
            defaults.set(next.sorted(), forKey: Self.key)
            return true
        }
        if moved { NotificationCenter.default.post(name: Self.changed, object: nil) }
    }
}
