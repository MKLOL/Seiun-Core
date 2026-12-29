// Copyright © 2026 Manhhao.
// SPDX-License-Identifier: GPL-3.0-or-later

import Foundation

/// Keep authenticated sync requests and uploaded library content on the selected service.
nonisolated final class PrivateLibraryRequestDelegate: NSObject, URLSessionTaskDelegate {
    private let progress: (@Sendable (Int64) -> Void)?
    init(progress: (@Sendable (Int64) -> Void)? = nil) { self.progress = progress }

    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didSendBodyData bytesSent: Int64,
                    totalBytesSent: Int64, totalBytesExpectedToSend: Int64) {
        progress?(totalBytesSent)
    }
}

/// Serializes sync requests from every `HttpSyncKvClient` in this process. The production sync
/// endpoint is bearer-authenticated but currently also passes through a 500-request/minute global
/// web limit. A full first sync can contain thousands of small bookmark/chat keys, so firing them
/// as fast as URLSession can complete guarantees an HTTP 429 partway through the run.
///
/// 150 ms keeps the app below 400 requests/minute, leaving room for an occasional browser request
/// or an in-flight reader push. This is deliberately process-wide: per-client gates would still
/// race when a manual sync and a page-turn push overlap.
///
/// The times are on a clock that only runs forward. On the wall clock, a phone set back by an hour
/// in the middle of a sync held every request for that hour.
private actor HttpSyncRequestGate {
    private let clock = ContinuousClock()
    private let minimumInterval: Duration
    private var nextRequestAt: ContinuousClock.Instant
    private var blockedUntil: ContinuousClock.Instant

    init(minimumInterval: Duration) {
        self.minimumInterval = minimumInterval
        nextRequestAt = clock.now
        blockedUntil = clock.now
    }

    func wait() async throws {
        // Reserve the slot BEFORE suspending. Actors are re-entrant across `await`; updating after
        // sleep would let several concurrent callers wake together and burst past the server cap.
        repeat {
            try Task.checkCancellation()
            let now = clock.now
            let scheduledAt = max(now, nextRequestAt, blockedUntil)
            nextRequestAt = scheduledAt.advanced(by: minimumInterval)
            if scheduledAt > now { try await Task.sleep(until: scheduledAt, clock: clock) }
            // A different lane may have received a 429 while we were waiting.
        } while clock.now < blockedUntil
    }

    /// Applies a server-requested cooldown to every sync caller, not just the request that saw the
    /// 429. Existing future reservations are moved behind the same deadline.
    func imposeCooldown(seconds: TimeInterval) {
        let deadline = clock.now.advanced(by: .seconds(seconds))
        blockedUntil = max(blockedUntil, deadline)
        nextRequestAt = max(nextRequestAt, deadline)
    }
}

// MARK: - URLSession client

/// Concrete transport over the v2 KV REST API using `URLSession` async/await (no third-party
/// dependency). `baseURL` is the server's mount point — e.g. `https://dragos.games/api/book_sync`
/// — and the `/v1/kv...` paths are appended.
public nonisolated final class HttpSyncKvClient: HttpSyncKvTransport {
    private let baseURL: String
    private let bearerToken: String
    private let session: URLSession
    private let multipartPartSizeBytes: Int64
    private let multipartThresholdBytes: Int64
    /// The consumer supplies its link to the shared Rust JSON entry point. It sees protocol
    /// options and small headers only. Book bytes never cross the FFI boundary.
    public typealias CoreCall = @Sendable (String, [String: Any]) throws -> Any
    private let core: CoreCall
    private let background: (@MainActor @Sendable () -> BookSyncBackgroundDownloads)?
    private let onTransfer: @Sendable (HttpSyncTransferSample) -> Void

    private static let jsonDecoder = JSONDecoder()
    private static let requestGate = HttpSyncRequestGate(minimumInterval: .milliseconds(150))
    private static let maxRateLimitRetries = 5
    /// Requests carry their own credentials. Reuse connections across the foreground lanes.
    private static let foregroundSession: URLSession = {
        let config = URLSessionConfiguration.default
        config.timeoutIntervalForRequest = 30
        config.timeoutIntervalForResource = 600
        config.waitsForConnectivity = false
        config.urlCache = nil
        config.requestCachePolicy = .reloadIgnoringLocalCacheData
        return URLSession(configuration: config, delegate: PrivateLibraryRequestDelegate(), delegateQueue: nil)
    }()

    /// Android sends parts up to 64 MiB so each request stays under Cloudflare's ~100 MB cap, and
    /// uses the same value as the single-PUT-vs-multipart threshold.
    public static let maxMultipartPartSizeBytes: Int64 = 64 * 1024 * 1024
    public static let defaultMultipartThresholdBytes: Int64 = 64 * 1024 * 1024

    public init(
        baseURL: String,
        bearerToken: String,
        core: @escaping CoreCall,
        session: URLSession? = nil,
        background: (@MainActor @Sendable () -> BookSyncBackgroundDownloads)? = nil,
        multipartPartSizeBytes: Int64 = HttpSyncKvClient.maxMultipartPartSizeBytes,
        multipartThresholdBytes: Int64 = HttpSyncKvClient.defaultMultipartThresholdBytes,
        onTransfer: @escaping @Sendable (HttpSyncTransferSample) -> Void = { _ in }
    ) {
        self.baseURL = baseURL
        self.bearerToken = bearerToken
        self.core = core
        self.background = session == nil ? background : nil
        self.onTransfer = onTransfer
        if let session {
            self.session = session
        } else {
            // Never persist sync responses to the on-disk URL cache. Caching KV GETs is pointless
            // (the reconciler does its own LWW comparison and re-lists every pass), and when the
            // device's Caches volume is full or its cache DB is wedged, every response write fails
            // with SQLITE_IOERR. That flood previously trapped the app (signal 5) mid-sync. Opting
            // out of the URL cache removes both the noise and the crash trigger.
            self.session = Self.foregroundSession
        }
        self.multipartPartSizeBytes = multipartPartSizeBytes
        self.multipartThresholdBytes = multipartThresholdBytes
    }

    // MARK: PUT

    @concurrent public func put(key: String, contentType: String, body: Data) async throws -> HttpSyncKvWriteResponse {
        try await upload(key: key, contentType: contentType, body: body, condition: nil)
    }

    @concurrent public func put(key: String, contentType: String, body: Data, condition: HttpSyncKvWriteCondition) async throws -> HttpSyncKvWriteResponse {
        try await upload(key: key, contentType: contentType, body: body, condition: condition)
    }

    private func upload(key: String, contentType: String, body: Data, condition: HttpSyncKvWriteCondition?) async throws -> HttpSyncKvWriteResponse {
        var request = try makeRequest("put", ["key": key, "contentType": contentType])
        if let condition {
            if let etag = condition.etag { request.setValue("\"\(etag)\"", forHTTPHeaderField: "If-Match") }
            else { request.setValue("*", forHTTPHeaderField: "If-None-Match") }
        }
        let (data, response) = try await perform(request, uploadBody: body)
        try ensureSuccess(response: response, data: data)
        return try decodeWriteResponse(data)
    }

    public func putFile(key: String, contentType: String, fileURL: URL) async throws -> HttpSyncKvWriteResponse {
        let attrs = try? FileManager.default.attributesOfItem(atPath: fileURL.path(percentEncoded: false))
        let size = (attrs?[.size] as? NSNumber)?.int64Value ?? 0
        if size > multipartThresholdBytes {
            return try await putFileMultipart(key: key, contentType: contentType, fileURL: fileURL)
        }
        var request = try makeRequest("put", ["key": key, "contentType": contentType])
        onTransfer(.init(key: key, uploading: true, completed: 0, total: size))
        let (data, response) = try await uploadFile(request: &request, fileURL: fileURL) { [onTransfer] done in
            onTransfer(.init(key: key, uploading: true, completed: done, total: size))
        }
        try ensureSuccess(response: response, data: data)
        return try decodeWriteResponse(data)
    }

    // MARK: GET

    @concurrent public func getBounded(key: String, maxBytes: Int) async throws -> HttpSyncKvFetched? {
        guard maxBytes >= 0 else { throw HttpSyncError("Invalid response size limit.") }
        let request = try makeRequest("get", ["key": key])
        for attempt in 0...Self.maxRateLimitRetries {
            try await Self.requestGate.wait()
            let (bytes, response) = try await session.bytes(for: request)
            // Cancellation also stops oversized/chunked bodies and redirects' error bodies.
            defer { bytes.task.cancel() }
            guard let http = response as? HTTPURLResponse else { throw HttpSyncError("Sync server returned a non-HTTP response.") }
            if http.statusCode == 404 { return nil }
            if shouldRetryRateLimit(response: response, attempt: attempt) {
                try await waitForRateLimit(response: response, attempt: attempt)
                continue
            }
            let ok = (200...299).contains(http.statusCode)
            let limit = ok ? maxBytes : 8192
            if ok && response.expectedContentLength > Int64(maxBytes) { throw HttpSyncError("Sync response exceeds the size limit.") }
            var body = Data()
            for try await byte in bytes {
                if body.count >= limit {
                    if ok { throw HttpSyncError("Sync response exceeds the size limit.") }
                    break
                }
                body.append(byte)
            }
            try ensureSuccess(response: response, data: body)
            return HttpSyncKvFetched(body: body, contentType: header(http, "Content-Type") ?? "application/octet-stream",
                lastModified: header(http, "Last-Modified") ?? "", etag: header(http, "ETag") ?? "")
        }
        throw HttpSyncError("Sync server kept rate-limiting requests (HTTP 429). Try again in a moment.")
    }

    @concurrent public func get(key: String) async throws -> HttpSyncKvFetched? {
        let request = try makeRequest("get", ["key": key])
        let (data, response) = try await perform(request)
        guard let http = response as? HTTPURLResponse else {
            throw HttpSyncError("Sync server returned a non-HTTP response.")
        }
        if http.statusCode == 404 { return nil }
        try ensureSuccess(response: response, data: data)
        return HttpSyncKvFetched(
            body: data,
            contentType: header(http, "Content-Type") ?? "application/octet-stream",
            lastModified: header(http, "Last-Modified") ?? "",
            etag: header(http, "ETag") ?? ""
        )
    }

    public func downloadToFile(key: String, targetURL: URL) async throws -> HttpSyncKvFileFetched? {
        try await downloadToFile(key: key, targetURL: targetURL, expectedPartBytes: nil)
    }

    public func downloadBookPart(key: String, targetURL: URL, expectedBytes: Int) async throws -> HttpSyncKvFileFetched? {
        try await downloadToFile(key: key, targetURL: targetURL, expectedPartBytes: expectedBytes)
    }

    private func downloadToFile(key: String, targetURL: URL, expectedPartBytes: Int?) async throws -> HttpSyncKvFileFetched? {
        let request = try makeRequest("get", ["key": key])
        if let background {
            for attempt in 0...Self.maxRateLimitRetries {
                do {
                    try Task.checkCancellation()
                    try await Self.requestGate.wait()
                    return try await background().download(request, to: targetURL, expectedPartBytes: expectedPartBytes) { [onTransfer] done, total in
                        onTransfer(.init(key: key, uploading: false, completed: done, total: total))
                    }
                } catch {
                    try Task.checkCancellation()
                    if let http = error as? HttpSyncDownloadHTTPError {
                        if shouldRetryRateLimit(response: http.response, attempt: attempt) {
                            try await waitForRateLimit(response: http.response, attempt: attempt)
                            continue
                        }
                        throw HttpSyncError(parseError(code: http.response.statusCode, rawBody: ""), statusCode: http.response.statusCode)
                    }
                    guard attempt < 2, Self.isNetworkFailure(error) else { throw error }
                    try await Task.sleep(for: .seconds(attempt + 1))
                }
            }
        }
        let (tempURL, response) = try await downloadData(request)
        defer { try? FileManager.default.removeItem(at: tempURL) }
        guard let http = response as? HTTPURLResponse else {
            throw HttpSyncError("Sync server returned a non-HTTP response.")
        }
        if http.statusCode == 404 { return nil }
        guard (200...299).contains(http.statusCode) else {
            let input = try? FileHandle(forReadingFrom: tempURL)
            defer { try? input?.close() }
            let raw = String(decoding: (try? input?.read(upToCount: 8192)) ?? Data(), as: UTF8.self)
            throw HttpSyncError(parseError(code: http.statusCode, rawBody: raw), statusCode: http.statusCode)
        }
        try FileManager.default.createDirectory(
            at: targetURL.deletingLastPathComponent(),
            withIntermediateDirectories: true
        )
        try Task.checkCancellation()
        let manager = FileManager.default
        if manager.fileExists(atPath: targetURL.path) { _ = try manager.replaceItemAt(targetURL, withItemAt: tempURL) }
        else { try manager.moveItem(at: tempURL, to: targetURL) }
        return HttpSyncKvFileFetched(
            contentType: header(http, "Content-Type") ?? "application/octet-stream",
            lastModified: header(http, "Last-Modified") ?? "",
            etag: header(http, "ETag") ?? ""
        )
    }

    // MARK: LIST

    @concurrent public func list(prefix: String?, since: String?, cursor: String?, limit: Int?) async throws -> HttpSyncKvList {
        var options: [String: Any] = [:]
        if let prefix { options["prefix"] = prefix }
        if let since { options["since"] = since }
        if let cursor { options["cursor"] = cursor }
        if let limit { options["limit"] = limit }
        let request = try makeRequest("list", options)
        let (data, response) = try await perform(request)
        try ensureSuccess(response: response, data: data)
        do {
            return try Self.jsonDecoder.decode(HttpSyncKvList.self, from: data)
        } catch {
            throw HttpSyncError("Sync server returned malformed JSON for the key listing.")
        }
    }

    // MARK: DELETE

    public func delete(key: String) async throws {
        let request = try makeRequest("delete", ["key": key])
        let (data, response) = try await perform(request)
        guard let http = response as? HTTPURLResponse else {
            throw HttpSyncError("Sync server returned a non-HTTP response.")
        }
        // 204 (deleted) and 404 (already gone) both satisfy the post-condition.
        if http.statusCode == 204 || http.statusCode == 404 { return }
        try ensureSuccess(response: response, data: data)
    }

    public func delete(key: String, ifMatch etag: String) async throws {
        guard let expected = try HttpSyncKvWriteCondition.matching(etag).etag else {
            throw HttpSyncError("A revision is required for conditional deletion.")
        }
        // Older servers silently ignore If-Match on DELETE. Check support on
        // this authenticated resource. The atomic comparison happens on DELETE.
        var request = try makeRequest("delete", ["key": key])
        var probe = request
        probe.httpMethod = "HEAD"
        probe.cachePolicy = .reloadIgnoringLocalCacheData
        let (data, response) = try await perform(probe)
        if (response as? HTTPURLResponse)?.statusCode == 404 {
            throw HttpSyncError("The item was removed on another device.", statusCode: 412)
        }
        try ensureSuccess(response: response, data: data)
        guard let http = response as? HTTPURLResponse,
              header(http, "X-Book-Sync-Conditional-Delete") == "1" else {
            throw HttpSyncError("Update the Book Sync server to support conditional deletion.")
        }
        try Task.checkCancellation()
        request.setValue("\"\(expected)\"", forHTTPHeaderField: "If-Match")
        let (body, result) = try await perform(request)
        if (result as? HTTPURLResponse)?.statusCode == 404 {
            throw HttpSyncError("The item was removed on another device.", statusCode: 412)
        }
        try ensureSuccess(response: result, data: body)
        guard (result as? HTTPURLResponse)?.statusCode == 204 else {
            throw HttpSyncError("The server did not confirm removal.")
        }
    }

    // MARK: - Multipart upload

    private struct MultipartStartResponse: Decodable { let uploadId: String }
    private struct MultipartCompleteResponse: Decodable {
        let key: String
        let lastModified: String
        let etag: String?
        let size: Int64?
        let contentType: String?
    }

    private func putFileMultipart(key: String, contentType: String, fileURL: URL) async throws -> HttpSyncKvWriteResponse {
        guard multipartPartSizeBytes >= 1, multipartPartSizeBytes <= Self.maxMultipartPartSizeBytes else {
            throw HttpSyncError("Invalid multipart part size configuration.")
        }
        var uploadId: String? = nil
        do {
            let id = try await startMultipartUpload(key: key, contentType: contentType)
            uploadId = id
            let parts = try await uploadMultipartParts(uploadId: id, fileURL: fileURL, key: key)
            return try await completeMultipartUpload(uploadId: id, parts: parts, fallbackContentType: contentType)
        } catch {
            if let uploadId { await cancelMultipartUploadQuietly(uploadId: uploadId) }
            throw error
        }
    }

    private func startMultipartUpload(key: String, contentType: String) async throws -> String {
        let request = try makeRequest("multipart-start", ["key": key, "contentType": contentType])
        let (data, response) = try await perform(request, uploadBody: request.httpBody)
        try ensureSuccess(response: response, data: data)
        do {
            return try Self.jsonDecoder.decode(MultipartStartResponse.self, from: data).uploadId
        } catch {
            throw HttpSyncError("Sync server returned malformed JSON starting a multipart upload.")
        }
    }

    private func uploadMultipartParts(uploadId: String, fileURL: URL, key: String) async throws -> [Int] {
        let handle = try FileHandle(forReadingFrom: fileURL)
        defer { try? handle.close() }
        var parts: [Int] = []
        var partNumber = 1
        var uploaded: Int64 = 0
        let total = Int64((try fileURL.resourceValues(forKeys: [.fileSizeKey])).fileSize ?? 0)
        onTransfer(.init(key: key, uploading: true, completed: 0, total: total))
        while true {
            try Task.checkCancellation()
            let chunk = try handle.read(upToCount: Int(multipartPartSizeBytes)) ?? Data()
            if chunk.isEmpty { break }
            let offset = uploaded
            try await uploadMultipartPart(uploadId: uploadId, partNumber: partNumber, chunk: chunk) { [onTransfer] done in
                onTransfer(.init(key: key, uploading: true, completed: offset + done, total: total))
            }
            uploaded += Int64(chunk.count)
            parts.append(partNumber)
            partNumber += 1
        }
        return parts
    }

    private func uploadMultipartPart(uploadId: String, partNumber: Int, chunk: Data, progress: @escaping @Sendable (Int64) -> Void) async throws {
        let request = try makeRequest("multipart-part", ["uploadId": uploadId, "partNumber": partNumber])
        let (data, response) = try await perform(request, uploadBody: chunk, progress: progress)
        try ensureSuccess(response: response, data: data)
    }

    private func completeMultipartUpload(uploadId: String, parts: [Int], fallbackContentType: String) async throws -> HttpSyncKvWriteResponse {
        let request = try makeRequest("multipart-complete", ["uploadId": uploadId, "parts": parts])
        let (data, response) = try await perform(request, uploadBody: request.httpBody)
        try ensureSuccess(response: response, data: data)
        do {
            let decoded = try Self.jsonDecoder.decode(MultipartCompleteResponse.self, from: data)
            return HttpSyncKvWriteResponse(
                key: decoded.key,
                lastModified: decoded.lastModified,
                etag: decoded.etag,
                size: decoded.size.map { Int(clamping: $0) },
                contentType: decoded.contentType ?? fallbackContentType
            )
        } catch {
            throw HttpSyncError("Sync server returned malformed JSON completing a multipart upload.")
        }
    }

    private func cancelMultipartUploadQuietly(uploadId: String) async {
        guard let request = try? makeRequest("multipart-abort", ["uploadId": uploadId]) else { return }
        // Best effort only; the user-facing error should be the original upload failure.
        _ = try? await session.data(for: request)
    }

    // MARK: - Networking primitives

    private func makeRequest(_ action: String, _ options: [String: Any]) throws -> URLRequest {
        guard HttpSyncConfig(baseURL: baseURL, token: bearerToken).isConfigured else {
            throw HttpSyncError("Set a valid Book Sync server and token.")
        }
        var payload = options
        payload["baseUrl"] = baseURL
        payload["bearerToken"] = bearerToken
        payload["action"] = action
        guard let result = try core("sync.request", payload) as? [String: Any],
              let urlString = result["url"] as? String, let url = URL(string: urlString),
              let method = result["method"] as? String,
              let headers = result["headers"] as? [String: String] else {
            throw HttpSyncError("Could not prepare the HTTP Sync request.")
        }
        var request = URLRequest(url: url)
        request.httpMethod = method
        request.allHTTPHeaderFields = headers
        request.httpBody = (result["body"] as? String).map { Data($0.utf8) }
        return request
    }

    private func perform(_ request: URLRequest, uploadBody: Data? = nil, progress: (@Sendable (Int64) -> Void)? = nil) async throws -> (Data, URLResponse) {
        for attempt in 0...Self.maxRateLimitRetries {
            do {
                try Task.checkCancellation()
                try await Self.requestGate.wait()
                let result: (Data, URLResponse)
                if let uploadBody {
                    var bodyless = request
                    bodyless.httpBody = nil
                    result = try await session.upload(for: bodyless, from: uploadBody,
                        delegate: progress.map { PrivateLibraryRequestDelegate(progress: $0) })
                } else {
                    result = try await session.data(for: request)
                }
                if shouldRetryRateLimit(response: result.1, attempt: attempt) {
                    try await waitForRateLimit(response: result.1, attempt: attempt)
                    continue
                }
                return result
            } catch is CancellationError {
                throw CancellationError()
            } catch {
                try Task.checkCancellation()
                throw HttpSyncError(friendlyMessage(error))
            }
        }
        throw HttpSyncError("Sync server kept rate-limiting requests (HTTP 429). Try again in a moment.")
    }

    private func uploadFile(request: inout URLRequest, fileURL: URL, progress: @escaping @Sendable (Int64) -> Void) async throws -> (Data, URLResponse) {
        for attempt in 0...Self.maxRateLimitRetries {
            do {
                try Task.checkCancellation()
                try await Self.requestGate.wait()
                let result = try await session.upload(for: request, fromFile: fileURL,
                    delegate: PrivateLibraryRequestDelegate(progress: progress))
                if shouldRetryRateLimit(response: result.1, attempt: attempt) {
                    try await waitForRateLimit(response: result.1, attempt: attempt)
                    continue
                }
                return result
            } catch is CancellationError {
                throw CancellationError()
            } catch {
                try Task.checkCancellation()
                throw HttpSyncError(friendlyMessage(error))
            }
        }
        throw HttpSyncError("Sync server kept rate-limiting requests (HTTP 429). Try again in a moment.")
    }

    private func downloadData(_ request: URLRequest) async throws -> (URL, URLResponse) {
        for attempt in 0...Self.maxRateLimitRetries {
            do {
                try Task.checkCancellation()
                try await Self.requestGate.wait()
                let result = try await session.download(for: request)
                if shouldRetryRateLimit(response: result.1, attempt: attempt) {
                    try? FileManager.default.removeItem(at: result.0)
                    try await waitForRateLimit(response: result.1, attempt: attempt)
                    continue
                }
                return result
            } catch is CancellationError {
                throw CancellationError()
            } catch {
                try Task.checkCancellation()
                throw HttpSyncError(friendlyMessage(error))
            }
        }
        throw HttpSyncError("Sync server kept rate-limiting requests (HTTP 429). Try again in a moment.")
    }

    private func shouldRetryRateLimit(response: URLResponse, attempt: Int) -> Bool {
        guard attempt < Self.maxRateLimitRetries,
              let http = response as? HTTPURLResponse else { return false }
        return http.statusCode == 429
    }

    /// Honor the server's Retry-After value when present. Flask-Limiter normally sends integer
    /// seconds, while RFC 9110 also permits an HTTP date; support both and fall back to bounded
    /// exponential backoff when a proxy strips the header.
    private func waitForRateLimit(response: URLResponse, attempt: Int) async throws {
        let delay = rateLimitDelay(response: response, attempt: attempt)
        await Self.requestGate.imposeCooldown(seconds: delay)
        try Task.checkCancellation()
    }

    private func rateLimitDelay(response: URLResponse, attempt: Int) -> TimeInterval {
        guard let http = response as? HTTPURLResponse,
              let raw = header(http, "Retry-After")?.trimmingCharacters(in: .whitespacesAndNewlines),
              !raw.isEmpty else {
            return min(30, pow(2, Double(attempt + 1)))
        }
        if let seconds = TimeInterval(raw) {
            return min(120, max(0.5, seconds))
        }
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.timeZone = TimeZone(secondsFromGMT: 0)
        formatter.dateFormat = "EEE',' dd MMM yyyy HH':'mm':'ss zzz"
        if let date = formatter.date(from: raw) {
            return min(120, max(0.5, date.timeIntervalSinceNow))
        }
        return min(30, pow(2, Double(attempt + 1)))
    }

    private func ensureSuccess(response: URLResponse, data: Data) throws {
        guard let http = response as? HTTPURLResponse else {
            throw HttpSyncError("Sync server returned a non-HTTP response.")
        }
        guard (200...299).contains(http.statusCode) else {
            throw HttpSyncError(parseError(code: http.statusCode, rawBody: String(decoding: data, as: UTF8.self)), statusCode: http.statusCode)
        }
    }

    private func decodeWriteResponse(_ data: Data) throws -> HttpSyncKvWriteResponse {
        do {
            return try Self.jsonDecoder.decode(HttpSyncKvWriteResponse.self, from: data)
        } catch {
            throw HttpSyncError("Sync server returned malformed JSON for the write response.")
        }
    }

    private func header(_ response: HTTPURLResponse, _ name: String) -> String? {
        response.value(forHTTPHeaderField: name)
    }

    private func parseError(code: Int, rawBody: String) -> String {
        (try? core("sync.error-message", ["status": code, "rawBody": rawBody]) as? String)
            ?? "HTTP sync request failed (HTTP \(code))."
    }

    /// Turns raw URLSession errors into messages a user can act on.
    private func friendlyMessage(_ error: Error) -> String {
        let nsError = error as NSError
        if nsError.domain == NSURLErrorDomain {
            switch nsError.code {
            case NSURLErrorCannotFindHost, NSURLErrorDNSLookupFailed:
                return "Can't reach the sync server — check your network or the base URL."
            case NSURLErrorCannotConnectToHost:
                return "Sync server is not reachable (connection refused). Is it up?"
            case NSURLErrorTimedOut:
                return "Sync request timed out. Network is too slow or the server is hung."
            case NSURLErrorNotConnectedToInternet, NSURLErrorNetworkConnectionLost:
                return "No network — try again when you're back online."
            case NSURLErrorSecureConnectionFailed, NSURLErrorServerCertificateUntrusted:
                return "TLS handshake with the sync server failed."
            default:
                break
            }
        }
        let raw = nsError.localizedDescription
        return raw.isEmpty ? "HTTP sync request failed." : "Network error: \(raw)"
    }

    static func isNetworkFailure(_ error: Error) -> Bool {
        let nsError = error as NSError
        guard nsError.domain == NSURLErrorDomain else { return false }
        switch nsError.code {
        case NSURLErrorNotConnectedToInternet,
             NSURLErrorNetworkConnectionLost,
             NSURLErrorCannotConnectToHost,
             NSURLErrorCannotFindHost,
             NSURLErrorTimedOut,
             NSURLErrorDataNotAllowed,
             NSURLErrorInternationalRoamingOff,
             NSURLErrorSecureConnectionFailed:
            return true
        default:
            return false
        }
    }
}
