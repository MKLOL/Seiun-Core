// Copyright © 2026 Manhhao.
// SPDX-License-Identifier: GPL-3.0-or-later

import Foundation
import CryptoKit

/// The statistics wire protocol and exchange checks. Row models, persistence, scheduling
/// and notifications remain in the app. The transport is shared with every Book Sync lane.
public nonisolated enum BookSyncStatistics {
    public static let prefix = "sync/maps/stats/"
    public static let usagePrefix = "sync/maps/usage/"
    public static let usageSuffix = ".ndjson.gz"
    public static let rowsLimit = 4 * 1024 * 1024
    public static let settingsLimit = 65_536
    public static let usageLimit = 16 * 1024 * 1024

    public static func legacyKey(_ id: String, manga: Bool) -> String {
        "books/\(id)/" + (manga ? "manga_statistics" : "statistics")
    }

    public static func shardKey(device: String, month: String) -> String {
        prefix + device + "/" + month + ".json"
    }

    public static func usageKey(device: String, period: String) -> String {
        usagePrefix + device + "/" + period + usageSuffix
    }

    public static func validID(_ id: String) -> Bool {
        !id.isEmpty && id.utf8.count <= 64 && id.contains { $0 != "." } && id.utf8.allSatisfy {
            (65...90).contains($0) || (97...122).contains($0) || (48...57).contains($0) || [45, 46, 95].contains($0)
        }
    }
    public static func parse(_ key: String) -> (device: String, month: String)? {
        guard key.hasPrefix(prefix) else { return nil }
        let parts = key.dropFirst(prefix.count).split(separator: "/", omittingEmptySubsequences: false).map(String.init)
        guard parts.count == 2, validID(parts[0]) else { return nil }
        if parts[1] == "settings.json" { return (parts[0], "settings") }
        guard parts[1].hasSuffix(".json") else { return nil }
        let month = String(parts[1].dropLast(5))
        // This fixed wire grammar needs no calendar or ICU formatter. It is evaluated for
        // every device-month key before the five-second poll's unchanged-listing skip.
        let bytes = Array(month.utf8)
        guard bytes.count == 7, bytes[4] == 45,
              [0, 1, 2, 3, 5, 6].allSatisfy({ (48...57).contains(bytes[$0]) }),
              bytes[0...3].contains(where: { $0 != 48 }),
              (1...12).contains(Int(bytes[5] - 48) * 10 + Int(bytes[6] - 48)) else { return nil }
        return (parts[0], month)
    }
    public static func listed(_ meta: HttpSyncKvKeyMeta) -> String { "\(meta.etag ?? "")|\(meta.size ?? -1)|\(meta.lastModified)" }
    /// The statistics keys as listed, so an unchanged server is recognized without reading anything.
    public static func statisticsListing(_ listing: [String: HttpSyncKvKeyMeta]) -> [String: String] {
        listing.filter { key, _ in parse(key) != nil || (key.hasPrefix("books/") && (key.hasSuffix("/statistics") || key.hasSuffix("/manga_statistics"))) }
            .mapValues(listed)
    }

    private static func shardLimit(_ key: String) throws -> Int {
        guard let parsed = parse(key) else { throw HttpSyncError("Invalid statistics key") }
        return parsed.month == "settings" ? settingsLimit : rowsLimit
    }

    public static func fetchShard(_ key: String, transport: any HttpSyncKvTransport) async throws -> HttpSyncKvFetched {
        let limit = try shardLimit(key)
        guard let fetched = try await transport.getBounded(key: key, maxBytes: limit) else {
            throw HttpSyncError("Statistics disappeared", skip: true)
        }
        return fetched
    }

    public static func publish(_ key: String, body: Data, transport: any HttpSyncKvTransport) async throws -> HttpSyncKvWriteResponse {
        // Two readable histories can merge into a document that peers cannot fetch.
        let limit = key.hasPrefix(prefix) ? try shardLimit(key) : rowsLimit
        guard body.count <= limit else { throw HttpSyncError("Statistics exceed the size limit", oversizedStatisticsWrite: true) }
        return try await transport.put(key: key, contentType: "application/json; charset=utf-8", body: body)
    }

    /// Do not overwrite an unread month, including one with a failed or missing ETag.
    public static func canPublish(_ key: String, listing: [String: HttpSyncKvKeyMeta],
                                  readThisPass: Set<String>, applied: [String: String]) -> Bool {
        listing[key] == nil || readThisPass.contains(key) || (applied[key] != nil && applied[key] == listing[key]?.etag)
    }

    public static func fetchUsage(_ key: String, transport: any HttpSyncKvTransport) async throws -> HttpSyncKvFetched {
        guard let fetched = try await transport.getBounded(key: key, maxBytes: usageLimit) else {
            throw HttpSyncError("Usage log disappeared", skip: true)
        }
        return fetched
    }

    public static func publishUsage(_ key: String, body: Data, condition: HttpSyncKvWriteCondition, transport: any HttpSyncKvTransport) async throws -> HttpSyncKvWriteResponse {
        guard body.count <= usageLimit else { throw HttpSyncError("Usage log exceeds the size limit") }
        return try await transport.put(key: key, contentType: "application/gzip", body: body, condition: condition)
    }

    public struct Stamp: Codable, Sendable {
        var localHash: String
        var remoteSize: Int
        var remoteStamp: String
        var remoteETag: String? = nil
        var pendingUpload: Bool? = nil
    }
    /// Nil when the rows or the server's copy changed since the last exchange. Otherwise there is
    /// nothing to fetch, and this is whether an upload still waits.
    public static func pendingUpload(key: String, hasRows: Bool, localHash: String, old: Stamp?, listing: [String: HttpSyncKvKeyMeta]?, uploadLocal: Bool) -> Bool? {
        guard let listing else {
            if let old { return old.localHash == localHash ? old.pendingUpload == true : nil }
            return hasRows ? nil : false
        }
        // Absence is only a snapshot. A peer may have written this key after the listing;
        // fetch again before a nonempty upload so we merge rather than erase its first day.
        guard let meta = listing[key] else { return hasRows ? nil : false }
        guard let old, old.localHash == localHash, old.remoteSize == meta.size, old.remoteStamp == meta.lastModified,
              let etag = meta.etag, !etag.isEmpty, old.remoteETag == etag, old.pendingUpload != true || !uploadLocal else { return nil }
        return old.pendingUpload == true
    }

    public static func hash(_ data: Data) -> String { SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined() }
    @MainActor private static func checkCurrent(_ stillCurrent: @MainActor () -> Bool) throws {
        try Task.checkCancellation()
        guard stillCurrent() else { throw CancellationError() }
    }

    /// Reload local rows after GET to include reader activity that occurred during the request.
    /// Recheck account identity after every suspension before changing stores or saving stamps.
    @MainActor public static func exchangeRows<T: Equatable>(
        stillExists: () -> Bool, loadState: () -> [String: Stamp], saveState: ([String: Stamp]) throws -> Void,
        key: String, transport: any HttpSyncKvTransport,
        listing: [String: HttpSyncKvKeyMeta]?, uploadLocal: Bool, stillCurrent: @MainActor () -> Bool, load: () throws -> [T], save: ([T]) throws -> Void,
        merge: ([T]) -> [T], mergeConflicts: ([T], [T], Data?) -> [T], encode: ([T]) throws -> Data, decode: (Data) throws -> [T]) async throws -> Bool {
        try checkCurrent(stillCurrent)
        let local = try load()
        let body = try encode(local)
        let localHash = Self.hash(body)
        var state = loadState()
        if let pending = Self.pendingUpload(key: key, hasRows: !local.isEmpty, localHash: localHash, old: state[key], listing: listing, uploadLocal: uploadLocal) { return pending }
        if let meta = listing?[key], (meta.size ?? 0) > rowsLimit { throw HttpSyncError("Statistics exceed the size limit") }
        let fetched = try await transport.getBounded(key: key, maxBytes: rowsLimit)
        try checkCurrent(stillCurrent)
        if let fetched, fetched.body.count > rowsLimit { throw HttpSyncError("Statistics exceed the size limit") }
        let remote = try fetched.map { merge(try decode($0.body)) } ?? []
        // The reader can save while GET is in flight. Re-read before merging.
        guard stillExists() else { return true }
        let latest = try load()
        let merged = mergeConflicts(latest, remote, fetched?.body)
        if merged != latest { try save(merged) }
        if merged.isEmpty && fetched == nil { return true }
        let mergedBody = try encode(merged)
        let size: Int
        let stamp: String
        let etag: String?
        if merged != remote && uploadLocal {
            let written = try await publish(key, body: mergedBody, transport: transport)
            try checkCurrent(stillCurrent)
            size = mergedBody.count; stamp = written.lastModified; etag = written.etag
        } else {
            size = fetched?.body.count ?? 0; stamp = fetched?.lastModified ?? ""; etag = fetched?.etag ?? ""
        }
        guard stillExists() else { return true }
        state[key] = Stamp(localHash: Self.hash(mergedBody), remoteSize: size, remoteStamp: stamp, remoteETag: etag, pendingUpload: !uploadLocal && merged != remote)
        try saveState(state)
        return true
    }
}
