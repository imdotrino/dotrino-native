import DotrinoNative
import SwiftUI
import WebKit

/// A PAGE OF THE ECOSYSTEM INSIDE THE APP, with the phone's identity: open your profile, create
/// one, adopt one, sign in. They are web (profile.dotrino.com / vault.dotrino.com, the same for
/// every app), so a WebView is right here (CONVENCIONES §16.2: WebView only for content that IS
/// web). [IdentityWebBridge] makes it the SAME identity and not another one. Same as
/// `DotrinoWebActivity.kt`.
public struct DotrinoWebSheet: View {
    let url: URL
    let onClose: () -> Void
    @ObservedObject private var lang = DotrinoLang.shared

    public init(url: URL, onClose: @escaping () -> Void) { self.url = url; self.onClose = onClose }

    public var body: some View {
        VStack(spacing: 0) {
            HStack {
                Button { onClose() } label: { Image(systemName: "xmark").font(.system(size: 18, weight: .semibold)) }
                    .foregroundColor(DotrinoPalette.fg).frame(width: 44, height: 44)
                    .accessibilityLabel(lang.text("dotrino_support_close", in: .module))
                    .accessibilityIdentifier("web-close")
                Text(lang.text("dotrino_profile_cta", in: .module)).font(.headline).foregroundColor(DotrinoPalette.fg)
                Spacer()
            }
            .padding(.horizontal, 8).frame(height: 52).background(DotrinoPalette.card)
            IdentityWebView(url: url)
        }
        .background(DotrinoPalette.bg.ignoresSafeArea())
    }
}

/// The WKWebView with the identity bridge; outside `*.dotrino.com` goes to the system browser.
struct IdentityWebView: UIViewRepresentable {
    let url: URL

    func makeCoordinator() -> Coordinator { Coordinator() }

    func makeUIView(context: Context) -> WKWebView {
        let cfg = WKWebViewConfiguration()
        cfg.websiteDataStore = .default()
        cfg.allowsInlineMediaPlayback = true
        // What the page sees as `window.DotrinoNative` (only on *.dotrino.com): it tells the page it runs
        // inside a native app, so `@dotrino/support` hides «Donate» and anything that sells (App Review
        // 2.5.19 / 3.1.1, Songbook 0.1.13 rejected on 2026-12-09). Same object as the Dotrino app's.
        let version = Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? ""
        cfg.userContentController.addUserScript(WKUserScript(source: Self.nativeShim(version: version),
                                                             injectionTime: .atDocumentStart, forMainFrameOnly: false))
        IdentityWebBridge.install(cfg)
        let w = WKWebView(frame: .zero, configuration: cfg)
        w.navigationDelegate = context.coordinator
        w.uiDelegate = context.coordinator
        w.load(URLRequest(url: url))
        return w
    }

    func updateUIView(_ w: WKWebView, context: Context) {}

    static func nativeShim(version: String) -> String {
        let v = version.replacingOccurrences(of: "\\", with: "").replacingOccurrences(of: "'", with: "")
        return """
        if (/(^|\\.)dotrino\\.com$/.test(location.hostname)) {
          window.DotrinoNative = { platform: function () { return 'ios' }, version: function () { return '\(v)' }, pushToken: function () { return null } }
        }
        """
    }

    /// The pages an app may open INSIDE (CONVENCIONES §16.5): only these, and each one hides its
    /// payments when it sees `window.DotrinoNative`. A page joins the list only after checking that.
    static let ownHosts: Set<String> = ["profile.dotrino.com", "vault.dotrino.com", "id.dotrino.com"]
    /// Never opened, not even in Safari: they collect money (App Review 3.1.1 / 2.5.19). Every other
    /// Dotrino page carries the support coin with Ko-fi when it is not inside the app, so it is not
    /// opened outside either.
    static let paymentHosts: Set<String> = ["ko-fi.com", "paypal.com", "paypal.me", "patreon.com", "buymeacoffee.com", "stripe.com", "payphonetodoesposible.com"]

    enum Route: Equatable { case inside, safari, blocked }

    static func route(_ u: URL, mainFrame: Bool) -> Route {
        if u.scheme == "about" || u.scheme == "blob" || u.scheme == "data" { return .inside }
        guard u.scheme == "https", let h = u.host?.lowercased() else { return .blocked }
        let dotrino = h == "dotrino.com" || h.hasSuffix(".dotrino.com")
        if paymentHosts.contains(where: { h == $0 || h.hasSuffix("." + $0) }) { return .blocked }
        // Iframes of the ecosystem (id, store) load inside; a third-party iframe does not.
        if !mainFrame { return dotrino ? .inside : .blocked }
        if ownHosts.contains(h) { return .inside }
        return dotrino ? .blocked : .safari
    }

    final class Coordinator: NSObject, WKNavigationDelegate, WKUIDelegate {
        func webView(_ w: WKWebView, decidePolicyFor a: WKNavigationAction, decisionHandler: @escaping (WKNavigationActionPolicy) -> Void) {
            guard let u = a.request.url else { decisionHandler(.cancel); return }
            switch IdentityWebView.route(u, mainFrame: a.targetFrame?.isMainFrame ?? true) {
            case .inside: decisionHandler(.allow)
            case .safari: decisionHandler(.cancel); UIApplication.shared.open(u)
            case .blocked: decisionHandler(.cancel); print("dotrino-native: web sheet blocked \(u.host ?? u.absoluteString)")
            }
        }
        /// The camera (scanning a pairing QR), only for the ecosystem's pages.
        func webView(_ w: WKWebView, requestMediaCapturePermissionFor origin: WKSecurityOrigin, initiatedByFrame frame: WKFrameInfo,
                     type: WKMediaCaptureType, decisionHandler: @escaping (WKPermissionDecision) -> Void) {
            decisionHandler(origin.host == "dotrino.com" || origin.host.hasSuffix(".dotrino.com") ? .grant : .deny)
        }
    }
}
