import Foundation
import XCTest
@testable import SuiStudy

private final class ArchiveProtocol: URLProtocol, @unchecked Sendable {
    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }

    override func startLoading() {
        let url = request.url!
        let route = url.lastPathComponent
        let headers = route == "declared-oversize" ? ["Content-Length": "50"] : [:]
        let response = HTTPURLResponse(url: url, statusCode: route == "unavailable" ? 503 : 200,
                                       httpVersion: "HTTP/1.1", headerFields: headers)!
        client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
        if route == "pending" { return }
        for chunk in ["abcd", "efgh"] {
            client?.urlProtocol(self, didLoad: Data(chunk.utf8))
        }
        client?.urlProtocolDidFinishLoading(self)
    }

    override func stopLoading() {}
}

final class ArchiveTransferTests: XCTestCase {
    private func transfer(_ route: String, limit: UInt64 = 8) async throws -> (URL, URLResponse) {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [ArchiveProtocol.self]
        let url = URL(string: "https://dictionary.invalid/" + route)!
        return try await YomitanDownload.stream(URLRequest(url: url), limit: limit, configuration: configuration)
    }

    func testUnknownLengthAcceptsExactlyTheLimit() async throws {
        let (file, _) = try await transfer("chunks")
        defer { try? FileManager.default.removeItem(at: file) }
        XCTAssertEqual(try Data(contentsOf: file), Data("abcdefgh".utf8))
    }

    func testLimitAppliesToAdvertisedAndActualBytes() async throws {
        for route in ["declared-oversize", "chunks"] {
            do {
                let (file, _) = try await transfer(route, limit: 7)
                try? FileManager.default.removeItem(at: file)
                XCTFail("Accepted an oversized archive from " + route)
            } catch let error as URLError {
                XCTAssertEqual(error.code, .dataLengthExceedsMaximum)
            }
        }
    }

    func testErrorResponsePreservesStatusForRetry() async throws {
        let (file, response) = try await transfer("unavailable")
        XCTAssertEqual((response as? HTTPURLResponse)?.statusCode, 503)
        XCTAssertFalse(FileManager.default.fileExists(atPath: file.path))
    }

    func testCancelledTaskCompletesBeforeReceivingAnArchive() async throws {
        let pending = Task { try await transfer("pending") }
        pending.cancel()
        do {
            let (file, _) = try await pending.value
            try? FileManager.default.removeItem(at: file)
            XCTFail("Cancelled transfer completed")
        } catch is CancellationError {}
    }
}
