// SPDX-License-Identifier: GPL-3.0-or-later
import CryptoKit
import Foundation
import XCTest
@testable import SuiStudy

/// Exercise the public transport surface with no network, no personal library and no Rust linker.
private actor MemoryBookSync: HttpSyncKvTransport {
    var objects: [String: Data] = [:]
    var writes: [String] = []
    var downloads: [String] = []
    var reads: [String] = []
    var pages: [HttpSyncKvList] = []
    var cursors: [String?] = []

    init(pages: [HttpSyncKvList] = []) { self.pages = pages }

    private func meta(_ key: String, _ data: Data) -> HttpSyncKvKeyMeta {
        let digest = SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
        return .init(key: key, lastModified: "stamp", etag: "sha256:" + digest, size: data.count)
    }
    func put(key: String, contentType: String, body: Data) -> HttpSyncKvWriteResponse {
        writes.append(key)
        objects[key] = body
        return meta(key, body)
    }
    func put(key: String, contentType: String, body: Data, condition: HttpSyncKvWriteCondition) throws -> HttpSyncKvWriteResponse {
        guard condition.etag == objects[key].flatMap({ meta(key, $0).etag }) else { throw HttpSyncError("Changed", statusCode: 412) }
        return put(key: key, contentType: contentType, body: body)
    }
    func putFile(key: String, contentType: String, fileURL: URL) throws -> HttpSyncKvWriteResponse {
        put(key: key, contentType: contentType, body: try Data(contentsOf: fileURL))
    }
    func get(key: String) -> HttpSyncKvFetched? {
        reads.append(key)
        guard let body = objects[key] else { return nil }
        return .init(body: body, contentType: "application/json", lastModified: "stamp", etag: meta(key, body).etag!)
    }
    func downloadToFile(key: String, targetURL: URL) throws -> HttpSyncKvFileFetched? {
        downloads.append(key)
        guard let body = objects[key] else { return nil }
        try body.write(to: targetURL)
        return .init(contentType: "application/octet-stream", lastModified: "stamp", etag: meta(key, body).etag!)
    }
    func list(prefix: String?, since: String?, cursor: String?, limit: Int?) -> HttpSyncKvList {
        cursors.append(cursor)
        if !pages.isEmpty { return pages.removeFirst() }
        return .init(keys: objects.filter { $0.key.hasPrefix(prefix ?? "") }.map { meta($0.key, $0.value) })
    }
    func delete(key: String) { objects.removeValue(forKey: key) }
}

private final class BookSyncProtocol: URLProtocol, @unchecked Sendable {
    static let etag = "sha256:" + String(repeating: "a", count: 64)
    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
    override func startLoading() {
        let url = request.url!
        var headers = ["ETag": "etag", "Last-Modified": "stamp", "Content-Type": "application/json"]
        var status = 200
        var chunks = ["abcd", "efgh"]
        if request.httpMethod == "HEAD" {
            chunks = []
            if url.lastPathComponent != "legacy" { headers["X-Book-Sync-Conditional-Delete"] = "1" }
            headers["ETag"] = Self.etag
        }
        if request.httpMethod == "DELETE" {
            XCTAssertTrue(["matching", "changed", "disappeared"].contains(url.lastPathComponent))
            XCTAssertEqual(request.value(forHTTPHeaderField: "If-Match"), "\"\(Self.etag)\"")
            status = url.lastPathComponent == "matching" ? 204 : (url.lastPathComponent == "changed" ? 412 : 404)
            chunks = []
        }
        if request.httpMethod == "PUT" {
            let create = url.lastPathComponent == "2026-11-01.ndjson.gz"
            let replace = url.lastPathComponent == "2026-10.ndjson.gz"
            XCTAssertEqual(request.value(forHTTPHeaderField: "If-None-Match"), create ? "*" : nil)
            XCTAssertEqual(request.value(forHTTPHeaderField: "If-Match"), replace ? "\"\(Self.etag)\"" : nil)
            if create || replace { XCTAssertEqual(request.value(forHTTPHeaderField: "Content-Type"), "application/gzip") }
            if replace { status = 412 }
            chunks = [#"{"key":"saved","etag":"fresh"}"#]
        }
        switch url.lastPathComponent {
        case "absent": status = 404
        case "denied": status = 403
        case "oversized": headers["Content-Length"] = "100"
        default: break
        }
        if request.value(forHTTPHeaderField: "Authorization") != "Bearer fixture" { status = 401 }
        let response = HTTPURLResponse(url: url, statusCode: status, httpVersion: "HTTP/1.1", headerFields: headers)!
        client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
        for chunk in chunks { client?.urlProtocol(self, didLoad: Data(chunk.utf8)) }
        client?.urlProtocolDidFinishLoading(self)
    }
    override func stopLoading() {}
}

final class BookSyncTests: XCTestCase {
    func testRestoredPodcastRequestsMoveOnlyTheExactOfficialRoute() throws {
        let id = String(repeating: "b", count: 64)
        for part in [PodcastDownloadPart.lesson, .transcript, .original] {
            let pair = PodcastDownloadReference(account: String(repeating: "a", count: 64), id: id, part: part)
            let path = "/v1/podcasts/\(id)/\(part.suffix)"
            let old = "https://dragos.games/api/book_sync" + path
            var request = URLRequest(url: try XCTUnwrap(URL(string: old)))
            request.setValue("fixture", forHTTPHeaderField: "Authorization")
            let retry = BookSyncPodcastDownloads.currentRequest(request, pair: pair)
            XCTAssertEqual(retry.url?.absoluteString, "https://seiun.moe/api/book_sync" + path)
            XCTAssertEqual(retry.value(forHTTPHeaderField: "Authorization"), "fixture")
            for custom in [old + "?key=value", "https://example.org/api/book_sync" + path, old + "/other"] {
                request.url = URL(string: custom)
                XCTAssertEqual(BookSyncPodcastDownloads.currentRequest(request, pair: pair).url, request.url)
            }
        }
    }

    func testHostedDomainUpgradeKeepsLocalLibraryButMovesRequests() {
        let old = "https://dragos.games/api/book_sync"
        let current = "https://seiun.moe/api/book_sync"
        let token = "fixture"
        let original = SHA256.hash(data: Data((old + "\n" + token).utf8)).map { String(format: "%02x", $0) }.joined()
        let config = HttpSyncConfig(baseURL: current, token: token)
        XCTAssertEqual(config.baseURL, current)
        XCTAssertEqual(config.account, original)
        XCTAssertEqual(PodcastRules.account(baseURL: current, token: token), original)
        XCTAssertEqual(HttpSyncConfig(baseURL: old, token: token).account, original)
        XCTAssertNotEqual(HttpSyncConfig(baseURL: current, token: "other").account, original)
        for other in ["http://seiun.moe/api/book_sync", "https://seiun.moe.example/api/book_sync",
                      current + "/other", "https://seiun.moe:8443/api/book_sync"] {
            XCTAssertNotEqual(HttpSyncConfig(baseURL: other, token: token).account, original)
        }
        XCTAssertEqual(AnonymousStatsTransport.endpoint.absoluteString, current + "/v1/stats")
    }

    private func directory() throws -> URL {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: false)
        addTeardownBlock { try? FileManager.default.removeItem(at: dir) }
        return dir
    }

    func testConditionalRemovalRequiresServerSupportAndRejectsStaleOrAbsentRevisions() async throws {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [BookSyncProtocol.self]
        let session = URLSession(configuration: configuration)
        defer { session.invalidateAndCancel() }
        let transport: any HttpSyncKvTransport = HttpSyncKvClient(baseURL: "https://sync.invalid", bearerToken: "fixture", core: { action, options in
            if action == "sync.error-message" { return "Changed" }
            XCTAssertEqual(options["action"] as? String, "delete")
            let url = (options["baseUrl"] as! String) + "/v1/kv/" + (options["key"] as! String)
            return ["url": url, "method": "DELETE", "headers": ["Authorization": "Bearer fixture"]]
        }, session: session)
        let etag = BookSyncProtocol.etag
        for tag in [etag, "\"\(etag)\""] { try await transport.delete(key: "matching", ifMatch: tag) }
        for key in ["changed", "absent", "disappeared", "denied", "legacy"] {
            do {
                try await transport.delete(key: key, ifMatch: etag)
                XCTFail("Unexpected deletion of \(key)")
            } catch let error as HttpSyncError {
                let expected: Int? = key == "legacy" ? nil : (key == "denied" ? 403 : 412)
                XCTAssertEqual(error.statusCode, expected)
            }
        }
        do {
            try await transport.delete(key: "invalid", ifMatch: "*")
            XCTFail("A wildcard could delete an unknown version")
        } catch let error as HttpSyncError { XCTAssertNil(error.statusCode) }
    }

    func testAuthenticatedBoundedReadsPreserveMissingStatusAndHeaders() async throws {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [BookSyncProtocol.self]
        let session = URLSession(configuration: configuration)
        defer { session.invalidateAndCancel() }
        let transport = HttpSyncKvClient(baseURL: "https://sync.invalid", bearerToken: "fixture", core: { action, options in
            if action == "sync.error-message" { return "Denied" }
            XCTAssertEqual(action, "sync.request")
            XCTAssertEqual(options["action"] as? String, "get")
            let url = (options["baseUrl"] as! String) + "/" + (options["key"] as! String)
            return ["url": url, "method": "GET", "headers": ["Authorization": "Bearer " + (options["bearerToken"] as! String)]]
        }, session: session)
        let exact = try await transport.getBounded(key: "chunks", maxBytes: 8)
        XCTAssertEqual(exact?.body, Data("abcdefgh".utf8))
        XCTAssertEqual(exact?.etag, "etag")
        XCTAssertEqual(exact?.lastModified, "stamp")
        let missing = try await transport.getBounded(key: "absent", maxBytes: 8)
        XCTAssertNil(missing)
        for (key, limit) in [("chunks", 7), ("oversized", 8)] {
            do {
                _ = try await transport.getBounded(key: key, maxBytes: limit)
                XCTFail("Accepted oversized response")
            } catch let error as HttpSyncError {
                XCTAssertTrue(error.message.contains("size limit"))
            }
        }
        do {
            _ = try await transport.get(key: "denied")
            XCTFail("Accepted denied response")
        } catch let error as HttpSyncError {
            XCTAssertEqual(error.statusCode, 403)
            XCTAssertEqual(error.message, "Denied")
        }
    }

    func testUsageCreateAndReplaceSendOneConditionAndPreservePreconditionFailure() async throws {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [BookSyncProtocol.self]
        let session = URLSession(configuration: configuration)
        defer { session.invalidateAndCancel() }
        let transport = HttpSyncKvClient(baseURL: "https://sync.invalid", bearerToken: "fixture", core: { action, options in
            if action == "sync.error-message" { return "Changed" }
            XCTAssertEqual(options["action"] as? String, "put")
            let url = (options["baseUrl"] as! String) + "/v1/kv/" + (options["key"] as! String)
            return ["url": url, "method": "PUT", "headers": ["Authorization": "Bearer fixture", "Content-Type": options["contentType"] as! String]]
        }, session: session)
        let day = BookSyncStatistics.usageKey(device: "phone", period: "2026-11-01")
        let month = BookSyncStatistics.usageKey(device: "phone", period: "2026-10")
        let body = Data([1, 2, 3])
        let created = try await BookSyncStatistics.publishUsage(day, body: body, condition: .absent, transport: transport)
        XCTAssertEqual(created.etag, "fresh")
        let etag = BookSyncProtocol.etag
        for value in [etag, "\"\(etag)\""] {
            do {
                _ = try await BookSyncStatistics.publishUsage(month, body: body, condition: .matching(value), transport: transport)
                XCTFail("Accepted a stale write")
            } catch let error as HttpSyncError {
                XCTAssertEqual(error.statusCode, 412)
            }
        }
        for invalid in ["", "*", "W/\"\(etag)\"", "\(etag),\(etag)", "sha256:abc", "\(etag)\r\n"] {
            XCTAssertThrowsError(try HttpSyncKvWriteCondition.matching(invalid))
        }
        _ = try await BookSyncStatistics.publish("books/fixture/statistics", body: body, transport: transport)
    }

    func testInvalidManifestNeverReplacesAnExistingArchiveOrUploadsParts() async throws {
        let dir = try directory()
        let url = dir.appendingPathComponent("new.zip")
        let bytes = Data("replacement".utf8)
        try bytes.write(to: url)
        let standard = HttpSyncPayloadKeys(syncId: "book", manga: true)
        let split = HttpSyncPayloadKeys(syncId: "book", manga: true, split: true)
        let digest = try BookSyncArchive<String>.sha256OfFile(url)
        let manifest = BookSyncManifest(sha256: digest, sizeBytes: Int64(bytes.count), originalName: "book", format: "mokuro")
        for threshold: Int64 in [1, 128] {
            let store = MemoryBookSync()
            let old = Data("original".utf8)
            _ = await store.put(key: standard.zip, contentType: "application/zip", body: old)
            let archive = BookSyncArchive<String>(parts: .init(threshold: threshold, partBytes: 4))
            do {
                try await archive.upload(url, syncId: "book", standard: standard, split: split,
                                         existing: nil, manifest: manifest, transport: store)
                XCTFail("Missing content hash was accepted")
            } catch let error as HttpSyncError {
                XCTAssertTrue(error.message.contains("unverified"))
            }
            let writes = await store.writes, stored = await store.objects
            XCTAssertEqual(writes, [standard.zip])
            XCTAssertEqual(stored, [standard.zip: old])
        }
    }

    func testIncompleteListingIsNeverAnEmptyOrFinalPage() throws {
        let decoder = JSONDecoder()
        for json in ["{}", #"{"keys":[]}"#, #"{"truncated":false}"#,
                     #"{"keys":null,"truncated":false}"#, #"{"keys":[],"truncated":null}"#] {
            XCTAssertThrowsError(try decoder.decode(HttpSyncKvList.self, from: Data(json.utf8)), json)
        }
        let page = try decoder.decode(HttpSyncKvList.self, from: Data(#"{"keys":[],"truncated":false}"#.utf8))
        XCTAssertEqual(page, HttpSyncKvList(keys: []))
    }

    func testMalformedVideoStorageIsNeverTreatedAsUnlimited() throws {
        let values = [
            "null", "{}", #"{"usedBytes":0,"limitBytes":1,"usedFiles":0}"#,
            #"{"usedBytes":-1,"limitBytes":1,"usedFiles":0,"limitFiles":1}"#,
            #"{"usedBytes":0,"limitBytes":-1,"usedFiles":0,"limitFiles":1}"#,
            #"{"usedBytes":0,"limitBytes":1,"usedFiles":-1,"limitFiles":1}"#,
            #"{"usedBytes":0,"limitBytes":1,"usedFiles":0,"limitFiles":-1}"#,
            #"{"usedBytes":5,"limitBytes":7,"usedFiles":1,"limitFiles":1,"entryBytes":-1}"#,
            #"{"usedBytes":5,"limitBytes":7,"usedFiles":1,"limitFiles":1,"entryBytes":6}"#,
            #"{"usedBytes":0,"limitBytes":7,"usedFiles":0,"limitFiles":1,"entryBytes":0}"#
        ]
        for value in values {
            let json = #"{"keys":[],"truncated":false,"storage":\#(value)}"#
            XCTAssertThrowsError(try JSONDecoder().decode(HttpSyncKvList.self, from: Data(json.utf8)), json)
        }
    }

    func testVideoStorageSurvivesPaginationAndDistinguishesAnEmptyEntryFromNoEntry() async throws {
        let first = #"{"keys":[{"key":"one","etag":"a"}],"truncated":true,"nextCursor":"one","storage":{"usedBytes":5,"limitBytes":7,"usedFiles":3,"limitFiles":3,"entryBytes":0}}"#
        let second = #"{"keys":[{"key":"two","etag":"b"}],"truncated":false}"#
        let pages = try [first, second].map { try JSONDecoder().decode(HttpSyncKvList.self, from: Data($0.utf8)) }
        let store = MemoryBookSync(pages: pages)
        var keys: [String] = []
        let storage = try await store.listAll(prefix: nil, since: nil) { keys.append($0.key) }
        XCTAssertEqual(keys, ["one", "two"])
        XCTAssertEqual(storage?.usedBytes, 5)
        XCTAssertEqual(storage?.limitBytes, 7)
        XCTAssertEqual(storage?.usedFiles, 3)
        XCTAssertEqual(storage?.limitFiles, 3)
        XCTAssertEqual(storage?.entryBytes, 0)
        for field in ["", #","entryBytes":null"#] {
            let json = #"{"keys":[],"truncated":false,"storage":{"usedBytes":9,"limitBytes":7,"usedFiles":1,"limitFiles":3\#(field)}}"#
            let page = try JSONDecoder().decode(HttpSyncKvList.self, from: Data(json.utf8))
            XCTAssertNil(try XCTUnwrap(page.storage).entryBytes)
        }
    }

    func testWireListRejectsSkippedKeysAndMissingValidators() throws {
        let row = #"{"key":"books/c","etag":"v1","lastModified":"stamp"}"#
        let invalid = [
            #"{"keys":[\#(row)],"truncated":true,"nextCursor":"books/x"}"#,
            #"{"keys":[],"truncated":true,"nextCursor":"books/c"}"#,
            #"{"keys":[\#(row)],"truncated":false,"nextCursor":"books/c"}"#,
            #"{"keys":[{"key":"books/c","lastModified":"stamp"}],"truncated":false}"#,
            #"{"keys":[{"key":"books/c","lastModified":"stamp","etag":" "}],"truncated":false}"#
        ]
        for json in invalid {
            XCTAssertThrowsError(try JSONDecoder().decode(HttpSyncKvList.self, from: Data(json.utf8)), json)
        }
        let valid = #"{"keys":[\#(row)],"truncated":true,"nextCursor":"books/c"}"#
        XCTAssertEqual(try JSONDecoder().decode(HttpSyncKvList.self, from: Data(valid.utf8)).nextCursor, "books/c")
    }

    func testPaginationRejectsMissingBlankRepeatedAndCyclicCursors() async throws {
        let invalid: [[String?]] = [[nil], [""], [" "], ["a", "a"], ["a", "b", "a"]]
        for values in invalid {
            let store = MemoryBookSync(pages: values.map { .init(keys: [], truncated: true, nextCursor: $0) })
            do {
                try await store.listAll(prefix: nil, since: nil) { _ in }
                XCTFail("Accepted an incomplete inventory")
            } catch let error as HttpSyncError {
                XCTAssertTrue(error.message.contains("cursor"))
            }
            let cursors = await store.cursors
            XCTAssertEqual(cursors.count, values.count)
        }
        let store = MemoryBookSync(pages: [
            .init(keys: [], truncated: true, nextCursor: "opaque=="),
            .init(keys: [.init(key: "last", lastModified: "")], truncated: false, nextCursor: "ignored")
        ])
        var keys: [String] = []
        try await store.listAll(prefix: nil, since: nil) { keys.append($0.key) }
        let cursors = await store.cursors
        XCTAssertEqual(cursors, [nil, "opaque=="])
        XCTAssertEqual(keys, ["last"])
    }

    func testOverlappingPagesRejectDuplicateBookmarkKeysBeforeDeliveringAnyMetadata() async throws {
        let book = HttpSyncKvKeyMeta(key: "sync/maps/books.json", lastModified: "", etag: "books")
        let bookmark = HttpSyncKvKeyMeta(key: "sync/maps/bookmarks/phone.json", lastModified: "", etag: "before")
        var changed = bookmark
        changed.etag = "after"
        // The server can use the final key of each page as its opaque cursor.
        let first = HttpSyncKvList(keys: [book], truncated: true, nextCursor: book.key)
        let second = HttpSyncKvList(keys: [bookmark], truncated: true, nextCursor: bookmark.key)
        let last = HttpSyncKvList(keys: [changed])
        var seen = Set<String>()
        XCTAssertEqual(try first.nextCursor(checking: &seen), book.key)
        XCTAssertEqual(try second.nextCursor(checking: &seen), bookmark.key)
        XCTAssertThrowsError(try last.nextCursor(checking: &seen))

        for pages in [[first, second, last], [HttpSyncKvList(keys: [bookmark, bookmark])]] {
            let store = MemoryBookSync(pages: pages)
            var delivered: [String] = []
            do {
                try await store.listAll(prefix: nil, since: nil) { delivered.append($0.key) }
                XCTFail("Accepted duplicate bookmark metadata")
            } catch let error as HttpSyncError {
                XCTAssertTrue(error.message.contains("duplicate"))
            }
            XCTAssertTrue(delivered.isEmpty)
        }
    }

    func testCompletedPartRequiresExactRequestSizeAndCompletedResponse() throws {
        let dir = try directory(), data = Data("immutable".utf8)
        func record(_ token: String, part: Int = 0) -> HttpSyncDownloadRecord {
            var request = URLRequest(url: URL(string: "https://sync.invalid/book-parts/v1/book/id/\(part).part")!)
            request.setValue("Bearer " + token, forHTTPHeaderField: "Authorization")
            return .init(request: request, destination: dir.appendingPathComponent("0.part"))
        }
        let original = record("fixture")
        try original.prepare()
        let staged = dir.appendingPathComponent("staged")
        try data.write(to: staged)
        try original.install(staged: staged, fetched: .init(contentType: "application/octet-stream", lastModified: "", etag: "saved"))
        let restored = record("fixture")
        XCTAssertEqual(restored.completedPart(expectedBytes: data.count)?.etag, "saved")
        XCTAssertNil(restored.completedPart(expectedBytes: data.count + 1))
        XCTAssertNil(record("rotated").completedPart(expectedBytes: data.count))
        XCTAssertNil(record("fixture", part: 1).completedPart(expectedBytes: data.count))
        try restored.saveResumeData(Data("unfinished".utf8))
        XCTAssertNil(restored.completedPart(expectedBytes: data.count))
        try restored.saveResumeData(nil)
        try Data("invalid".utf8).write(to: restored.responseURL)
        XCTAssertNil(restored.completedPart(expectedBytes: data.count))
        try FileManager.default.removeItem(at: restored.responseURL)
        XCTAssertNil(restored.completedPart(expectedBytes: data.count))
    }

    func testSplitMangaPublishesLastResumesAtWholePartAndChecksDigest() async throws {
        let store = MemoryBookSync(), dir = try directory()
        let source = dir.appendingPathComponent("source.zip")
        let content = Data((0..<37).map(UInt8.init))
        try content.write(to: source)
        let standard = HttpSyncPayloadKeys(syncId: "book", manga: true)
        let split = HttpSyncPayloadKeys(syncId: "book", manga: true, split: true)
        let archive = BookSyncArchive<String>(parts: .init(threshold: 16, partBytes: 16))
        let digest = try BookSyncArchive<String>.sha256OfFile(source)
        let manifest = BookSyncManifest(sha256: digest, sizeBytes: Int64(content.count), originalName: "book",
                                        format: "mokuro", contentSha256: digest)
        try await archive.upload(source, syncId: "book", standard: standard, split: split,
                                 existing: nil, manifest: manifest, transport: store)
        let prefix = HttpSyncBookParts.prefix("book", digest: digest)
        let writes = await store.writes
        XCTAssertEqual(writes, [prefix + "0.part", prefix + "1.part", prefix + "2.part", "books/book/payload.parts.v1"])
        let cache = dir.appendingPathComponent("payload.zip")
        try content.prefix(19).write(to: cache.appendingPathExtension("assembling"))
        let received = try await archive.downloadVerified(transport: store, syncId: "book", keys: split, manifest: manifest, directory: dir)
        XCTAssertEqual(try Data(contentsOf: received), content)
        _ = try await archive.downloadVerified(transport: store, syncId: "book", keys: split, manifest: manifest, directory: dir)
        let downloads = await store.downloads
        XCTAssertEqual(downloads, [prefix + "1.part", prefix + "2.part"])
        try FileManager.default.removeItem(at: received)
        _ = await store.put(key: prefix + "2.part", contentType: "application/octet-stream", body: Data(repeating: 0, count: 5))
        do {
            _ = try await archive.downloadVerified(transport: store, syncId: "book", keys: split, manifest: manifest, directory: dir)
            XCTFail("Corrupt part passed archive verification")
        } catch is HttpSyncError {}
        XCTAssertFalse(FileManager.default.fileExists(atPath: cache.path))
        XCTAssertTrue(FileManager.default.fileExists(atPath: source.path))
    }

    @MainActor func testStatisticsMergeRereadsLocalRowsAndHonorsMatchingETag() async throws {
        let store = MemoryBookSync(), key = BookSyncStatistics.legacyKey("book", manga: true)
        _ = await store.put(key: key, contentType: "application/json", body: Data("[2]".utf8))
        var state: [String: BookSyncStatistics.Stamp] = [:], rows = [1], loads = 0
        func exchange() async throws -> Bool {
            let page = await store.list(prefix: nil, since: nil, cursor: nil, limit: nil)
            return try await BookSyncStatistics.exchangeRows(
                stillExists: { true }, loadState: { state }, saveState: { state = $0 },
                key: key, transport: store, listing: [key: page.keys[0]], uploadLocal: true, stillCurrent: { true },
                load: { loads += 1; if loads == 2 { rows.append(3) }; return rows },
                save: { rows = $0 }, merge: { $0 }, mergeConflicts: { local, remote, _ in (local + remote).sorted() },
                encode: { try JSONEncoder().encode($0) }, decode: { try JSONDecoder().decode([Int].self, from: $0) })
        }
        let changed = try await exchange()
        XCTAssertTrue(changed)
        XCTAssertEqual(rows, [1, 2, 3])
        let unchanged = try await exchange()
        XCTAssertFalse(unchanged)
        let reads = await store.reads
        XCTAssertEqual(reads, [key])
    }

    func testStatisticsAndUsageRejectOversizedWritesBeforeReplacingReadableData() async throws {
        let cases = [
            (BookSyncStatistics.shardKey(device: "phone", month: "2026-11"), BookSyncStatistics.rowsLimit),
            (BookSyncStatistics.shardKey(device: "phone", month: "settings"), BookSyncStatistics.settingsLimit),
            (BookSyncStatistics.legacyKey("book", manga: false), BookSyncStatistics.rowsLimit),
            (BookSyncStatistics.legacyKey("book", manga: true), BookSyncStatistics.rowsLimit),
            (BookSyncStatistics.usageKey(device: "phone", period: "2026-11"), BookSyncStatistics.usageLimit),
            (BookSyncStatistics.usageKey(device: "phone", period: "2026-12-01"), BookSyncStatistics.usageLimit),
        ]
        for (key, limit) in cases {
            let store = MemoryBookSync()
            func publish(_ body: Data) async throws {
                if key.hasPrefix(BookSyncStatistics.usagePrefix) {
                    _ = try await BookSyncStatistics.publishUsage(key, body: body, condition: .absent, transport: store)
                } else {
                    _ = try await BookSyncStatistics.publish(key, body: body, transport: store)
                }
            }
            let original = Data(repeating: 1, count: limit)
            try await publish(original)
            do {
                try await publish(Data(repeating: 2, count: limit + 1))
                XCTFail("Published oversized data for \(key)")
            } catch let error as HttpSyncError {
                XCTAssertTrue(error.message.contains("size limit"), key)
            }
            let writes = await store.writes, stored = await store.objects[key]
            XCTAssertEqual(writes, [key])
            XCTAssertEqual(stored, original, key)
        }
    }

    @MainActor func testOversizedLegacyMergeKeepsLocalRowsWithoutAcknowledgingAnUpload() async throws {
        let store = MemoryBookSync(), key = BookSyncStatistics.legacyKey("book", manga: false)
        // Both inputs fit separately. Only the combined document exceeds the read limit.
        let remote = String(repeating: "a", count: BookSyncStatistics.rowsLimit / 2)
        let local = String(repeating: "b", count: BookSyncStatistics.rowsLimit / 2)
        let original = try JSONEncoder().encode([remote])
        _ = await store.put(key: key, contentType: "application/json", body: original)
        var rows = [local]
        do {
            _ = try await BookSyncStatistics.exchangeRows(
                stillExists: { true }, loadState: { [:] }, saveState: { _ in XCTFail("Acknowledged a failed upload") },
                key: key, transport: store, listing: nil, uploadLocal: true, stillCurrent: { true },
                load: { rows }, save: { rows = $0 }, merge: { $0 }, mergeConflicts: { local, remote, _ in local + remote },
                encode: { try JSONEncoder().encode($0) }, decode: { try JSONDecoder().decode([String].self, from: $0) })
            XCTFail("Uploaded an oversized merge")
        } catch let error as HttpSyncError {
            XCTAssertTrue(error.oversizedStatisticsWrite)
            XCTAssertTrue(error.message.contains("size limit"))
        }
        XCTAssertTrue(rows == [local, remote])
        let writes = await store.writes, stored = await store.objects[key]
        XCTAssertEqual(writes, [key])
        XCTAssertEqual(stored, original)
    }

    func testStatisticsKeysAndAccountBoundaries() throws {
        let key = BookSyncStatistics.shardKey(device: "phone", month: "2026-11")
        XCTAssertEqual(BookSyncStatistics.parse(key)?.device, "phone")
        XCTAssertNil(BookSyncStatistics.parse("sync/maps/stats/../2026-11.json"))
        XCTAssertNil(BookSyncStatistics.parse("sync/maps/stats/phone/2026-13.json"))
        let remote = [key: HttpSyncKvKeyMeta(key: key, lastModified: "stamp", etag: "new")]
        XCTAssertFalse(BookSyncStatistics.canPublish(key, listing: remote, readThisPass: [], applied: [key: "old"]))
        XCTAssertTrue(BookSyncStatistics.canPublish(key, listing: remote, readThisPass: [], applied: [key: "new"]))
        XCTAssertFalse(AnonymousStatsTransport.handled(429))
        XCTAssertTrue(AnonymousStatsTransport.handled(403))
        let invalid = HttpSyncConfig(baseURL: "https://sync.invalid/?bad", token: "fixture")
        XCTAssertThrowsError(try PodcastAPI.request(config: invalid, suffix: "/access"))
        let config = HttpSyncConfig(baseURL: "https://sync.invalid", token: "fixture")
        let request = try PodcastAPI.request(config: config, suffix: "/access")
        let checkpoint = HttpSyncDownloadRecord(request: request, destination: try directory().appendingPathComponent("file"))
        XCTAssertTrue(checkpoint.belongs(to: config))
        XCTAssertFalse(checkpoint.belongs(to: .init(baseURL: config.baseURL, token: "changed")))
        XCTAssertFalse(checkpoint.description.contains("fixture"))
    }
}
