import WebKit
#if canImport(UIKit)
import UIKit
#endif

/// Keeps one hidden WebView warm. Each host supplies its permanent scheme handlers and only
/// reveals the view after the current selection's headword and definition are ready.
@MainActor public final class SuiPopupWebViewPool: NSObject, WKNavigationDelegate {
    private let makeView: @MainActor () -> WKWebView
    private var idle: WKWebView?
    private var clearing: WKNavigation?
    #if os(macOS)
    private var pressure: DispatchSourceMemoryPressure?
    #endif

    public init(makeView: @escaping @MainActor () -> WKWebView) {
        self.makeView = makeView
        super.init()
        #if canImport(UIKit)
        NotificationCenter.default.addObserver(self, selector: #selector(discard),
            name: UIApplication.didReceiveMemoryWarningNotification, object: nil)
        #elseif os(macOS)
        let source = DispatchSource.makeMemoryPressureSource(eventMask: [.warning, .critical], queue: .main)
        source.setEventHandler { [weak self] in self?.discard() }
        source.resume()
        pressure = source
        #endif
    }

    public func warmup() {
        guard idle == nil else { return }
        // A newly created view has never displayed a card. It can be checked out even
        // while its WebKit process starts; only previously used views need clearance.
        let fresh = makeView()
        fresh.isHidden = true
        fresh.navigationDelegate = self
        idle = fresh
        fresh.loadHTMLString("<!doctype html><title></title>", baseURL: nil)
    }

    var hasPreparedView: Bool { idle != nil && clearing == nil }

    public func take() -> WKWebView {
        if hasPreparedView, let view = idle {
            idle = nil
            view.isHidden = true
            view.navigationDelegate = nil
            view.stopLoading()
            return view
        }
        // A recycled view can still contain the last dictionary document until the blank
        // navigation finishes. An immediate reopen gets a fresh view in that interval.
        let view = makeView()
        view.isHidden = true
        return view
    }

    public func recycle(_ view: WKWebView) {
        guard idle !== view else { return }
        view.isHidden = true
        view.navigationDelegate = nil
        view.uiDelegate = nil
        view.configuration.userContentController.removeAllScriptMessageHandlers()
        view.configuration.userContentController.removeAllUserScripts()
        view.stopLoading()
        #if canImport(UIKit)
        view.resignFirstResponder()
        #endif
        guard idle == nil else { return }
        idle = view
        view.navigationDelegate = self
        clearing = view.loadHTMLString("<!doctype html><title></title>", baseURL: nil)
        if clearing == nil { discard() }
    }

    @objc public func discard() {
        idle?.navigationDelegate = nil
        idle?.stopLoading()
        idle = nil
        clearing = nil
    }

    public func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
        guard webView === idle, navigation === clearing else { return }
        if webView.canGoBack || webView.canGoForward {
            discard()
        } else {
            clearing = nil
        }
    }

    public func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) {
        if webView === idle && navigation === clearing { discard() }
    }

    public func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) {
        if webView === idle && navigation === clearing { discard() }
    }

    public func webViewWebContentProcessDidTerminate(_ webView: WKWebView) {
        if webView === idle { discard() }
    }
}
