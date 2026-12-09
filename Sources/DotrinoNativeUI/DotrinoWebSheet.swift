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

    final class Coordinator: NSObject, WKNavigationDelegate, WKUIDelegate {
        func webView(_ w: WKWebView, decidePolicyFor a: WKNavigationAction, decisionHandler: @escaping (WKNavigationActionPolicy) -> Void) {
            guard let u = a.request.url else { decisionHandler(.cancel); return }
            switch DotrinoWebRoute.route(u, mainFrame: a.targetFrame?.isMainFrame ?? true) {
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

/// WHERE A LINK OPENS in an iOS app (CONVENCIONES §16.5): inside, in Safari, or nowhere. Shared by the
/// web sheet and by any app with its own WebView (the Dotrino app passes its tabs as `own`).
public enum DotrinoWebRoute {
    /// The pages an app may open INSIDE: only these, and each one hides its payments when it sees
    /// `window.DotrinoNative`. A page joins the list only after checking that.
    public static let ownHosts: Set<String> = ["profile.dotrino.com", "vault.dotrino.com", "id.dotrino.com"]

    public enum Route: Equatable { case inside, safari, blocked }

    public static func route(_ u: URL, mainFrame: Bool, own: Set<String> = ownHosts) -> Route {
        if u.scheme == "about" || u.scheme == "blob" || u.scheme == "data" { return .inside }
        guard u.scheme == "https", let h = u.host?.lowercased() else { return .blocked }
        let dotrino = h == "dotrino.com" || h.hasSuffix(".dotrino.com")
        // Iframes of the ecosystem (id, store) load inside; a third-party iframe does not.
        if !mainFrame { return dotrino ? .inside : .blocked }
        if own.contains(h) { return .inside }
        // Any other Dotrino page carries the support coin when it is not inside the app: not opened.
        // The own pages link to nothing that collects money (they see window.DotrinoNative), so
        // there is no list of those sites here: naming them would put them in the binary.
        return dotrino ? .blocked : .safari
    }
}
