// Copyright © 2026 Manhhao.
// SPDX-License-Identifier: GPL-3.0-or-later

import Foundation

public nonisolated struct PodcastHTTPError: LocalizedError {
    public let status: Int
    public let message: String
    public var errorDescription: String? { message }
    public init(status: Int, message: String) {
        self.status = status
        self.message = message
    }
}

public nonisolated struct PodcastAPI: Sendable {
    public static let maximumTranscriptBytes = 2 * 1024 * 1024
    public init() {}
    private static let session = URLSession(configuration: .ephemeral, delegate: PrivateLibraryRequestDelegate(), delegateQueue: nil)
    public static func request(config: HttpSyncConfig, suffix: String, post: Bool = false) throws -> URLRequest {
        guard let base = URLComponents(string: config.baseURL), base.user == nil, base.password == nil,
              base.query == nil, base.fragment == nil, config.isConfigured else { throw PodcastHTTPError(status: 0, message: "Set a valid HTTPS book sync server and token.") }
        guard let url = URL(string: config.baseURL + "/v1/podcasts" + suffix) else { throw PodcastHTTPError(status: 0, message: "Invalid podcast server.") }
        var request = URLRequest(url: url)
        request.setValue("Bearer " + config.token, forHTTPHeaderField: "Authorization")
        request.timeoutInterval = 45
        if post { request.httpMethod = "POST"; request.httpBody = Data() }
        return request
    }
    public func access(config: HttpSyncConfig) async throws -> Bool {
        struct Access: Decodable, Sendable { let enabled: Bool? }
        return try await get(Access.self, config: config, suffix: "/access").enabled ?? false
    }
    public func catalogue<T: Decodable & Sendable>(_ type: T.Type, config: HttpSyncConfig) async throws -> T {
        try await get(type, config: config)
    }

    public func transcript<T: Decodable & Sendable>(_ type: T.Type, config: HttpSyncConfig, id: String) async throws -> T {
        guard PodcastRules.validID(id) else { throw PodcastHTTPError(status: 0, message: "Invalid podcast episode.") }
        return try await get(type, config: config, suffix: "/\(id)/transcript")
    }

    public func prepare<T: Decodable & Sendable>(_ type: T.Type, config: HttpSyncConfig, id: String) async throws -> T {
        guard PodcastRules.validID(id) else { throw PodcastHTTPError(status: 0, message: "Invalid podcast episode.") }
        return try await get(type, config: config, suffix: "/\(id)/prepare", post: true)
    }

    /// Off the caller's actor: the visible Podcasts tab polls the listing every five seconds, and
    /// reading and decoding it must not run on the main thread.
    @concurrent private func get<T: Decodable & Sendable>(_ type: T.Type, config: HttpSyncConfig, suffix: String = "", post: Bool = false) async throws -> T {
        let (bytes, response) = try await Self.session.bytes(for: Self.request(config: config, suffix: suffix, post: post))
        defer { bytes.task.cancel() }
        guard let http = response as? HTTPURLResponse else { throw PodcastHTTPError(status: 0, message: "Invalid server response.") }
        var data = Data()
        let ok = (200..<300).contains(http.statusCode)
        let limit = ok ? Self.maximumTranscriptBytes : 8192
        for try await byte in bytes {
            if data.count >= limit {
                if !ok { break }
                throw PodcastHTTPError(status: http.statusCode, message: "The podcast listing is too large.")
            }
            data.append(byte)
        }
        guard ok else {
            let object = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any]
            throw PodcastHTTPError(status: http.statusCode, message: PodcastRules.display(object?["error"] as? String) ?? "HTTP \(http.statusCode)")
        }
        return try PodcastRules.decoder().decode(type, from: data)
    }
}

public nonisolated enum PodcastRules {
    public static func validID(_ value: String) -> Bool { value.count == 64 && value.utf8.allSatisfy { (48...57).contains($0) || (97...102).contains($0) } }
    public static func account(baseURL: String, token: String) -> String {
        HttpSyncConfig(baseURL: baseURL, token: token).account
    }
    public static func display(_ value: String?) -> String? {
        guard let value else { return nil }
        let result = value.replacingOccurrences(of: #"[\p{Z}\p{Cc}\p{Cf}]+"#, with: " ", options: .regularExpression).trimmingCharacters(in: .whitespacesAndNewlines)
        return result.isEmpty ? nil : String(result.prefix(300))
    }
    /// Underlying file and transport errors can contain private paths or URLs. Only the
    /// server's deliberately supplied error text is suitable for direct display.
    public static func failureMessage(_ error: Error) -> String {
        if let error = error as? PodcastHTTPError { return display(error.message) ?? "The podcast request failed." }
        if let error = error as? URLError {
            switch error.code {
            case .notConnectedToInternet, .networkConnectionLost: return "The network connection was lost. Try again when connected."
            case .timedOut: return "The podcast server took too long to respond. Try again."
            case .cancelled: return "The download was cancelled."
            default: return "Could not reach the podcast server. Try again."
            }
        }
        if error is DecodingError { return "The podcast server returned an invalid response." }
        if error is CocoaError { return "Could not save the lesson. Check the available storage and try again." }
        return "The podcast operation failed. Try again."
    }
    public static func decoder() -> JSONDecoder { let d = JSONDecoder(); d.keyDecodingStrategy = .convertFromSnakeCase; return d }
    public static func encoder() -> JSONEncoder { let e = JSONEncoder(); e.keyEncodingStrategy = .convertToSnakeCase; e.outputFormatting = [.sortedKeys]; return e }
}

/// Session task IDs are unique for the lifetime of a URLSession. A generation distinguishes
/// a cancelled transfer from a new one even when the user returns to the same account.
public nonisolated struct PodcastDownloadEpochs {
    public init() {}
    private var generation = 0
    private var tasks: [Int: Int] = [:]
    private var cancelledThrough: [String: Int] = [:]

    public mutating func record(_ taskID: Int) { tasks[taskID] = tasks[taskID] ?? generation }
    public mutating func retire(accounts: Set<String>) {
        for account in accounts { cancelledThrough[account] = generation }
        generation += 1
    }
    public func isRetired(_ taskID: Int, account: String) -> Bool {
        guard let cutoff = cancelledThrough[account] else { return false }
        return (tasks[taskID] ?? -1) <= cutoff
    }
    public func accepts(_ taskID: Int, account: String, currentTaskID: Int?) -> Bool {
        guard !isRetired(taskID, account: account) else { return false }
        if let currentTaskID { return currentTaskID == taskID }
        // Unregistered callbacks may be queued completion events from a cold relaunch.
        return tasks[taskID] == nil
    }
}

public nonisolated enum PodcastDownloadPart: String, Sendable {
    case lesson, transcript, original
    public var isTranscript: Bool { self != .lesson }
    public var suffix: String { self == .lesson ? "audio" : rawValue }
    public var maximumBytes: Int64 { self == .transcript ? Int64(PodcastAPI.maximumTranscriptBytes) : 512 * 1024 * 1024 }
    public func validate(response: HTTPURLResponse, fileSize: Int64) throws {
        guard fileSize > 0, fileSize <= maximumBytes else {
            throw PodcastHTTPError(status: 0, message: "The downloaded podcast file is empty or too large.")
        }
        // URLSession transparently decodes Content-Encoding. Its response length can still
        // name the compressed wire bytes, while the staged file contains decoded JSON/audio.
        let encoding = response.value(forHTTPHeaderField: "Content-Encoding")?.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let encoded = encoding != nil && encoding != "" && encoding != "identity"
        guard encoded || response.expectedContentLength < 0 || response.expectedContentLength == fileSize else {
            throw PodcastHTTPError(status: 0, message: "The podcast download is incomplete.")
        }
        if self != .transcript, response.mimeType?.lowercased() != "audio/mpeg" {
            throw PodcastHTTPError(status: 0, message: "The server did not return an MP3 recording.")
        }
    }
}

/// Distinct task keys allow a lesson and its original recording to download independently.
/// Legacy lesson descriptions remain readable after updating or a background-session relaunch.
public nonisolated struct PodcastDownloadReference: Equatable, Sendable {
    public let account: String
    public let id: String
    public var part: PodcastDownloadPart = .lesson
    public var attempt = 0
    public var key: String { account + "|" + id + (part.isTranscript ? "|transcript" : "") }
    public var description: String {
        if part == .lesson { return account + "|" + id + (attempt > 0 ? "|\(attempt)" : "") }
        return account + "|" + id + "|" + part.rawValue + "|\(attempt)"
    }
    public init(account: String, id: String, part: PodcastDownloadPart = .lesson, attempt: Int = 0) {
        self.account = account; self.id = id; self.part = part; self.attempt = attempt
    }
    public init?(_ description: String?) {
        let fields = (description ?? "").split(separator: "|", omittingEmptySubsequences: false).map(String.init)
        guard (2...4).contains(fields.count), PodcastRules.validID(fields[0]), PodcastRules.validID(fields[1]) else { return nil }
        account = fields[0]; id = fields[1]
        if fields.count == 3 {
            guard let retry = Int(fields[2]), (1...2).contains(retry) else { return nil }
            attempt = retry
        } else if fields.count == 4 {
            guard let kind = PodcastDownloadPart(rawValue: fields[2]), kind != .lesson,
                  let retry = Int(fields[3]), (0...2).contains(retry) else { return nil }
            part = kind; attempt = retry
        }
    }
}
