import JavaScriptCore
import XCTest
@testable import DotrinoNativeUI

/// The pages of the ecosystem opened inside an app (profile, vault) hide «Donate» and anything that
/// sells only when they see `window.DotrinoNative.platform()` (`@dotrino/support/policy`). Without it
/// App Store rejected Songbook 0.1.13 (2.5.19, 2026-12-09): the profile page showed the Ko-fi coin.
final class WebSheetNativeFlagTests: XCTestCase {
    private func platform(on host: String) -> String? {
        let ctx = JSContext()!
        ctx.evaluateScript("var window = this; var location = { hostname: '\(host)' };")
        ctx.evaluateScript(IdentityWebView.nativeShim(version: "1.2.3"))
        // The same check as noDonations() in @dotrino/support/src/policy.js.
        let r = ctx.evaluateScript("window.DotrinoNative && typeof window.DotrinoNative.platform === 'function' ? window.DotrinoNative.platform() : null")
        return r?.isNull == false ? r?.toString() : nil
    }

    func testEcosystemPagesSeeIos() {
        for host in ["profile.dotrino.com", "vault.dotrino.com", "dotrino.com", "id.dotrino.com"] {
            XCTAssertEqual(platform(on: host), "ios", host)
        }
    }

    func testOtherSitesDoNot() {
        for host in ["shop.example", "evil-dotrino.com", "dotrino.com.example.org"] {
            XCTAssertNil(platform(on: host), host)
        }
    }

    func testVersionIsTheApps() {
        let ctx = JSContext()!
        ctx.evaluateScript("var window = this; var location = { hostname: 'profile.dotrino.com' };")
        ctx.evaluateScript(IdentityWebView.nativeShim(version: "0.1.26"))
        XCTAssertEqual(ctx.evaluateScript("window.DotrinoNative.version()")?.toString(), "0.1.26")
    }
}

/// What the web sheet opens inside, in Safari, or nowhere (CONVENCIONES §16.5).
final class WebSheetRouteTests: XCTestCase {
    private func r(_ s: String, main: Bool = true) -> DotrinoWebRoute.Route { DotrinoWebRoute.route(URL(string: s)!, mainFrame: main) }

    func testOwnPagesInside() {
        XCTAssertEqual(r("https://profile.dotrino.com/create"), .inside)
        XCTAssertEqual(r("https://vault.dotrino.com/d"), .inside)
        XCTAssertEqual(r("https://id.dotrino.com/", main: false), .inside)
        XCTAssertEqual(r("https://store.dotrino.com/frame", main: false), .inside)
    }

    func testPaymentsNowhere() {
        for u in ["https://names.dotrino.com/", "https://accounts.dotrino.com/", "https://dotrino.com/", "https://wiki.dotrino.com/"] {
            XCTAssertEqual(r(u), .blocked, u)
        }
        XCTAssertEqual(r("https://shop.example/widget", main: false), .blocked)
        XCTAssertEqual(r("http://profile.dotrino.com/"), .blocked)
    }

    func testOtherSitesInSafari() {
        XCTAssertEqual(r("https://github.com/imdotrino/dotrino-songbook/issues"), .safari)
        XCTAssertEqual(r("https://evil.example/x", main: false), .blocked)
    }
}

final class WebRouteOwnTests: XCTestCase {
    func testAnAppPassesItsOwnPages() {
        let own: Set<String> = DotrinoWebRoute.ownHosts.union(["dotrino.com"])
        XCTAssertEqual(DotrinoWebRoute.route(URL(string: "https://dotrino.com/")!, mainFrame: true, own: own), .inside)
        XCTAssertEqual(DotrinoWebRoute.route(URL(string: "https://names.dotrino.com/")!, mainFrame: true, own: own), .blocked)
        XCTAssertEqual(DotrinoWebRoute.route(URL(string: "https://chess.dotrino.com/")!, mainFrame: true, own: own), .blocked)
    }
}
