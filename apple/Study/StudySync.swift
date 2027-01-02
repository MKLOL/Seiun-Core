// SPDX-License-Identifier: GPL-3.0-or-later
#if SEIUN_MAC_BUILD || (DEBUG && SEIUN_PRIVATE_STUDY)
import Foundation
import CryptoKit

/// Native Book Sync protocol for the shared reviewer and for mining. The caller
/// supplies a scoped transport and an opaque account hash. Credentials stay native.
nonisolated enum StudySync {
    enum Failure: Error { case disallowed, tooLarge, duplicate, rejected(Int) }
    static let notes = "study/v1/notes/"
    static let events = "study/v1/events/"
    static let duplicates = "study/v1/duplicates"

    static func identifier(_ word: String) -> String {
        let plain = word.trimmingCharacters(in: .whitespacesAndNewlines).precomposedStringWithCanonicalMapping
        return SHA256.hash(data: Data(plain.utf8)).map { String(format: "%02x", $0) }.joined()
    }

    static func knownHashes(using client: HttpSyncKvTransport) async throws -> Set<String> {
        var hashes = try await importedHashes(using: client)
        try await client.listAll(prefix: Self.notes, since: nil) { meta in
            if meta.key.hasPrefix(Self.notes) { hashes.insert(String(meta.key.dropFirst(Self.notes.count))) }
        }
        return hashes
    }

    static func importedHashes(using client: HttpSyncKvTransport) async throws -> Set<String> {
        guard let response = try await client.getBounded(key: "study/v1/known", maxBytes: 16 << 20) else { return [] }
        return try JSONDecoder().decode(Set<String>.self, from: response.body)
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
                let receipt = try await client.put(key: key, contentType: "application/json", body: data, condition: .absent)
                let hash = SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
                if receipt.key != key || receipt.etag != "sha256:" + hash {
                    guard try await client.getBounded(key: key, maxBytes: 8192)?.body == data else {
                        throw HttpSyncError("Could not confirm the saved review.")
                    }
                }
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

nonisolated struct StudyNote: Codable, Equatable, Sendable {
    struct Attachment: Codable, Equatable, Sendable {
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

    func withID(_ destination: String) -> StudyNote {
        StudyNote(v: v, id: destination, created: created, deck: deck, model: model, source: source,
                  word: word, reading: reading, meaning: meaning, sentence: sentence, fields: fields, media: media)
    }

    @concurrent func save(using client: HttpSyncKvTransport, allowDuplicates: Bool = false,
                          isCurrent: @escaping @Sendable () async -> Bool = { true }) async throws {
        let data = try JSONEncoder().encode(self)
        guard data.count <= 4 << 20 else { throw StudySync.Failure.tooLarge }
        let canonical = StudySync.identifier(word)
        guard !word.isEmpty, id.utf8.count == 64, id.utf8.allSatisfy({ (48...57).contains($0) || (97...102).contains($0) }),
              id == canonical || allowDuplicates else { throw StudySync.Failure.disallowed }
        let key = StudySync.notes + id
        try Task.checkCancellation()
        guard await isCurrent() else { throw CancellationError() }
        let receipt: HttpSyncKvWriteResponse
        do {
            receipt = try await client.put(key: key, contentType: "application/json", body: data, condition: .absent)
        } catch let error as HttpSyncError where [400, 413, 422].contains(error.statusCode ?? 0) {
            // Only a refusal of the write itself is definitive. A failed policy
            // or receipt read must leave the original journal entry intact.
            throw StudySync.Failure.rejected(error.statusCode ?? 400)
        } catch let error as HttpSyncError where error.statusCode == 412 || error.statusCode == 409 {
            // Only an identical note, including every attachment, confirms a lost reply.
            guard let stored = try await client.getBounded(key: key, maxBytes: 16 << 20) else { throw error }
            if (try? JSONDecoder().decode(StudyNote.self, from: stored.body)) == self { return }
            // Another device claimed this expression. A fresh key is allowed only
            // once, for a collision on the canonical key with duplicates enabled.
            guard allowDuplicates, id == canonical else { throw StudySync.Failure.duplicate }
            let copy = withID(StudySync.identifier(UUID().uuidString))
            return try await copy.save(using: client, allowDuplicates: true, isCurrent: isCurrent)
        }
        let digest = SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
        if receipt.key != key || receipt.etag != "sha256:" + digest {
            guard let stored = try await client.getBounded(key: key, maxBytes: 16 << 20),
                  try JSONDecoder().decode(StudyNote.self, from: stored.body) == self else {
                throw HttpSyncError("Could not confirm the saved card.")
            }
        }
    }
}

/// Account-scoped journal of complete cards. No login credentials, source paths
/// or dependencies on transient frames survive into the delivery step.
actor StudyOutbox {
    nonisolated struct Result: Sendable {
        let uploaded: Bool
        let allowDuplicates: Bool?
    }

    nonisolated struct Conflict: Equatable, Identifiable, Sendable {
        let id: String
        let word: String
        let sentence: String
    }

    nonisolated struct Status: Equatable, Sendable {
        var pending = 0
        var duplicates: [Conflict] = []
        var conflictWords: [String] { duplicates.map(\.word) }
        var failedWords: [String] = []
        var conflicts: Int { duplicates.count }
        var failed: Int { failedWords.count }
    }

    private let root: URL
    private let initialWait: Duration
    private let onQueuedBatchDelivery: @MainActor @Sendable () -> Void
    private nonisolated struct Drain: Sendable {
        let client: any HttpSyncKvTransport
        let isCurrent: @Sendable () async -> Bool
        var held = Set<URL>()
    }

    private var active = Set<String>()
    private var delivering = Set<URL>()
    private var requested: [String: Drain] = [:]
    private var waiting: [URL: CheckedContinuation<Result, Error>] = [:]
    private var cache: (account: String, date: Date, imported: Set<String>)?

    init(directory: URL = URL.applicationSupportDirectory.appendingPathComponent("StudyOutbox"),
         initialWait: Duration = .milliseconds(800),
         onQueuedBatchDelivery: @escaping @MainActor @Sendable () -> Void = {}) {
        self.onQueuedBatchDelivery = onQueuedBatchDelivery
        self.root = directory
        self.initialWait = initialWait
    }

    private func folder(_ account: String) -> URL {
        root.appendingPathComponent(StudySync.identifier(account), isDirectory: true)
    }

    private func files(_ account: String) -> [URL] {
        let all = try? FileManager.default.contentsOfDirectory(at: folder(account), includingPropertiesForKeys: nil)
        return (all ?? []).filter { ["pending", "conflict", "failed"].contains($0.pathExtension) }
            .sorted { $0.lastPathComponent < $1.lastPathComponent }
    }

    func status(account: String) -> Status {
        var result = Status()
        for file in files(account) {
            switch file.pathExtension {
            case "pending": result.pending += 1
            case "conflict":
                let note = try? read(file)
                result.duplicates.append(Conflict(id: file.lastPathComponent, word: note?.word ?? "",
                                                  sentence: String((note?.sentence ?? "").prefix(160))))
            default: result.failedWords.append((try? read(file).word) ?? "")
            }
        }
        return result
    }

    /// Discard one verified local duplicate. Never remove pending or failed cards.
    func discardConflict(_ item: Conflict, account: String) throws {
        guard let file = files(account).first(where: { $0.pathExtension == "conflict" && $0.lastPathComponent == item.id }),
              !delivering.contains(file), try read(file).word == item.word else { throw StudySync.Failure.disallowed }
        try FileManager.default.removeItem(at: file)
    }

    private func persist(_ note: StudyNote, account: String, batch: Bool) throws -> URL {
        guard !account.isEmpty, note.v == 1, !note.word.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
              note.id == StudySync.identifier(note.word) else { throw StudySync.Failure.disallowed }
        let data = try JSONEncoder().encode(note)
        guard data.count <= 4 << 20 else { throw StudySync.Failure.tooLarge }
        var directory = folder(account)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true,
                                                attributes: [.posixPermissions: 0o700])
        var flags = URLResourceValues()
        flags.isExcludedFromBackup = true
        try directory.setResourceValues(flags)
        let hash = SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
        // Preserve origin across restarts without changing the note or its sync identity.
        let origin = batch ? "-batch" : ""
        let file = directory.appendingPathComponent("\(note.created)\(origin)-\(UUID().uuidString)-\(hash).pending")
        try data.write(to: file, options: .atomic)
        return file
    }

    private func read(_ file: URL) throws -> StudyNote {
        let size = try file.resourceValues(forKeys: [.fileSizeKey]).fileSize ?? 0
        guard (1...(4 << 20)).contains(size) else { throw StudySync.Failure.tooLarge }
        let data = try Data(contentsOf: file)
        let hash = SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
        guard file.lastPathComponent.split(separator: ".").first?.hasSuffix("-" + hash) == true
        else { throw StudySync.Failure.disallowed }
        return try JSONDecoder().decode(StudyNote.self, from: data)
    }

    // The first rename journals the chosen server ID *before* the conditional
    // write, so even an allowed duplicate cannot get a new ID on lost replies.
    private func move(_ file: URL, to target: URL) throws -> URL {
        if file != target { try FileManager.default.moveItem(at: file, to: target) }
        return target
    }

    private func imported(_ account: String, _ client: HttpSyncKvTransport) async throws -> Set<String> {
        if let cache, cache.account == account, cache.date.timeIntervalSinceNow > -30 { return cache.imported }
        let hashes = try await StudySync.importedHashes(using: client)
        cache = (account, Date(), hashes)
        return hashes
    }

    private func upload(_ note: StudyNote, file: inout URL, account: String,
                        client: HttpSyncKvTransport, allowed: Bool,
                        isCurrent: @escaping @Sendable () async -> Bool) async throws {
        let stem = file.deletingPathExtension()
        let attempted = stem.pathExtension
        if !attempted.isEmpty {
            guard attempted.count == 64, attempted.utf8.allSatisfy({ (48...57).contains($0) || (97...102).contains($0) })
            else { throw StudySync.Failure.disallowed }
            if let prior = try await client.getBounded(key: StudySync.notes + attempted, maxBytes: 16 << 20) {
                if (try? JSONDecoder().decode(StudyNote.self, from: prior.body)) == note.withID(attempted) { return }
                if attempted != note.id || !allowed { throw StudySync.Failure.duplicate }
            }
            if attempted != note.id {
                guard allowed else { throw StudySync.Failure.duplicate }
                try await note.withID(attempted).save(using: client, allowDuplicates: true, isCurrent: isCurrent)
                return
            }
        }

        let base = attempted.isEmpty ? stem : stem.deletingPathExtension()
        if try await !imported(account, client).contains(note.id) {
            file = try move(file, to: base.appendingPathExtension(note.id).appendingPathExtension("pending"))
            do {
                try await note.save(using: client, isCurrent: isCurrent)
                return
            } catch StudySync.Failure.duplicate {
                // Another device owns this word. Resolve it without overwriting.
            }
        }
        guard allowed else { throw StudySync.Failure.duplicate }
        let copy = note.withID(StudySync.identifier(UUID().uuidString))
        file = try move(file, to: base.appendingPathExtension(copy.id).appendingPathExtension("pending"))
        try await copy.save(using: client, allowDuplicates: true, isCurrent: isCurrent)
    }

    /// A busy caller still returns promptly. The owner will re-list the
    /// account using the latest session and preserve any explicit retry.
    private func acquire(_ account: String, for request: Drain) -> Bool {
        if active.insert(account).inserted { return true }
        var next = request
        if let previous = requested[account] { next.held.formUnion(previous.held) }
        requested[account] = next
        return false
    }

    /// Acknowledges local storage promptly even if a request hangs. The actor
    /// continues delivery. If the app exits, the next flush uses the same file.
    func submit(_ note: StudyNote, account: String, using client: HttpSyncKvTransport, batch: Bool = false,
                isCurrent: @escaping @Sendable () async -> Bool = { true }) async throws -> Result {
        try Task.checkCancellation()
        let file = try persist(note, account: account, batch: batch)
        let request = Drain(client: client, isCurrent: isCurrent)
        guard acquire(account, for: request) else { return Result(uploaded: false, allowDuplicates: nil) }
        return try await withCheckedThrowingContinuation { continuation in
            waiting[file] = continuation
            Task {
                let timeout = Task {
                    try await Task.sleep(for: initialWait)
                    waiting.removeValue(forKey: file)?.resume(returning: Result(uploaded: false, allowDuplicates: nil))
                }
                let proceed = await deliver(file, note: note, account: account, client: client, isCurrent: isCurrent)
                timeout.cancel()
                await drain(account, using: request, proceed: proceed)
            }
        }
    }

    // A confirmed, immediate duplicate can be reported to the caller. If the
    // caller has already seen "queued", keep the card for an explicit retry.
    private func deliver(_ original: URL, note: StudyNote, account: String, client: HttpSyncKvTransport,
                         isCurrent: @escaping @Sendable () async -> Bool) async -> Bool {
        delivering.insert(original)
        defer { delivering.remove(original) }
        var file = original
        var allowed: Bool?
        var uploaded = false
        defer {
            waiting.removeValue(forKey: original)?.resume(returning: Result(uploaded: uploaded, allowDuplicates: allowed))
        }
        do {
            guard await isCurrent() else { return false }
            let policy = try await StudySync.allowsDuplicates(using: client)
            guard await isCurrent() else { return false }
            allowed = policy
            try await upload(note, file: &file, account: account, client: client, allowed: policy, isCurrent: isCurrent)
            try FileManager.default.removeItem(at: file)
            uploaded = true
            // Immediate successes are counted by the submitting batch. For
            // previously queued cards, removal is the single delivery boundary.
            if waiting[original] == nil, original.lastPathComponent.contains("-batch-") {
                await onQueuedBatchDelivery()
            }
        } catch StudySync.Failure.duplicate {
            if waiting[original] != nil, (try? FileManager.default.removeItem(at: file)) != nil {
                waiting.removeValue(forKey: original)?.resume(throwing: StudySync.Failure.duplicate)
            } else {
                let base = file.deletingPathExtension()
                _ = try? move(file, to: base.deletingPathExtension().appendingPathExtension("conflict"))
            }
        } catch StudySync.Failure.rejected(let code) {
            // Return an immediate failure to Saved study only when this queue
            // no longer owns the card. A late rejection needs a manual retry.
            if waiting[original] != nil, (try? FileManager.default.removeItem(at: file)) != nil {
                waiting.removeValue(forKey: original)?.resume(throwing: StudySync.Failure.rejected(code))
            } else {
                _ = try? move(file, to: file.deletingPathExtension().appendingPathExtension("failed"))
            }
        } catch {
            return false // Offline, auth or ambiguous receipt. Leave the complete file intact.
        }
        return true
    }

    @discardableResult
    func flush(account: String, using client: HttpSyncKvTransport, retryHeld: Bool = false,
               isCurrent: @escaping @Sendable () async -> Bool = { true }) async -> Status {
        var request = Drain(client: client, isCurrent: isCurrent)
        if retryHeld {
            // Retry only cards that were already held at the tap. An in-flight
            // write that subsequently fails must not be attempted twice.
            request.held = Set(files(account).filter { $0.pathExtension != "pending" && !delivering.contains($0) })
        }
        guard !account.isEmpty, !Task.isCancelled, acquire(account, for: request) else { return status(account: account) }
        await drain(account, using: request)
        return status(account: account)
    }

    private func drain(_ account: String, using initial: Drain, proceed: Bool = true) async {
        var request = initial
        var canContinue = proceed
        var attempted = Set<Substring>()
        while true {
            if canContinue && !Task.isCancelled {
                for file in files(account) where request.held.contains(file) || file.pathExtension == "pending" {
                    if Task.isCancelled { break }
                    // A previous pending attempt must not swallow a later explicit retry.
                    let firstAttempt = attempted.insert(file.lastPathComponent.prefix { $0 != "." }).inserted
                    guard firstAttempt || request.held.contains(file) else { continue }
                    guard let note = try? read(file) else {
                        _ = try? move(file, to: file.deletingPathExtension().appendingPathExtension("failed"))
                        continue
                    }
                    canContinue = await deliver(file, note: note, account: account,
                                                client: request.client, isCurrent: request.isCurrent)
                    if !canContinue { break }
                }
            }
            if !canContinue, requested[account] != nil, !Task.isCancelled {
                // An outage waits for the next external trigger. A new session
                // for this same account can take over from a stale one.
                if await request.isCurrent() { requested[account] = nil }
                else { attempted.removeAll() }
            }
            // Consume the wake-up or relinquish ownership in one actor turn.
            guard let next = requested.removeValue(forKey: account) else {
                active.remove(account)
                return
            }
            if Task.isCancelled {
                Task { await drain(account, using: next) }
                return
            }
            request = next
            canContinue = true
        }
    }
}
#endif
