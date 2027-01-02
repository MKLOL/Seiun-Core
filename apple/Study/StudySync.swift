// SPDX-License-Identifier: GPL-3.0-or-later
#if SEIUN_MAC_BUILD || (DEBUG && SEIUN_PRIVATE_STUDY)
import Foundation
import CryptoKit

/// Native Book Sync protocol for the shared reviewer and for mining. The caller
/// supplies a scoped transport and an opaque account hash. Credentials stay native.
nonisolated enum StudySync {
    enum Failure: Error { case disallowed, tooLarge }
    static let notes = "study/v1/notes/"
    static let events = "study/v1/events/"
    static let duplicates = "study/v1/duplicates"

    static func identifier(_ word: String) -> String {
        let plain = word.trimmingCharacters(in: .whitespacesAndNewlines).precomposedStringWithCanonicalMapping
        return SHA256.hash(data: Data(plain.utf8)).map { String(format: "%02x", $0) }.joined()
    }

    static func knownHashes(using client: HttpSyncKvTransport) async throws -> Set<String> {
        var hashes = Set<String>()
        if let response = try await client.getBounded(key: "study/v1/known", maxBytes: 16 << 20) {
            hashes = try JSONDecoder().decode(Set<String>.self, from: response.body)
        }
        try await client.listAll(prefix: Self.notes, since: nil) { meta in
            if meta.key.hasPrefix(Self.notes) { hashes.insert(String(meta.key.dropFirst(Self.notes.count))) }
        }
        return hashes
    }

    static func allowsDuplicates(using client: HttpSyncKvTransport) async throws -> Bool {
        guard let preference = try await client.getBounded(key: duplicates, maxBytes: 16) else { return false }
        return try JSONDecoder().decode(Bool.self, from: preference.body)
    }

    /// Imported cards already own the canonical ID, even before a notes/ entry exists.
    static func miningID(word: String, known: Set<String>, allowDuplicates: Bool) -> String? {
        let canonical = identifier(word)
        guard known.contains(canonical) else { return canonical }
        return allowDuplicates ? identifier(UUID().uuidString) : nil
    }

    private static func readable(_ key: String) -> Bool {
        guard key.hasPrefix("study/v1/"), key.utf8.count <= 512,
              key.utf8.allSatisfy({ byte in
                  (48...57).contains(byte) || (65...90).contains(byte) || (97...122).contains(byte) ||
                      [45, 46, 47, 95].contains(byte)
              }) else { return false }
        let components = key.split(separator: "/", omittingEmptySubsequences: false)
        return components.count > 2 && components[2] != "backup" &&
            components.allSatisfy { !$0.isEmpty && $0 != "." && $0 != ".." }
    }

    @MainActor static func request(op: String, key: String, value: String?, account: String,
                        client: HttpSyncKvTransport) async throws -> Any {
        switch op {
        case "identity": return account
        case "get":
            guard readable(key) else { throw Failure.disallowed }
            guard let fetched = try await client.getBounded(key: key, maxBytes: 16 << 20) else { return NSNull() }
            return fetched.body.base64EncodedString()
        case "list":
            guard key == Self.notes || key == Self.events else { throw Failure.disallowed }
            let since = value?.isEmpty == false ? value : nil
            if let since {
                guard since.utf8.count <= 40,
                      (try? Date.ISO8601FormatStyle().parse(since)) != nil ||
                      (try? Date.ISO8601FormatStyle(includingFractionalSeconds: true).parse(since)) != nil
                else { throw Failure.disallowed }
            }
            return try await listing(key, since: since, client)
        case "put":
            if key == duplicates {
                guard let value, value == "true" || value == "false" else { throw Failure.disallowed }
                _ = try await client.put(key: key, contentType: "application/json", body: Data(value.utf8))
                return true
            }
            guard key.hasPrefix(Self.events), let value, value.utf8.count <= 8192,
                  let uuid = UUID(uuidString: String(key.dropFirst(Self.events.count))),
                  key == Self.events + uuid.uuidString.lowercased(),
                  (try? JSONSerialization.jsonObject(with: Data(value.utf8))) is [String: Any] else {
                throw Failure.disallowed
            }
            let data = Data(value.utf8)
            do {
                _ = try await client.put(key: key, contentType: "application/json", body: data, condition: .absent)
            } catch let error as HttpSyncError where error.statusCode == 409 || error.statusCode == 412 {
                guard try await client.getBounded(key: key, maxBytes: 8192)?.body == data else { throw error }
            }
            return true
        default: throw Failure.disallowed
        }
    }

    private static func listing(_ prefix: String, since: String?, _ client: HttpSyncKvTransport) async throws -> [[String:String]] {
        var keys: [[String:String]] = []
        try await client.listAll(prefix: prefix, since: since) { item in
            if item.key.hasPrefix(prefix) {
                keys.append(["key": item.key, "etag": item.etag ?? "", "lastModified": item.lastModified])
            }
        }
        return keys
    }
}

nonisolated struct StudyNote: Codable, Sendable {
    struct Attachment: Codable, Sendable {
        let name: String
        let mime: String
        let data: Data // JSONEncoder produces standard base64 without a data: prefix.
    }

    let v: Int
    let id: String
    let created: Int64
    let deck, model, source, word, reading, meaning, sentence: String
    let fields: [String:String]
    let media: [Attachment]

    @concurrent func save(using client: HttpSyncKvTransport, allowDuplicates: Bool = false) async throws {
        let data = try JSONEncoder().encode(self)
        guard data.count <= 4 << 20 else { throw StudySync.Failure.tooLarge }
        let canonical = StudySync.identifier(word)
        guard !word.isEmpty, id.utf8.count == 64, id.utf8.allSatisfy({ (48...57).contains($0) || (97...102).contains($0) }),
              id == canonical || allowDuplicates else { throw StudySync.Failure.disallowed }
        let key = StudySync.notes + id
        try Task.checkCancellation()
        do {
            _ = try await client.put(key: key, contentType: "application/json", body: data, condition: .absent)
        } catch let error as HttpSyncError where error.statusCode == 412 || error.statusCode == 409 {
            // A second device won this race, or the first confirmation was lost.
            guard let stored = try await client.getBounded(key: key, maxBytes: 16 << 20),
                  let object = try JSONSerialization.jsonObject(with: stored.body) as? [String:Any],
                  object["id"] as? String == id, object["word"] as? String == word else { throw error }
            // A second device may have mined the canonical note since our last list.
            // A retry of our own write keeps its identity.
            if allowDuplicates, id == canonical, object["created"] as? Int64 != created {
                let fresh = StudySync.identifier(UUID().uuidString)
                let copy = StudyNote(v: v, id: fresh, created: created, deck: deck, model: model,
                                     source: source, word: word, reading: reading, meaning: meaning,
                                     sentence: sentence, fields: fields, media: media)
                try await copy.save(using: client, allowDuplicates: true)
            }
        }
    }
}
#endif
