// Copyright © 2026 Manhhao.
// SPDX-License-Identifier: GPL-3.0-or-later

import Foundation
import CryptoKit

/// Manifest describing a book's payload.zip.
public nonisolated struct BookSyncManifest<Format: Codable & Equatable & Sendable>: Codable, Equatable, Sendable {
    public let sha256: String
    public let sizeBytes: Int64
    public let originalName: String
    public let format: Format
    public let contentSha256: String?

    public init(
        sha256: String,
        sizeBytes: Int64,
        originalName: String,
        format: Format,
        contentSha256: String? = nil
    ) {
        self.sha256 = sha256
        self.sizeBytes = sizeBytes
        self.originalName = originalName
        self.format = format
        self.contentSha256 = contentSha256
    }
}

public nonisolated struct HttpSyncPayloadKeys: Sendable {
    public let zip: String
    public let manifest: String
    public var split: Bool { manifest.hasSuffix(".parts.v1") }

    public init(syncId: String, manga: Bool, split: Bool = false) {
        let stem = "books/\(syncId)/" + (manga ? "payload" : "epub")
        manifest = stem + (split ? ".parts.v1" : ".manifest")
        // Split archives use the manifest key as a distinct download cache identity.
        zip = split ? manifest : stem + ".zip"
    }
}

/// Only for archives too large for one assembled KV value. Existing clients ignore
/// the versioned manifest leaf. v1 fixes the part size and derives every part key
/// from the verified ZIP identity, so no list of arbitrary URLs is ever followed.
public nonisolated struct HttpSyncBookParts: Sendable {
    public static let partSize = 32 * 1024 * 1024
    public let threshold: Int64
    public let partBytes: Int

    public init(threshold: Int64 = 900 * 1024 * 1024, partBytes: Int = Self.partSize) {
        precondition(threshold >= 0 && partBytes > 0 && partBytes <= Self.partSize)
        self.threshold = threshold
        self.partBytes = partBytes
    }

    public static func prefix(_ id: String, digest: String) -> String {
        "book-parts/v1/\(id)/\(digest.dropFirst("sha256:".count))/"
    }

    /// Publish the manifest only after every part has been accepted. Retrying
    /// the same archive reuses parts with a matching server SHA-256 and length.
    @concurrent func upload(_ zip: URL, id: String, digest: String, size: Int64,
                            transport: any HttpSyncKvTransport) async throws {
        let prefix = Self.prefix(id, digest: digest)
        var stored: [String: HttpSyncKvKeyMeta] = [:]
        try await transport.listAll(prefix: prefix, since: nil) { stored[$0.key] = $0 }
        let input = try FileHandle(forReadingFrom: zip)
        defer { try? input.close() }
        var offset: Int64 = 0
        while offset < size {
            try Task.checkCancellation()
            let key = prefix + "\(offset / Int64(partBytes)).part"
            let count = Int(min(Int64(partBytes), size - offset))
            guard let data = try autoreleasepool(invoking: { try input.read(upToCount: count) }), data.count == count else {
                throw HttpSyncError("The book archive changed while uploading.")
            }
            let hash = "sha256:" + SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
            if stored[key]?.etag != hash || stored[key]?.size != count {
                let receipt = try await transport.put(key: key, contentType: "application/octet-stream", body: data)
                guard receipt.key == key, receipt.size == count, receipt.etag == hash else {
                    throw HttpSyncError("Book Sync could not verify a large book part.")
                }
            }
            offset += Int64(count)
        }
    }

    /// Keep memory bounded. Each part has its own background request checkpoint.
    /// The shared codec verifies the entire ZIP before it unpacks anything.
    @concurrent func download(_ zip: URL, id: String, digest: String, size: Int64,
                              transport: any HttpSyncKvTransport) async throws {
        let prefix = Self.prefix(id, digest: digest)
        let fm = FileManager.default
        let partial = zip.appendingPathExtension("assembling")
        // An interrupted download continues after the last whole part it appended. This folder
        // belongs to one archive, and the caller deletes it when the finished ZIP does not match.
        if !fm.fileExists(atPath: partial.path) { try Data().write(to: partial) }
        let output = try FileHandle(forWritingTo: partial)
        defer { try? output.close() }
        let kept = Int64(try output.seekToEnd())
        var offset = kept == size ? kept : min(kept, size) / Int64(partBytes) * Int64(partBytes)
        try output.truncate(atOffset: UInt64(offset))
        while offset < size {
            try Task.checkCancellation()
            let name = "\(offset / Int64(partBytes)).part"
            let file = zip.deletingLastPathComponent().appendingPathComponent(name)
            let count = Int(min(Int64(partBytes), size - offset))
            guard try await transport.downloadBookPart(key: prefix + name, targetURL: file, expectedBytes: count) != nil else {
                throw HttpSyncError("A large book part is missing. Try syncing again from the original device.")
            }
            defer { try? fm.removeItem(at: file) }
            guard try file.resourceValues(forKeys: [.fileSizeKey]).fileSize == count else {
                throw HttpSyncError("A large book part has an unexpected size.")
            }
            let input = try FileHandle(forReadingFrom: file)
            defer { try? input.close() }
            var remaining = count
            while remaining > 0 {
                try Task.checkCancellation()
                guard let data = try autoreleasepool(invoking: { try input.read(upToCount: min(remaining, 1024 * 1024)) }), !data.isEmpty else {
                    throw HttpSyncError("A large book part ended early.")
                }
                try output.write(contentsOf: data)
                remaining -= data.count
            }
            offset += Int64(count)
        }
        try Task.checkCancellation()
        try output.close()
        try fm.moveItem(at: partial, to: zip)
    }
}

/// Wire operations for immutable ZIP payloads. The app owns ZIP creation, extraction,
/// content hashing and installation. It supplies a dedicated, leased cache directory.
public nonisolated struct BookSyncArchive<Format: Codable & Equatable & Sendable>: Sendable {
    public let parts: HttpSyncBookParts
    public init(parts: HttpSyncBookParts = .init()) { self.parts = parts }

    /// Send bytes first. Only publish a split archive after all part receipts match,
    /// and only if no peer published a different edition during the transfer.
    public func upload(_ zipURL: URL, syncId: String, standard: HttpSyncPayloadKeys, split: HttpSyncPayloadKeys,
                       existing: BookSyncManifest<Format>?, manifest: BookSyncManifest<Format>,
                       transport: any HttpSyncKvTransport) async throws {
        // A standard PUT would replace the bytes beneath an existing manifest. Fail before
        // the first write if this caller cannot publish the corresponding manifest.
        try requireVerifiedContentSha(manifest)
        let size = manifest.sizeBytes, sha = manifest.sha256
        let large = size > parts.threshold
        let keys = large ? split : standard
        if large {
            try await parts.upload(zipURL, id: syncId, digest: sha, size: size, transport: transport)
            // A transfer can run for minutes. A peer could have published a
            // different edition while these immutable parts were in flight.
            guard try await fetchManifest(transport: transport, keys: standard) == nil,
                  try await fetchManifest(transport: transport, keys: split) == existing else {
                throw HttpSyncError("This book changed on another device. Sync again before uploading.")
            }
        } else {
            _ = try await transport.putFile(key: keys.zip, contentType: "application/zip", fileURL: zipURL)
        }
        try Task.checkCancellation()
        try await publishVerifiedContentSha(transport: transport, keys: keys, manifest: manifest)
    }

    @concurrent public func downloadVerified(transport: any HttpSyncKvTransport, syncId: String,
                                             keys: HttpSyncPayloadKeys, manifest: BookSyncManifest<Format>,
                                             directory: URL) async throws -> URL {
        guard manifest.sizeBytes >= 0 else { throw HttpSyncError("Invalid book archive size.") }
        let fileManager = FileManager.default
        let zipURL = directory.appendingPathComponent("payload.zip")
        // A completed background transfer may have outlived its importing process. Verify its
        // manifest before reuse; a new manifest gets a distinct checkpoint directory.
        let cachedSize = (try? zipURL.resourceValues(forKeys: [.fileSizeKey]))?.fileSize ?? -1
        if Int64(cachedSize) == manifest.sizeBytes, (try? Self.sha256OfFile(zipURL)) == manifest.sha256 {
            try Task.checkCancellation()
            return zipURL
        }
        try Task.checkCancellation()
        if fileManager.fileExists(atPath: zipURL.path) {
            try? fileManager.removeItem(at: zipURL)
            try? fileManager.removeItem(at: zipURL.appendingPathExtension("response"))
        }
        if keys.split {
            guard manifest.sizeBytes > parts.threshold, manifest.sizeBytes <= Int64.max / 3 else {
                throw HttpSyncError("Large book manifest has an invalid size.")
            }
            try await parts.download(zipURL, id: syncId, digest: manifest.sha256, size: manifest.sizeBytes, transport: transport)
        } else if try await transport.downloadToFile(key: keys.zip, targetURL: zipURL) == nil {
            throw HttpSyncError("Payload zip missing for \(syncId) (manifest existed).")
        }
        try Task.checkCancellation()
        let actualSha = try Self.sha256OfFile(zipURL)
        let size = (try zipURL.resourceValues(forKeys: [.fileSizeKey])).fileSize ?? 0
        if actualSha != manifest.sha256 || Int64(size) != manifest.sizeBytes {
            try? fileManager.removeItem(at: zipURL)
            try? fileManager.removeItem(at: zipURL.appendingPathExtension("response"))
            throw HttpSyncError("Payload zip for \(syncId) failed sha256 check (expected \(manifest.sha256), got \(actualSha)).")
        }
        try Task.checkCancellation()
        return zipURL
    }

    /// Republishes `verified` only while the server still serves byte-for-byte the manifest the
    /// archive was checked against (`verifiedAgainst`, its raw body). Another device may have
    /// published a new archive during this download; overwriting its manifest with the old sha256
    /// and size would break the book for every device until that publisher syncs again. The raw
    /// bytes are compared rather than decoded fields so a rewrite this client cannot represent (an
    /// unknown field, a different note) is never clobbered either. The KV API has no conditional
    /// PUT, so this re-fetch is the narrowest window available. A failed repair just repeats on the
    /// next sync; cancellation still propagates.
    public func repairManifest(
        transport: HttpSyncKvTransport,
        keys: HttpSyncPayloadKeys,
        verifiedAgainst: Data,
        verified: BookSyncManifest<Format>
    ) async throws {
        do {
            guard let current = try await transport.get(key: keys.manifest), current.body == verifiedAgainst else { return }
            try await publishVerifiedContentSha(transport: transport, keys: keys, manifest: verified)
        } catch is CancellationError {
            throw CancellationError()
        } catch {
            // The archive is verified and unpacked; only the server-side note is stale.
        }
    }

    /// Fetches just the remote manifest (no payload). `nil` if the server has none. Throws on
    /// network errors or malformed JSON.
    public func fetchManifest(
        transport: HttpSyncKvTransport,
        keys: HttpSyncPayloadKeys
    ) async throws -> BookSyncManifest<Format>? {
        guard let fetched = try await transport.get(key: keys.manifest) else { return nil }
        return try Self.decodeManifest(fetched, keys: keys)
    }

    public static func decodeManifest(_ fetched: HttpSyncKvFetched, keys: HttpSyncPayloadKeys) throws -> BookSyncManifest<Format> {
        do {
            return try JSONDecoder().decode(BookSyncManifest<Format>.self, from: fetched.body)
        } catch {
            throw HttpSyncError("Manifest at \(keys.manifest): malformed JSON.")
        }
    }

    /// Publish a content hash only after it was computed from the verified remote ZIP.
    public func publishVerifiedContentSha(
        transport: HttpSyncKvTransport,
        keys: HttpSyncPayloadKeys,
        manifest: BookSyncManifest<Format>
    ) async throws {
        try requireVerifiedContentSha(manifest)
        _ = try await transport.put(
            key: keys.manifest,
            contentType: "application/json; charset=utf-8",
            body: try JSONEncoder().encode(manifest)
        )
    }

    private func requireVerifiedContentSha(_ manifest: BookSyncManifest<Format>) throws {
        guard manifest.contentSha256 != nil else {
            throw HttpSyncError("Cannot publish an unverified payload content hash.")
        }
    }

    public static func sha256OfFile(_ url: URL) throws -> String {
        let handle = try FileHandle(forReadingFrom: url)
        defer { try? handle.close() }
        var hasher = SHA256()
        try hash(handle, into: &hasher)
        let digest = hasher.finalize()
        return "sha256:" + digest.map { String(format: "%02x", $0) }.joined()
    }

    /// Each read returns an autoreleased buffer. Without a pool per read they all stay in memory
    /// until the file ends, and a book of a gigabyte or more gets the app killed.
    private static func hash(_ handle: FileHandle, into hasher: inout SHA256) throws {
        while try autoreleasepool(invoking: {
            try Task.checkCancellation()
            guard let chunk = try handle.read(upToCount: 1024 * 1024), !chunk.isEmpty else { return false }
            hasher.update(data: chunk)
            return true
        }) {}
    }

}
