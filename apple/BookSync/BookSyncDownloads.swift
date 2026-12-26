// Copyright © 2026 Manhhao.
// SPDX-License-Identifier: GPL-3.0-or-later

import Foundation
import CryptoKit

public nonisolated final class HttpSyncDownloadCache: @unchecked Sendable {
    public static let shared = HttpSyncDownloadCache()
    public init() {}
    private let lock = NSLock()
    private var active: [URL: Int] = [:]
    public static let retention: TimeInterval = 7 * 24 * 60 * 60

    public func directory(books: URL, key: String, archiveSHA: String) -> URL {
        let digest = SHA256.hash(data: Data((key + "\n" + archiveSHA).utf8)).map { String(format: "%02x", $0) }.joined()
        return books.appendingPathComponent(".http-sync-downloads", isDirectory: true).appendingPathComponent(digest, isDirectory: true)
    }
    /// Bytes already on disk for one archive, whole or partial.
    public func bytes(books: URL, key: String, archiveSHA: String) -> Int64 {
        let files = try? FileManager.default.contentsOfDirectory(
            at: directory(books: books, key: key, archiveSHA: archiveSHA), includingPropertiesForKeys: [.fileSizeKey])
        return (files ?? []).reduce(0) { $0 + Int64((try? $1.resourceValues(forKeys: [.fileSizeKey]))?.fileSize ?? 0) }
    }
    public func acquire(_ directory: URL, now: Date = Date()) throws {
        try lock.withLock {
            try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true,
                attributes: [.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication])
            try FileManager.default.setAttributes([.modificationDate: now], ofItemAtPath: directory.path)
            active[directory, default: 0] += 1
        }
    }
    public func release(_ directory: URL) {
        lock.withLock {
            if active[directory, default: 0] <= 1 { active[directory] = nil }
            else { active[directory, default: 0] -= 1 }
        }
    }
    public struct Summary: Sendable, Equatable {
        public init() {}
        public fileprivate(set) var count = 0
        public fileprivate(set) var bytes: Int64 = 0
    }
    public func summary(books: URL, excluding: Set<URL> = []) -> Summary {
        lock.withLock {
            let root = books.appendingPathComponent(".http-sync-downloads", isDirectory: true)
            let entries = (try? FileManager.default.contentsOfDirectory(at: root,
                includingPropertiesForKeys: [.isDirectoryKey, .isSymbolicLinkKey])) ?? []
            var result = Summary()
            for entry in entries where active[entry] == nil && !excluding.contains(entry) {
                guard entry.lastPathComponent.count == 64, entry.lastPathComponent.allSatisfy({ $0.isHexDigit }),
                      let values = try? entry.resourceValues(forKeys: [.isDirectoryKey, .isSymbolicLinkKey]),
                      values.isDirectory == true, values.isSymbolicLink != true else { continue }
                result.count += 1
                if let files = FileManager.default.enumerator(at: entry, includingPropertiesForKeys: [.fileSizeKey, .isRegularFileKey, .isSymbolicLinkKey]) {
                    for case let file as URL in files {
                        if let values = try? file.resourceValues(forKeys: [.fileSizeKey, .isRegularFileKey, .isSymbolicLinkKey]),
                           values.isRegularFile == true, values.isSymbolicLink != true {
                            result.bytes += Int64(values.fileSize ?? 0)
                        }
                    }
                }
            }
            return result
        }
    }
    /// Ignore unrelated files and all active transfers. Revalidate the timestamp at deletion.
    @discardableResult public func clean(books: URL, olderThan cutoff: Date, excluding: Set<URL> = []) -> Int {
        lock.withLock {
            let root = books.appendingPathComponent(".http-sync-downloads", isDirectory: true)
            let entries = (try? FileManager.default.contentsOfDirectory(at: root,
                includingPropertiesForKeys: [.contentModificationDateKey, .isDirectoryKey, .isSymbolicLinkKey])) ?? []
            var removed = 0
            for entry in entries where active[entry] == nil && !excluding.contains(entry) {
                guard entry.lastPathComponent.count == 64, entry.lastPathComponent.allSatisfy({ $0.isHexDigit }),
                      let attributes = try? entry.resourceValues(forKeys: [.contentModificationDateKey, .isDirectoryKey, .isSymbolicLinkKey]),
                      attributes.isDirectory == true, attributes.isSymbolicLink != true,
                      let modified = attributes.contentModificationDate, modified < cutoff else { continue }
                if (try? FileManager.default.removeItem(at: entry)) != nil { removed += 1 }
            }
            return removed
        }
    }
}

/// Foundation owns byte transfer, validation of Range/If-Range, and opaque resume data. The
/// application owns only its destination and checkpoint lifetime, including process relaunch.
@MainActor public final class BookSyncBackgroundDownloads {
    private let identifier: String
    private let currentAccount: @MainActor () -> HttpSyncConfig?
    private let didFinishEvents: @MainActor () -> Void

    /// Construct once for the app's background session. Return nil only while credentials
    /// are inaccessible. A disconnected account has an empty token instead.
    public init(identifier: String, currentAccount: @escaping @MainActor () -> HttpSyncConfig?,
                didFinishEvents: @escaping @MainActor () -> Void) {
        self.identifier = identifier
        self.currentAccount = currentAccount
        self.didFinishEvents = didFinishEvents
    }

    private lazy var session: URLSession = {
        let configuration = URLSessionConfiguration.background(withIdentifier: identifier)
        configuration.sessionSendsLaunchEvents = true
        configuration.isDiscretionary = false
        configuration.timeoutIntervalForRequest = 30
        configuration.timeoutIntervalForResource = 24 * 60 * 60
        configuration.urlCache = nil
        return URLSession(configuration: configuration, delegate: HttpSyncDownloadDelegate(owner: self), delegateQueue: .main)
    }()
    private struct Pending {
        let task: URLSessionDownloadTask
        let continuation: CheckedContinuation<HttpSyncKvFileFetched?, Error>
        let progress: @Sendable (Int64, Int64) -> Void
        var cancelling = false
    }
    private var pending: [Int: Pending] = [:]
    private var backgroundCompletions: [() -> Void] = []

    public func registerBackgroundCompletion(_ completion: @escaping () -> Void) {
        backgroundCompletions.append(completion)
    }

    public func restore() {
        // Reattach the background URLSession synchronously during launch / background wake.
        _ = session
        Task {
            let tasks = await session.allTasks
            // Before first unlock the Keychain is unavailable; never cancel active tasks as disconnected.
            guard let active = currentAccount() else { return }
            for task in tasks {
                let record = HttpSyncDownloadRecord(description: task.taskDescription)
                if record?.belongs(to: active) != true { task.cancel() }
            }
        }
    }

    public func interruptedSummary(books: URL) async -> HttpSyncDownloadCache.Summary {
        let tasks = await session.allTasks
        let active = Set(tasks.compactMap { HttpSyncDownloadRecord(description: $0.taskDescription)?.destination.deletingLastPathComponent() })
        return HttpSyncDownloadCache.shared.summary(books: books, excluding: active)
    }

    public func cleanDownloads(books: URL, olderThan cutoff: Date) async -> Int {
        let tasks = await session.allTasks
        let active = Set(tasks.compactMap { HttpSyncDownloadRecord(description: $0.taskDescription)?.destination.deletingLastPathComponent() })
        return HttpSyncDownloadCache.shared.clean(books: books, olderThan: cutoff, excluding: active)
    }

    public func download(_ request: URLRequest, to destination: URL, expectedPartBytes: Int? = nil,
                  progress: @escaping @Sendable (Int64, Int64) -> Void) async throws -> HttpSyncKvFileFetched? {
        let record = HttpSyncDownloadRecord(request: request, destination: destination)
        let existing = await session.allTasks
        try Task.checkCancellation()
        guard let active = currentAccount(), record.belongs(to: active) else { throw CancellationError() }
        let task: URLSessionDownloadTask
        if let running = existing.first(where: { record.matches(description: $0.taskDescription) && $0.state != .completed && $0.state != .canceling }) as? URLSessionDownloadTask {
            guard pending[running.taskIdentifier] == nil else { throw HttpSyncError("This book is already downloading.") }
            task = running
        } else {
            // A relaunched process can receive didFinishDownloadingTo before its importer
            // reattaches. Reuse only an installed immutable part for this exact active request.
            if let expectedPartBytes, let fetched = record.completedPart(expectedBytes: expectedPartBytes) {
                return fetched
            }
            try record.prepare()
            if let data = record.resumeData {
                task = session.downloadTask(withResumeData: data)
            } else {
                task = session.downloadTask(with: request)
            }
            task.taskDescription = record.description
        }
        return try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { continuation in
                pending[task.taskIdentifier] = Pending(task: task, continuation: continuation, progress: progress)
                if Task.isCancelled { cancel(taskID: task.taskIdentifier) }
                else { task.resume() }
            }
        } onCancel: {
            Task { @MainActor in self.cancel(taskID: task.taskIdentifier) }
        }
    }

    private func cancel(taskID: Int) {
        guard var entry = pending[taskID], !entry.cancelling else { return }
        entry.cancelling = true
        pending[taskID] = entry
        entry.task.cancel { data in
            Task { @MainActor in
                guard let current = self.pending[taskID], current.cancelling else { return }
                if let record = HttpSyncDownloadRecord(description: current.task.taskDescription) {
                    try? record.saveResumeData(data)
                }
                self.finish(taskID: taskID, result: .failure(CancellationError()))
            }
        }
    }

    func received(_ task: URLSessionDownloadTask, written: Int64, total: Int64) {
        pending[task.taskIdentifier]?.progress(written, total)
    }

    func completed(_ task: URLSessionDownloadTask, staged: URL) {
        guard let record = HttpSyncDownloadRecord(description: task.taskDescription) else { return }
        guard pending[task.taskIdentifier]?.cancelling != true else { return }
        // An in-flight or restored transfer can complete after its owner disconnects.
        guard let active = currentAccount() else {
            finish(taskID: task.taskIdentifier, result: .failure(CocoaError(.fileReadNoPermission)))
            return
        }
        guard record.belongs(to: active) else {
            finish(taskID: task.taskIdentifier, result: .failure(CancellationError()))
            return
        }
        do {
            guard let response = task.response as? HTTPURLResponse else { throw HttpSyncError("Sync server returned a non-HTTP response.") }
            if response.statusCode == 404 {
                record.discard()
                finish(taskID: task.taskIdentifier, result: .success(nil)); return
            }
            guard response.url?.absoluteString == record.url else {
                throw HttpSyncError("The sync server redirected the book download to a different URL.")
            }
            guard (200...299).contains(response.statusCode) else {
                // Drop stale resume data on 4xx (e.g. HTTP 416 Range Not Satisfiable) so retries start cleanly.
                if (400...499).contains(response.statusCode) {
                    try? record.saveResumeData(nil)
                }
                throw HttpSyncDownloadHTTPError(response: response)
            }
            let fetched = HttpSyncKvFileFetched(contentType: response.value(forHTTPHeaderField: "Content-Type") ?? "application/octet-stream",
                lastModified: response.value(forHTTPHeaderField: "Last-Modified") ?? "", etag: response.value(forHTTPHeaderField: "ETag") ?? "")
            try record.install(staged: staged, fetched: fetched)
            finish(taskID: task.taskIdentifier, result: .success(fetched))
        } catch { finish(taskID: task.taskIdentifier, result: .failure(error)) }
    }

    func failed(_ task: URLSessionTask, error: Error) {
        guard pending[task.taskIdentifier]?.cancelling != true else { return }
        if let record = HttpSyncDownloadRecord(description: task.taskDescription) {
            try? record.saveResumeData((error as NSError).userInfo[NSURLSessionDownloadTaskResumeData] as? Data)
        }
        finish(taskID: task.taskIdentifier, result: .failure(error))
    }

    private func finish(taskID: Int, result: Result<HttpSyncKvFileFetched?, Error>) {
        pending.removeValue(forKey: taskID)?.continuation.resume(with: result)
    }

    func finishedEvents() {
        let completions = backgroundCompletions
        backgroundCompletions = []
        for completion in completions { completion() }
        // If the process was relaunched, no old Swift continuation exists. The verified archive
        // stays in the cache and the next reconcile installs it without fetching it again.
        didFinishEvents()
    }
}

/// Persisted descriptions contain an account fingerprint, never the bearer token. Foundation's
/// opaque resume data remains inside protected, backup-excluded app storage.
public nonisolated struct HttpSyncDownloadRecord: Codable, Equatable {
    public let url: String
    public let identity: String
    public let destination: URL
    public init(request: URLRequest, destination: URL) {
        url = request.url!.absoluteString
        identity = SHA256.hash(data: Data((url + "\n" + (request.value(forHTTPHeaderField: "Authorization") ?? "")).utf8))
            .map { String(format: "%02x", $0) }.joined()
        self.destination = destination
    }
    public init?(description: String?) {
        guard let data = description?.data(using: .utf8), let decoded = try? JSONDecoder().decode(Self.self, from: data) else { return nil }
        self = decoded
    }
    public func matches(description: String?) -> Bool { Self(description: description) == self }
    public func belongs(to config: HttpSyncConfig) -> Bool {
        guard config.isConfigured, url.hasPrefix(config.baseURL + "/"), let endpoint = URL(string: url) else { return false }
        var request = URLRequest(url: endpoint)
        request.setValue("Bearer " + config.token, forHTTPHeaderField: "Authorization")
        return self == Self(request: request, destination: destination)
    }
    public var description: String { String(decoding: try! JSONEncoder().encode(self), as: UTF8.self) }
    public var resumeURL: URL { destination.appendingPathExtension("resume") }
    public var identityURL: URL { destination.appendingPathExtension("request") }
    public var responseURL: URL { destination.appendingPathExtension("response") }
    private var ownsDestination: Bool { (try? String(contentsOf: identityURL, encoding: .utf8)) == identity }
    func completedPart(expectedBytes: Int) -> HttpSyncKvFileFetched? {
        guard expectedBytes > 0, ownsDestination,
              !FileManager.default.fileExists(atPath: resumeURL.path),
              let values = try? destination.resourceValues(forKeys: [.isRegularFileKey, .isSymbolicLinkKey, .fileSizeKey]),
              values.isRegularFile == true, values.isSymbolicLink != true, values.fileSize == expectedBytes,
              let metadata = try? Data(contentsOf: responseURL) else { return nil }
        return try? JSONDecoder().decode(HttpSyncKvFileFetched.self, from: metadata)
    }
    public var resumeData: Data? {
        guard ownsDestination else { return nil }
        return try? Data(contentsOf: resumeURL)
    }
    public func prepare() throws {
        let fm = FileManager.default
        var directory = destination.deletingLastPathComponent()
        try fm.createDirectory(at: directory, withIntermediateDirectories: true,
            attributes: [.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication])
        var values = URLResourceValues(); values.isExcludedFromBackup = true
        try directory.setResourceValues(values)
        if !ownsDestination { removeFiles() }
        try identity.write(to: identityURL, atomically: true, encoding: .utf8)
    }
    public func saveResumeData(_ data: Data?) throws {
        guard ownsDestination else { return }
        if let data { try data.write(to: resumeURL, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication]) }
        else { try? FileManager.default.removeItem(at: resumeURL) }
    }
    public func install(staged: URL, fetched: HttpSyncKvFileFetched) throws {
        guard ownsDestination else { throw CancellationError() }
        let fm = FileManager.default
        if fm.fileExists(atPath: destination.path) { _ = try fm.replaceItemAt(destination, withItemAt: staged) }
        else { try fm.moveItem(at: staged, to: destination) }
        try fm.setAttributes([.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication], ofItemAtPath: destination.path)
        try JSONEncoder().encode(fetched).write(to: responseURL, options: .atomic)
        try? fm.removeItem(at: resumeURL)
    }
    public func discard() {
        guard ownsDestination else { return }
        removeFiles()
    }
    private func removeFiles() {
        for file in [destination, resumeURL, identityURL, responseURL] { try? FileManager.default.removeItem(at: file) }
    }
}

nonisolated private final class HttpSyncDownloadDelegate: NSObject, URLSessionDownloadDelegate {
    @MainActor private weak var owner: BookSyncBackgroundDownloads?
    @MainActor init(owner: BookSyncBackgroundDownloads) { self.owner = owner }

    func urlSession(_ session: URLSession, downloadTask: URLSessionDownloadTask, didFinishDownloadingTo location: URL) {
        // The location is valid only until this delegate callback returns.
        MainActor.assumeIsolated { owner?.completed(downloadTask, staged: location) }
    }
    func urlSession(_ session: URLSession, downloadTask: URLSessionDownloadTask, didWriteData bytesWritten: Int64,
                    totalBytesWritten: Int64, totalBytesExpectedToWrite: Int64) {
        MainActor.assumeIsolated { owner?.received(downloadTask, written: totalBytesWritten, total: totalBytesExpectedToWrite) }
    }
    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        if let error { MainActor.assumeIsolated { owner?.failed(task, error: error) } }
    }
    func urlSessionDidFinishEvents(forBackgroundURLSession session: URLSession) {
        MainActor.assumeIsolated { owner?.finishedEvents() }
    }
}


nonisolated struct HttpSyncDownloadHTTPError: Error {
    let response: HTTPURLResponse
}
