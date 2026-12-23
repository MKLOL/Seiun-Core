import Foundation

public nonisolated enum DictionaryDownloadError: LocalizedError {
    case httpStatus(Int)
    case invalidArchive
    case importFailed(String)

    public var errorDescription: String? {
        switch self {
        case .httpStatus(let status): "The dictionary server returned HTTP \(status). Please try again."
        case .invalidArchive: "The dictionary server did not return a ZIP archive. Please try again."
        case .importFailed(let detail): "Could not import the dictionary: \(detail)"
        }
    }
}

/// Release downloads redirect to short-lived signed URLs. Do not reuse a cached redirect on
/// the next setup attempt, and never hand an HTTP error page to the native ZIP importer.
public nonisolated enum YomitanDownload {
    public static func archive(from url: URL) async throws -> URL {
        try await archive(from: url, maximumBytes: 2 << 30)
    }

    public static func archive(from url: URL,
                        resolveFallback: @Sendable (URL) async throws -> URL? = { try await githubReleaseAsset(for: $0) },
                        load: @Sendable (URLRequest) async throws -> (URL, URLResponse)) async throws -> URL {
        let file = try await fetch(from: url, discard: { try? FileManager.default.removeItem(at: $0) },
                                   resolveFallback: resolveFallback, load: load)
        do {
            let handle = try FileHandle(forReadingFrom: file)
            defer { try? handle.close() }
            guard try handle.read(upToCount: 4) == Data([0x50, 0x4b, 0x03, 0x04]) else {
                throw DictionaryDownloadError.invalidArchive
            }
            return file
        } catch {
            try? FileManager.default.removeItem(at: file)
            throw error
        }
    }

    public static func fetch<Value: Sendable>(from url: URL,
                                      discard: @Sendable (Value) -> Void = { _ in },
                                      resolveFallback: @Sendable (URL) async throws -> URL? = { try await githubReleaseAsset(for: $0) },
                                      load: @Sendable (URLRequest) async throws -> (Value, URLResponse)) async throws -> Value {
        var request = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalAndRemoteCacheData)
        request.timeoutInterval = 120
        do {
            return try await fetch(request: request, discard: discard, load: load)
        } catch {
            try Task.checkCancellation()
            guard let fallback = try await resolveFallback(url) else { throw error }
            request.url = fallback
            // GitHub's public asset API streams the binary with this media type. Without
            // it the same endpoint returns asset metadata instead of dictionary contents.
            request.setValue("application/octet-stream", forHTTPHeaderField: "Accept")
            return try await fetch(request: request, discard: discard, load: load)
        }
    }

    private static func fetch<Value: Sendable>(request original: URLRequest,
                                              discard: @Sendable (Value) -> Void,
                                              load: @Sendable (URLRequest) async throws -> (Value, URLResponse)) async throws -> Value {
        var request = original
        for attempt in 0...1 {
            do {
                let (value, response) = try await load(request)
                guard let response = response as? HTTPURLResponse else {
                    discard(value)
                    throw URLError(.badServerResponse)
                }
                guard (200..<300).contains(response.statusCode) else {
                    discard(value)
                    let status = response.statusCode
                    let expiredRelease = original.url?.host == "github.com" && [403, 618].contains(status)
                    if attempt == 0 && (expiredRelease || [408, 429, 500, 502, 503, 504].contains(status)) {
                        if expiredRelease {
                            // Also bypass intermediary caches holding an expired GitHub redirect.
                            var components = original.url.flatMap { URLComponents(url: $0, resolvingAgainstBaseURL: false) }
                            var items = components?.queryItems ?? []
                            items.append(.init(name: "sui_retry", value: UUID().uuidString))
                            components?.queryItems = items
                            request.url = components?.url ?? original.url
                        }
                        continue
                    }
                    throw DictionaryDownloadError.httpStatus(status)
                }
                return value
            } catch let error as URLError where attempt == 0 && [.timedOut, .networkConnectionLost].contains(error.code) {
                continue
            }
        }
        throw URLError(.badServerResponse)
    }

    /// The browser download endpoint can time out while the official API still serves the
    /// same release asset. Only recognized public release URLs are eligible for this route.
    public static func githubReleaseAsset(for url: URL,
                                   load: @Sendable (URLRequest) async throws -> (Data, URLResponse) = {
                                       try await URLSession.shared.data(for: $0)
                                   }) async throws -> URL? {
        guard url.scheme == "https", url.host == "github.com" else { return nil }
        let parts = url.pathComponents.filter { $0 != "/" }
        guard parts.count == 6, parts[2] == "releases" else { return nil }
        let releasePath: String
        if parts[3] == "latest", parts[4] == "download" { releasePath = "latest" }
        else if parts[3] == "download" { releasePath = "tags/\(parts[4])" }
        else { return nil }
        guard let metadata = URL(string: "https://api.github.com/repos/\(parts[0])/\(parts[1])/releases/\(releasePath)") else { return nil }
        let data = try await fetch(from: metadata, resolveFallback: { _ in nil }) { request in
            var request = request
            request.setValue("application/vnd.github+json", forHTTPHeaderField: "Accept")
            return try await load(request)
        }
        let release = try JSONDecoder().decode(GitHubRelease.self, from: data)
        guard let asset = release.assets.first(where: { $0.name == parts[5] }),
              asset.url.scheme == "https", asset.url.host == "api.github.com",
              asset.url.path.hasPrefix("/repos/\(parts[0])/\(parts[1])/releases/assets/") else { return nil }
        return asset.url
    }

    private struct GitHubRelease: Decodable, Sendable {
        let assets: [Asset]
        struct Asset: Decodable, Sendable { let name: String; let url: URL }
    }

    /// Streams a remote archive to a temporary file and stops as soon as it exceeds the cap,
    /// so a hostile index cannot fill the device before being refused. The caller removes the file.
    public static func archive(from url: URL, maximumBytes limit: UInt64) async throws -> URL {
        try await archive(from: url) { request in try await stream(request, limit: limit) }
    }

    static func stream(_ request: URLRequest, limit: UInt64,
                       configuration: URLSessionConfiguration = .default) async throws -> (URL, URLResponse) {
        let transfer = ArchiveTransfer(limit: limit)
        let session = URLSession(configuration: configuration, delegate: transfer, delegateQueue: nil)
        let task = session.dataTask(with: request)
        defer { session.finishTasksAndInvalidate() }
        return try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { completion in
                session.delegateQueue.addOperation {
                    transfer.completion = completion
                    if transfer.cancelled { task.cancel() } else { task.resume() }
                }
            }
        } onCancel: {
            session.delegateQueue.addOperation {
                transfer.cancelled = true
                if transfer.completion != nil { task.cancel() }
            }
        }
    }
}

/// Foundation calls these methods on the session's serial delegate queue. Write the incoming
/// buffers directly so the size cap applies during transfer, including for chunked responses.
private nonisolated final class ArchiveTransfer: NSObject, URLSessionDataDelegate, @unchecked Sendable {
    let limit: UInt64
    let file = FileManager.default.temporaryDirectory.appendingPathComponent("sui-dictionary-\(UUID().uuidString).zip")
    var completion: CheckedContinuation<(URL, URLResponse), Error>?
    var cancelled = false
    private var handle: FileHandle?
    private var written: UInt64 = 0
    private var writeError: Error?

    init(limit: UInt64) { self.limit = limit }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive response: URLResponse,
                    completionHandler: @escaping @Sendable (URLSession.ResponseDisposition) -> Void) {
        do {
            guard let http = response as? HTTPURLResponse else { throw URLError(.badServerResponse) }
            guard (200..<300).contains(http.statusCode) else {
                // fetch() handles HTTP retries. Skip the error body entirely.
                completionHandler(.cancel)
                return
            }
            if response.expectedContentLength > 0, UInt64(response.expectedContentLength) > limit {
                throw URLError(.dataLengthExceedsMaximum)
            }
            guard FileManager.default.createFile(atPath: file.path, contents: nil) else { throw CocoaError(.fileWriteUnknown) }
            handle = try FileHandle(forWritingTo: file)
            completionHandler(.allow)
        } catch {
            writeError = error
            completionHandler(.cancel)
        }
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        guard writeError == nil, let handle else { return }
        do {
            guard UInt64(data.count) <= limit - written else { throw URLError(.dataLengthExceedsMaximum) }
            try handle.write(contentsOf: data)
            written += UInt64(data.count)
        } catch {
            writeError = error
            dataTask.cancel()
        }
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        let result = Result<(URL, URLResponse), Error> {
            try handle?.close()
            if cancelled { throw CancellationError() }
            if let writeError { throw writeError }
            if let http = task.response as? HTTPURLResponse, !(200..<300).contains(http.statusCode) {
                return (file, http)
            }
            if let error { throw error }
            guard let response = task.response, handle != nil else { throw URLError(.badServerResponse) }
            return (file, response)
        }
        if case .failure = result { try? FileManager.default.removeItem(at: file) }
        completion?.resume(with: result)
        completion = nil
    }
}
