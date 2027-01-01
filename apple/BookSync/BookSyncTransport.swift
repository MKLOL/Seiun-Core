// Copyright © 2026 Manhhao.
// SPDX-License-Identifier: GPL-3.0-or-later

import Foundation
import CryptoKit

/// Sendable snapshot of the bits a transport needs, so the reconciler/manager can build a
/// `HttpSyncKvClient` without touching the `@MainActor` store off the main thread.
public nonisolated struct HttpSyncConfig: Sendable, Equatable {
    public let baseURL: String
    public let token: String
    /// Distinguishes an old A operation from a new A after switching A → B → A.
    public let generation: UInt64
    public init(baseURL: String, token: String, generation: UInt64 = 0) {
        self.baseURL = baseURL; self.token = token; self.generation = generation
    }
    public var isConfigured: Bool { !baseURL.isEmpty && !token.isEmpty && Self.isSecureBaseURL(baseURL) }
    public static let hostedBaseURL = "https://seiun.moe/api/book_sync"
    public static let legacyHostedBaseURL = "https://dragos.games/api/book_sync"

    /// Keep the pre-domain-change namespace for stored catalogues, pending mutations and media.
    /// Never build network requests from this key. Other servers retain their own namespaces.
    public var storageBaseURL: String {
        Self.normalizeBaseURL(baseURL) == Self.hostedBaseURL ? Self.legacyHostedBaseURL : baseURL
    }

    /// Names the library in files on this device without storing its token.
    public var account: String { SHA256.hash(data: Data((storageBaseURL + "\n" + token).utf8)).map { String(format: "%02x", $0) }.joined() }

    public static func normalizeBaseURL(_ raw: String) -> String {
        var s = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        while s.hasSuffix("/") { s.removeLast() }
        return s
    }

    /// Permit explicit self-hosted LAN endpoints; public endpoints still require TLS.
    public static func isSecureBaseURL(_ raw: String) -> Bool {
        let normalized = normalizeBaseURL(raw)
        guard let components = URLComponents(string: normalized),
              components.user == nil, components.password == nil,
              components.query == nil, components.fragment == nil,
              let scheme = components.scheme?.lowercased(),
              let host = components.host?.lowercased(),
              !host.isEmpty else { return false }
        if scheme == "https" { return true }
        if scheme == "http" {
            return isLocalHost(host)
        }
        return false
    }

    public static func isLocalHost(_ raw: String) -> Bool {
        let host = raw.lowercased().trimmingCharacters(in: CharacterSet(charactersIn: "[]"))
        if host == "localhost" || host == "::1" || host.hasSuffix(".local") { return true }
        if host.contains(":"), host.hasPrefix("fc") || host.hasPrefix("fd") || host.hasPrefix("fe80:") { return true }
        let parts = host.split(separator: ".", omittingEmptySubsequences: false)
        guard parts.count == 4 else { return false }
        let octets = parts.compactMap { Int($0) }
        guard octets.count == 4, octets.allSatisfy({ (0...255).contains($0) }) else { return false }
        return octets[0] == 10 || octets[0] == 127 ||
            (octets[0] == 192 && octets[1] == 168) ||
            (octets[0] == 172 && (16...31).contains(octets[1])) ||
            (octets[0] == 169 && octets[1] == 254)
    }
}

// MARK: - KV server wire records (content-blind store)

/// Metadata for one key, as returned by the list endpoint and write responses.
public nonisolated struct HttpSyncKvKeyMeta: Codable, Equatable, Sendable {
    public let key: String
    public let lastModified: String
    public var etag: String?
    public var size: Int?
    public var contentType: String?

    enum CodingKeys: String, CodingKey { case key, lastModified, etag, size, contentType }

    /// Memberwise init so the transport can synthesize a write response from the multipart-complete
    /// reply (which has a different JSON shape than this struct).
    public init(key: String, lastModified: String, etag: String? = nil, size: Int? = nil, contentType: String? = nil) {
        self.key = key
        self.lastModified = lastModified
        self.etag = etag
        self.size = size
        self.contentType = contentType
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        key = try c.decode(String.self, forKey: .key)
        lastModified = try c.decodeIfPresent(String.self, forKey: .lastModified) ?? ""
        etag = try c.decodeIfPresent(String.self, forKey: .etag)
        size = try c.decodeIfPresent(Int.self, forKey: .size)
        contentType = try c.decodeIfPresent(String.self, forKey: .contentType)
    }
}

/// Response of `GET /v1/kv?prefix=&since=&cursor=&limit=`.
public nonisolated struct HttpSyncKvList: Codable, Equatable, Sendable {
    /// Present on the first page of a quota-limited movie's asset listing.
    /// The catalogue entry lives outside that prefix. A zero-byte entry still occupies a file.
    public struct Storage: Codable, Equatable, Sendable {
        public let usedBytes, limitBytes, usedFiles, limitFiles: Int
        public let entryBytes: Int?
    }

    public var keys: [HttpSyncKvKeyMeta]
    public var truncated: Bool?
    public var nextCursor: String?
    public var storage: Storage?

    enum CodingKeys: String, CodingKey { case keys, truncated, nextCursor, storage }

    public init(keys: [HttpSyncKvKeyMeta], truncated: Bool? = false, nextCursor: String? = nil, storage: Storage? = nil) {
        self.keys = keys
        self.truncated = truncated
        self.nextCursor = nextCursor
        self.storage = storage
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        // A missing inventory or continuation flag cannot establish remote absence.
        keys = try c.decode([HttpSyncKvKeyMeta].self, forKey: .keys)
        truncated = try c.decode(Bool.self, forKey: .truncated)
        nextCursor = try c.decodeIfPresent(String.self, forKey: .nextCursor)
        if c.contains(.storage) {
            let value = try c.decode(Storage.self, forKey: .storage)
            guard value.usedBytes >= 0, value.limitBytes >= 0, value.usedFiles >= 0, value.limitFiles >= 0,
                  value.entryBytes.map({ value.usedFiles > 0 && (0...value.usedBytes).contains($0) }) ?? true else {
                throw HttpSyncError("Invalid Book Sync storage information.")
            }
            storage = value
        }
        // KV resumes after the final key. A different cursor silently skips part of
        // the inventory. Check at the wire boundary, before any lane saves state.
        guard truncated == true ? (nextCursor != nil && nextCursor == keys.last?.key) : nextCursor == nil else {
            throw HttpSyncError("Invalid Book Sync listing cursor.")
        }
        guard keys.allSatisfy({ !$0.key.isEmpty && $0.etag?.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty == false }) else {
            throw HttpSyncError("Incomplete Book Sync listing metadata.")
        }
    }

    /// Use one empty set per listing. Keys must be unique even on the final page. Tag
    /// keys and cursors separately because a valid cursor can equal the last key returned.
    public func nextCursor(checking seen: inout Set<String>) throws -> String? {
        for meta in keys {
            guard seen.insert("key:" + meta.key).inserted else {
                throw HttpSyncError("The server returned a duplicate key in its metadata list.")
            }
        }
        guard truncated == true else { return nil }
        guard let nextCursor, !nextCursor.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
              seen.insert("cursor:" + nextCursor).inserted else {
            throw HttpSyncError("The server truncated its metadata list without a new cursor.")
        }
        return nextCursor
    }
}

/// Response of a `PUT /v1/kv/{key}` (or multipart complete).
public typealias HttpSyncKvWriteResponse = HttpSyncKvKeyMeta

// MARK: - Fetched body + headers

/// Body + server headers from a successful `GET /v1/kv/{key}`.
public nonisolated struct HttpSyncKvFetched: Sendable {
    public let body: Data
    public let contentType: String
    /// Server-provided `Last-Modified` (RFC 3339 UTC). Empty if the server omitted it.
    public let lastModified: String
    /// Server-provided `ETag` (`sha256:<hex>`). Empty if the server omitted it.
    public let etag: String
    public init(body: Data, contentType: String, lastModified: String, etag: String) {
        self.body = body
        self.contentType = contentType
        self.lastModified = lastModified
        self.etag = etag
    }
}

/// Headers from a successful `GET /v1/kv/{key}` streamed directly to disk.
public nonisolated struct HttpSyncKvFileFetched: Codable, Sendable {
    public let contentType: String
    public let lastModified: String
    public let etag: String
    public init(contentType: String, lastModified: String, etag: String) {
        self.contentType = contentType
        self.lastModified = lastModified
        self.etag = etag
    }
}

/// All sync transport failures funnel through this so callers can `try?`/`catch` one type.
public nonisolated struct HttpSyncError: LocalizedError, Sendable {
    public let message: String
    /// When true, the reconciler advances its cursor PAST this item instead of retrying it on every
    /// sync (e.g. the device can't fit this book). Prevents the "re-download the same GB payload
    /// forever" loop on a storage-starved device.
    public let skip: Bool
    public let statusCode: Int?
    public var errorDescription: String? { message }
    /// A rejected local statistics document cannot block syncing unrelated books.
    public let oversizedStatisticsWrite: Bool
    public init(_ message: String, skip: Bool = false, statusCode: Int? = nil, oversizedStatisticsWrite: Bool = false) {
        self.message = message
        self.skip = skip
        self.statusCode = statusCode
        self.oversizedStatisticsWrite = oversizedStatisticsWrite
    }
}

public nonisolated struct HttpSyncTransferSample: Sendable, Equatable {
    public let key: String
    public let uploading: Bool
    public let completed: Int64
    public let total: Int64
    public init(key: String, uploading: Bool, completed: Int64, total: Int64) {
        self.key = key
        self.uploading = uploading
        self.completed = completed
        self.total = total
    }
}

// MARK: - Transport protocol

/// Create an absent key or replace exactly the version merged locally.
public nonisolated struct HttpSyncKvWriteCondition: Equatable, Sendable {
    public let etag: String?
    public static let absent = Self(etag: nil)

    public static func matching(_ etag: String) throws -> Self {
        // GET normally returns the bare digest. Accept a single pair of HTTP quotes too.
        let tag = etag.hasPrefix("\"") && etag.hasSuffix("\"") ? etag.dropFirst().dropLast() : etag[...]
        let prefix = "sha256:"
        let digest = tag.dropFirst(prefix.count).utf8
        guard tag.hasPrefix(prefix), digest.count == 64,
              digest.allSatisfy({ (48...57).contains($0) || (97...102).contains($0) }) else {
            throw HttpSyncError("Missing or invalid Book Sync ETag.")
        }
        return Self(etag: String(tag))
    }
}

/// The blob-store operations the sync code needs. The archive, statistics and other lanes share this
/// protocol so callers can track writes or substitute in-memory storage.
public nonisolated protocol HttpSyncKvTransport: Sendable {
    /// Upsert opaque `body` at `key` with the given `contentType`. Returns the server's stamp.
    func put(key: String, contentType: String, body: Data) async throws -> HttpSyncKvWriteResponse

    /// Throws HTTP 412 if the supplied version no longer matches.
    func put(key: String, contentType: String, body: Data, condition: HttpSyncKvWriteCondition) async throws -> HttpSyncKvWriteResponse

    /// Uploads a file from disk; uses multipart automatically when the file exceeds the
    /// multipart threshold so each request stays below the server's per-PUT body cap.
    func putFile(key: String, contentType: String, fileURL: URL) async throws -> HttpSyncKvWriteResponse

    /// Returns `nil` on `404` (key not present). All other non-2xx responses throw.
    func get(key: String) async throws -> HttpSyncKvFetched?

    /// Fetch a small sidecar with a limit enforced while bytes arrive, before allocation.
    func getBounded(key: String, maxBytes: Int) async throws -> HttpSyncKvFetched?

    /// Downloads `key` into `targetURL` without holding the whole body in memory. `nil` on 404.
    func downloadToFile(key: String, targetURL: URL) async throws -> HttpSyncKvFileFetched?

    /// An immutable part may have finished in the background before the importer restarted.
    /// The assembled archive must still be checked against the manifest.
    func downloadBookPart(key: String, targetURL: URL, expectedBytes: Int) async throws -> HttpSyncKvFileFetched?

    /// Lists key metadata for one page (no values). Callers auto-paginate via `nextCursor`.
    func list(prefix: String?, since: String?, cursor: String?, limit: Int?) async throws -> HttpSyncKvList

    /// `204` and `404` both succeed silently — the post-condition is "this key is gone."
    func delete(key: String) async throws

    /// Remove only the revision the user reviewed. A missing or changed key is a conflict.
    func delete(key: String, ifMatch etag: String) async throws
}

public nonisolated extension HttpSyncKvTransport {
    func delete(key: String, ifMatch etag: String) async throws {
        throw HttpSyncError("This transport does not support conditional deletion.")
    }

    /// Transports without conditional writes cannot safely publish merged histories.
    func put(key: String, contentType: String, body: Data, condition: HttpSyncKvWriteCondition) async throws -> HttpSyncKvWriteResponse {
        throw HttpSyncError("This transport does not support conditional writes.")
    }

    /// In-memory test transports can use the ordinary GET; network transports override this.
    func getBounded(key: String, maxBytes: Int) async throws -> HttpSyncKvFetched? {
        let fetched = try await get(key: key)
        if let fetched, fetched.body.count > maxBytes { throw HttpSyncError("Sync response exceeds the size limit.") }
        return fetched
    }

    /// Without an authenticated checkpoint, always fetch the part.
    func downloadBookPart(key: String, targetURL: URL, expectedBytes: Int) async throws -> HttpSyncKvFileFetched? {
        try await downloadToFile(key: key, targetURL: targetURL)
    }

    /// Validate the entire listing before callers can apply or acknowledge any of its keys.
    @discardableResult func listAll(
        prefix: String?,
        since: String?,
        limit: Int? = nil,
        handle: (HttpSyncKvKeyMeta) -> Void
    ) async throws -> HttpSyncKvList.Storage? {
        var cursor: String?
        var storage: HttpSyncKvList.Storage?
        var seen = Set<String>()
        var keys: [HttpSyncKvKeyMeta] = []
        repeat {
            try Task.checkCancellation()
            let page = try await list(prefix: prefix, since: since, cursor: cursor, limit: limit)
            if cursor == nil { storage = page.storage }
            cursor = try page.nextCursor(checking: &seen)
            keys.append(contentsOf: page.keys)
        } while cursor != nil
        try Task.checkCancellation()
        for meta in keys { handle(meta) }
        return storage
    }
}


/// Limit presentation work to ten updates a second, keeping starts, retries and completion.
/// This runs before enqueuing UI tasks, so fast transports cannot flood the main actor.
public nonisolated final class HttpSyncProgressThrottle: @unchecked Sendable {
    public init() {}
    private let lock = NSLock()
    private var previous: HttpSyncTransferSample?
    private var publishedAt: TimeInterval = 0
    public func shouldPublish(_ sample: HttpSyncTransferSample, now: TimeInterval = ProcessInfo.processInfo.systemUptime) -> Bool {
        lock.lock(); defer { lock.unlock() }
        let changedTransfer = previous?.key != sample.key || previous?.uploading != sample.uploading
        let retry = sample.completed < (previous?.completed ?? 0)
        let finished = sample.total > 0 && sample.completed >= sample.total
        guard changedTransfer || retry || sample != previous && (finished || now - publishedAt >= 0.1) else { return false }
        previous = sample; publishedAt = now
        return true
    }
}
