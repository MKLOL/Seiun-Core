import XCTest
import WebKit
@testable import SuiStudy

@MainActor final class PopupWebViewPoolTests: XCTestCase {
    private func waitUntil(file: StaticString = #filePath, line: UInt = #line, _ condition: () -> Bool) async throws {
        let deadline = ContinuousClock.now.advanced(by: .seconds(8))
        while !condition() && ContinuousClock.now < deadline { try await Task.sleep(nanoseconds: 10_000_000) }
        XCTAssertTrue(condition(), file: file, line: line)
    }

    func testImmediateReopenCannotGetTheOldDocumentOrItsBridge() async throws {
        let pool = SuiPopupWebViewPool { WKWebView() }
        let old = pool.take()
        let bridge = Bridge()
        old.configuration.userContentController.add(bridge, name: "previousCard")
        old.configuration.userContentController.addUserScript(WKUserScript(source: "window.wasOld = true",
            injectionTime: .atDocumentStart, forMainFrameOnly: true))
        old.loadHTMLString("<p>previous definition</p>", baseURL: nil)
        try await waitUntil { !old.isLoading }
        let before = try await old.evaluateJavaScript("document.body.innerText")
        XCTAssertEqual(before as? String, "previous definition")

        pool.recycle(old)
        XCTAssertTrue(old.isHidden)
        XCTAssertTrue(old.configuration.userContentController.userScripts.isEmpty)
        let immediate = pool.take()
        XCTAssertTrue(immediate !== old)
        XCTAssertTrue(immediate.isHidden)
        try await waitUntil { pool.hasPreparedView }

        let reused = pool.take()
        XCTAssertTrue(reused === old)
        XCTAssertTrue(reused.isHidden)
        XCTAssertFalse(reused.canGoBack, "Previous dictionary documents must not be reachable through navigation history")
        let isolated = try await reused.evaluateJavaScript("""
            document.body.innerText === '' && !window.wasOld && !window.webkit?.messageHandlers?.previousCard
            """)
        XCTAssertEqual(isolated as? Bool, true)
        pool.discard()
    }

    func testIdleCapacityAndPressureDiscard() async throws {
        var created = 0
        let pool = SuiPopupWebViewPool { created += 1; return WKWebView() }
        pool.warmup()
        pool.warmup()
        try await waitUntil { pool.hasPreparedView }
        let first = pool.take()
        let second = pool.take()
        XCTAssertEqual(created, 2)
        pool.recycle(first)
        pool.recycle(second)
        try await waitUntil { pool.hasPreparedView }
        XCTAssertTrue(pool.take() === first)
        pool.recycle(first)
        pool.discard()
        XCTAssertFalse(pool.hasPreparedView)
        XCTAssertFalse(pool.take() === first)
    }

    #if os(macOS)
    func testRecyclingADetachedMacViewLeavesFocusTransferToItsWindow() {
        let pool = SuiPopupWebViewPool { WKWebView() }
        let window = NSWindow(contentRect: NSRect(x: 0, y: 0, width: 320, height: 240),
                              styleMask: [.titled], backing: .buffered, defer: false)
        let card = FocusTrackingView()
        window.contentView?.addSubview(card)
        window.makeFirstResponder(card)
        card.removeFromSuperview()
        let resignations = card.resignations
        pool.recycle(card)
        XCTAssertEqual(card.resignations, resignations)
        pool.discard()
    }

    private final class FocusTrackingView: WKWebView {
        var resignations = 0
        override func resignFirstResponder() -> Bool {
            resignations += 1
            return super.resignFirstResponder()
        }
    }
    #endif

    private final class Bridge: NSObject, WKScriptMessageHandler {
        func userContentController(_ userContentController: WKUserContentController, didReceive message: WKScriptMessage) {}
    }
}
