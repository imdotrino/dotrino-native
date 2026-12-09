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
        for host in ["ko-fi.com", "evil-dotrino.com", "dotrino.com.example.org"] {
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
