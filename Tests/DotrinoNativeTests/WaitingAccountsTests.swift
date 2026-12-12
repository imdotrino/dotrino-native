import XCTest
@testable import DotrinoNative

final class WaitingAccountsTests: XCTestCase {
    func testMarkedClearedAndForgotten() {
        let name = "waiting-\(UUID().uuidString)"
        let d = UserDefaults(suiteName: name)!
        defer { d.removePersistentDomain(forName: name) }
        let w = WaitingAccounts(defaults: d)
        var moved = 0
        let o = NotificationCenter.default.addObserver(forName: WaitingAccounts.changed, object: nil, queue: nil) { _ in moved += 1 }
        defer { NotificationCenter.default.removeObserver(o) }
        w.set("p1", true); w.set("p1", true); w.set("p2", true)
        XCTAssertEqual(WaitingAccounts(defaults: d).all(), ["p1", "p2"], "another instance reads the same")
        w.set("p1", false); w.keepOnly(["p9"])
        XCTAssertTrue(w.all().isEmpty)
        XCTAssertEqual(moved, 4, "the repeated one says nothing")
    }
}
