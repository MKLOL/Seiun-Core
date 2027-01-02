// SPDX-License-Identifier: GPL-3.0-or-later
#if SEIUN_MAC_BUILD || (DEBUG && SEIUN_PRIVATE_STUDY)
import Foundation
import XCTest
@testable import SuiStudy

private actor JournalServer: HttpSyncKvTransport {
    enum Mode { case offline, online, loseReply, falseReceipt, reject, stalled, rejectRead }
    var mode: Mode = .offline
    var holdPolicyAfter: Int?
    func stallPolicy(after count: Int) { holdPolicyAfter = count }
    var paused: Bool { stalled != nil }
    var duplicates = false
    var rejection = 413
    func reject(_ code: Int) { mode = .reject; rejection = code }
    var imported: [String] = []
    var notes: [String: Data] = [:]
    private var ignoresConditions = false
    func seedLegacyServer(with note: StudyNote) throws {
        ignoresConditions = true
        notes[StudySync.notes + note.id] = try JSONEncoder().encode(note)
    }
    var puts: [String] = []
    private var preferenceReceipt: HttpSyncKvWriteResponse?
    func replyToPreference(with receipt: HttpSyncKvWriteResponse) { preferenceReceipt = receipt }
    private var stalled: CheckedContinuation<Void,Never>?

    func configure(_ mode: Mode, duplicates: Bool = false, imported: [String] = []) {
        self.mode = mode
        self.duplicates = duplicates
        self.imported = imported
        stalled?.resume()
        stalled = nil
    }

    func get(key: String) async throws -> HttpSyncKvFetched? {
        if mode == .rejectRead { throw HttpSyncError("Bad query", statusCode: 400) }
        if mode == .offline { throw URLError(.notConnectedToInternet) }
        if mode == .stalled { await withCheckedContinuation { stalled = $0 } }
        let value: Data?
        switch key {
        case StudySync.duplicates:
            value = try JSONEncoder().encode(duplicates)
            if let remaining = holdPolicyAfter {
                holdPolicyAfter = remaining > 0 ? remaining - 1 : nil
                if remaining == 0 { await withCheckedContinuation { stalled = $0 } }
            }
        case "study/v1/known": value = try JSONEncoder().encode(imported)
        default: value = notes[key]
        }
        return value.map { .init(body: $0, contentType: "application/json", lastModified: "", etag: "") }
    }

    func put(key: String, contentType: String, body: Data, condition: HttpSyncKvWriteCondition) async throws -> HttpSyncKvWriteResponse {
        XCTAssertEqual(condition, .absent)
        puts.append(key)
        if mode == .reject { throw HttpSyncError("Rejected", statusCode: rejection) }
        if !ignoresConditions, notes[key] != nil { throw HttpSyncError("Existing", statusCode: 412) }
        if mode != .falseReceipt { notes[key] = body }
        if mode == .loseReply { throw URLError(.networkConnectionLost) }
        return .init(key: key, lastModified: "", etag: nil)
    }

    func put(key: String, contentType: String, body: Data) async throws -> HttpSyncKvWriteResponse {
        guard key == StudySync.duplicates, let preferenceReceipt else {
            XCTFail("Must be conditional")
            throw URLError(.badURL)
        }
        return preferenceReceipt
    }
    func putFile(key: String, contentType: String, fileURL: URL) async throws -> HttpSyncKvWriteResponse { throw URLError(.badURL) }
    func list(prefix: String?, since: String?, cursor: String?, limit: Int?) async throws -> HttpSyncKvList { throw URLError(.badURL) }
    func downloadToFile(key: String, targetURL: URL) async throws -> HttpSyncKvFileFetched? { throw URLError(.badURL) }
    func delete(key: String) async throws { XCTFail() }
}

final class StudyOutboxTests: XCTestCase {
    private func root() -> URL {
        let folder = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        addTeardownBlock { try? FileManager.default.removeItem(at: folder) }
        return folder
    }

    private func note(_ word: String = "海", created: Int64 = 1) -> StudyNote {
        StudyNote(v: 1, id: StudySync.identifier(word), created: created, deck: "Japanese", model: "Lapis",
                  source: "local", word: word, reading: "うみ", meaning: "sea", sentence: "海が見える。",
                  fields: ["Picture": "<img src='clip.jpg'>", "SentenceAudio": "[sound:voice.m4a]"],
                  media: [.init(name: "clip.jpg", mime: "image/jpeg", data: Data([255,216,255])),
                          .init(name: "voice.m4a", mime: "audio/mp4", data: Data([1,2,3,4]))])
    }

    func testRelaunchRetainsAllMediaAndOnlyOriginalAccountCanFlush() async throws {
        let dir = root(), client = JournalServer(), card = note()
        let result = try await StudyOutbox(directory: dir).submit(card, account: "a", using: client)
        XCTAssertFalse(result.uploaded)
        let queue = StudyOutbox(directory: dir)
        await client.configure(.online)
        let second = await queue.flush(account: "b", using: client)
        let prior = await client.puts
        XCTAssertEqual(second, .init())
        XCTAssertEqual(prior, [])
        let complete = await queue.flush(account: "a", using: client)
        XCTAssertEqual(complete, .init())
        _ = await queue.flush(account: "a", using: client)
        let stored = await client.notes
        let key = StudySync.notes + card.id
        XCTAssertEqual(try JSONDecoder().decode(StudyNote.self, from: XCTUnwrap(stored[key])), card)
        let writes = await client.puts
        XCTAssertEqual(writes, [key])
    }

    func testRetryDuringDrainOnlyRevisitsTheDuplicateAlreadyHeldAtTheTap() async throws {
        let queue = StudyOutbox(directory: root()), client = JournalServer()
        let first = note("海", created: 1), second = note("山", created: 2)
        for item in [first, second] { _ = try await queue.submit(item, account: "a", using: client) }
        let known = [first.id, second.id]
        await client.configure(.online, imported: known)
        await client.stallPolicy(after: 1)
        let drain = Task { await queue.flush(account: "a", using: client) }
        for _ in 0..<200 {
            if await client.paused { break }
            try await Task.sleep(for: .milliseconds(5))
        }
        let paused = await client.paused
        XCTAssertTrue(paused)
        let tap = await queue.flush(account: "a", using: client, retryHeld: true)
        XCTAssertEqual(tap.conflictWords, ["海"])
        // A normal wakeup cannot erase the pending manual request.
        _ = await queue.flush(account: "a", using: client)
        await client.configure(.online, duplicates: true, imported: known)
        let after = await drain.value
        XCTAssertEqual(after.conflictWords, ["山"])
        let saved = await client.notes
        XCTAssertEqual(saved.count, 1)
        let delivered = try JSONDecoder().decode(StudyNote.self, from: XCTUnwrap(saved.values.first))
        XCTAssertEqual(delivered.word, "海")
        XCTAssertNotEqual(delivered.id, first.id)
        let conflict = try XCTUnwrap(after.duplicates.first)
        XCTAssertEqual(conflict.sentence, second.sentence)
        do {
            try await queue.discardConflict(conflict, account: "b")
            XCTFail("Cannot discard another account’s card")
        } catch StudySync.Failure.disallowed {}
        try await queue.discardConflict(conflict, account: "a")
        let cleared = await queue.status(account: "a")
        XCTAssertEqual(cleared, .init())
        let writes = await client.puts
        XCTAssertEqual(writes.count, 1)
    }

    func testLegacyServerCannotReplaceACardWhenDuplicatesAreOff() async throws {
        let queue = StudyOutbox(directory: root()), client = JournalServer()
        let prior = note(created: 1)
        try await client.seedLegacyServer(with: prior)
        await client.configure(.online)
        do {
            _ = try await queue.submit(note(created: 2), account: "a", using: client)
            XCTFail("The existing note must stay intact")
        } catch StudySync.Failure.duplicate {}
        let writes = await client.puts
        XCTAssertTrue(writes.isEmpty)
        let remote = await client.notes
        let original = try XCTUnwrap(remote[StudySync.notes + prior.id])
        XCTAssertEqual(try JSONDecoder().decode(StudyNote.self, from: original), prior)
    }

    func testLegacyServerPreservesConcurrentAddsAndReusesTheJournaledCopyOnLostReply() async throws {
        for retry in [false, true] {
            let dir = root(), client = JournalServer()
            let prior = note(created: 1), mine = note(created: 2)
            if retry {
                // Initial create was journaled but never reached storage.
                await client.configure(.falseReceipt)
                let result = try await StudyOutbox(directory: dir).submit(mine, account: "a", using: client)
                XCTAssertFalse(result.uploaded)
            }
            try await client.seedLegacyServer(with: prior)
            await client.configure(.loseReply, duplicates: true)
            let queue = StudyOutbox(directory: dir)
            if retry {
                let busy = await queue.flush(account: "a", using: client)
                XCTAssertEqual(busy.pending, 1)
            } else {
                let result = try await queue.submit(mine, account: "a", using: client)
                XCTAssertFalse(result.uploaded)
            }
            await client.configure(.online, duplicates: false)
            let done = await StudyOutbox(directory: dir).flush(account: "a", using: client)
            XCTAssertEqual(done, .init())
            let writes = await client.puts
            XCTAssertEqual(writes.count, retry ? 2 : 1)
            let remote = await client.notes
            XCTAssertEqual(remote.count, 2)
            let canonical = StudySync.notes + prior.id
            let copy = try XCTUnwrap(writes.last)
            XCTAssertNotEqual(copy, canonical)
            XCTAssertEqual(try JSONDecoder().decode(StudyNote.self, from: XCTUnwrap(remote[canonical])), prior)
            let saved = try JSONDecoder().decode(StudyNote.self, from: XCTUnwrap(remote[copy]))
            XCTAssertEqual(saved, mine.withID(String(copy.dropFirst(StudySync.notes.count))))
        }
    }

    func testLostReceiptReusesOriginalDestinationEvenAfterPolicyChange() async throws {
        for imported in [false, true] {
            let dir = root(), client = JournalServer(), card = note()
            await client.configure(.loseReply, duplicates: true, imported: imported ? [card.id] : [])
            let result = try await StudyOutbox(directory: dir).submit(card, account: "a", using: client)
            XCTAssertFalse(result.uploaded)
            await client.configure(.online, duplicates: false, imported: [card.id])
            let status = await StudyOutbox(directory: dir).flush(account: "a", using: client)
            XCTAssertEqual(status, .init())
            let writes = await client.puts
            XCTAssertEqual(writes.count, 1)
            XCTAssertEqual(writes.first == StudySync.notes + card.id, !imported)
        }
    }

    func testStalledAddAcknowledgesLocalSaveAndLateConflictIsRetained() async throws {
        let client = JournalServer(), card = note(), queue = StudyOutbox(directory: root(), initialWait: .milliseconds(20))
        await client.configure(.stalled)
        let result = try await queue.submit(card, account: "a", using: client)
        XCTAssertFalse(result.uploaded)
        let second = try await queue.submit(note("山", created: 2), account: "a", using: client)
        XCTAssertFalse(second.uploaded)
        let busy = await queue.flush(account: "a", using: client)
        XCTAssertEqual(busy.pending, 2)
        await client.configure(.online, imported: [card.id])
        for _ in 0..<100 {
            let current = await queue.status(account: "a")
            if current.conflicts == 1 && current.pending == 0 { break }
            try await Task.sleep(for: .milliseconds(10))
        }
        let held = await queue.flush(account: "a", using: client)
        XCTAssertEqual(held.conflictWords, [card.word])
        XCTAssertEqual(held.pending, 0)
        do {
            _ = try await queue.submit(card, account: "a", using: client)
            XCTFail("Immediate duplicate not reported")
        } catch StudySync.Failure.duplicate { }
        let after = await queue.status(account: "a")
        XCTAssertEqual(after, held)
        await client.configure(.online, duplicates: true, imported: [card.id])
        let done = await queue.flush(account: "a", using: client, retryHeld: true)
        let stored = await client.notes
        XCTAssertEqual(done, .init())
        XCTAssertEqual(stored.count, 2)
    }

    func testDisconnectDuringPolicyReadStopsNewWritesAndPreservesBatch() async throws {
        let queue = StudyOutbox(directory: root()), client = JournalServer()
        actor Session {
            var current = true
            func disconnect() { current = false }
        }
        let session = Session()
        _ = try await queue.submit(note(), account: "a", using: client)
        _ = try await queue.submit(note("山", created: 2), account: "a", using: client)
        await client.configure(.stalled)
        let draining = Task {
            await queue.flush(account: "a", using: client, isCurrent: { await session.current })
        }
        for _ in 0..<100 {
            if await client.paused { break }
            try await Task.sleep(for: .milliseconds(10))
        }
        let paused = await client.paused
        XCTAssertTrue(paused)
        await session.disconnect()
        await client.configure(.online)
        let held = await draining.value
        XCTAssertEqual(held.pending, 2)
        let writes = await client.puts
        XCTAssertEqual(writes, [])
        let done = await queue.flush(account: "a", using: client)
        XCTAssertEqual(done, .init())
        let stored = await client.notes
        XCTAssertEqual(stored.count, 2)
    }

    @MainActor func testDuplicatePreferenceRequiresMatchingReceiptOrExactReadback() async throws {
        let client = JournalServer()
        let key = StudySync.duplicates
        func write() async throws {
            _ = try await StudySync.request(op: "put", key: key, value: "true", account: "a", client: client, core: { _, _ in 5 })
        }
        await client.configure(.online, duplicates: true)
        for receipt in [HttpSyncKvWriteResponse(key: "other", lastModified: ""),
                        HttpSyncKvWriteResponse(key: key, lastModified: "", size: 123)] {
            await client.replyToPreference(with: receipt)
            do { try await write(); XCTFail("An unrelated receipt was accepted") } catch is HttpSyncError {}
        }
        await client.replyToPreference(with: .init(key: key, lastModified: "", etag: "opaque"))
        try await write()
        await client.configure(.online, duplicates: false)
        do { try await write(); XCTFail("A different value was accepted") } catch is HttpSyncError {}
    }

    @MainActor func testReviewBridgeRejectsUnverifiedEventAndConfirmsOnlyExactReplay() async throws {
        let client = JournalServer()
        let id = UUID().uuidString.lowercased()
        func write(_ rating: Int) async throws {
            let body = #"{"v":1,"id":"\#(id)","type":"rate","time":20,"card":"42","rating":\#(rating)}"#
            _ = try await StudySync.request(op: "put", key: StudySync.events + id,
                                            value: body, account: "a", client: client, core: { _, _ in 8192 })
        }
        await client.configure(.falseReceipt)
        do { try await write(1); XCTFail("Unverified event was accepted") } catch is HttpSyncError {}
        await client.configure(.online)
        try await write(1)
        try await write(1)
        do { try await write(2); XCTFail("Conflicting review was accepted") } catch is HttpSyncError {}
    }

    func testDefiniteWriteRejectionReturnsRetryOwnershipToCaller() async throws {
        let queue = StudyOutbox(directory: root()), client = JournalServer()
        for code in [400, 413, 422] {
            await client.reject(code)
            do {
                _ = try await queue.submit(note(), account: "a", using: client)
                XCTFail("Rejected card reported as queued")
            } catch StudySync.Failure.rejected(let actual) { XCTAssertEqual(actual, code) }
            let remaining = await queue.status(account: "a")
            XCTAssertEqual(remaining, .init())
        }
        await client.configure(.online)
        let retry = try await queue.submit(note(), account: "a", using: client)
        XCTAssertTrue(retry.uploaded)
        let stored = await client.notes
        XCTAssertEqual(stored.count, 1)
    }

    func testRejectedPolicyReadIsNotARejectedWrite() async throws {
        let queue = StudyOutbox(directory: root()), client = JournalServer()
        await client.configure(.rejectRead)
        let result = try await queue.submit(note(), account: "a", using: client)
        XCTAssertFalse(result.uploaded)
        let status = await queue.status(account: "a")
        XCTAssertEqual(status.pending, 1)
        await client.configure(.online)
        let done = await queue.flush(account: "a", using: client)
        XCTAssertEqual(done, .init())
        let writes = await client.puts
        XCTAssertEqual(writes.count, 1)
    }

    func testUnverifiedResponseAndRejectedBodyCannotDisappear() async throws {
        let dir = root(), queue = StudyOutbox(directory: dir), client = JournalServer()
        await client.configure(.falseReceipt)
        let result = try await queue.submit(note(), account: "a", using: client)
        XCTAssertFalse(result.uploaded)
        await client.configure(.reject)
        let held = await queue.flush(account: "a", using: client)
        XCTAssertEqual(held.failedWords, ["海"])
        await client.configure(.online)
        let retried = await StudyOutbox(directory: dir).flush(account: "a", using: client, retryHeld: true)
        XCTAssertEqual(retried, .init())
    }

    func testStatusCountsTheBacklogAndOnlyOffersThreeVerifiedPreviews() async throws {
        let dir = root(), client = JournalServer(), queue = StudyOutbox(directory: dir)
        let cards = (1...7).map { note("語\($0)", created: Int64($0)) }
        for card in cards { _ = try await queue.submit(card, account: "a", using: client) }
        await client.configure(.online, imported: cards.map(\.id))
        let held = await queue.flush(account: "a", using: client)
        XCTAssertEqual(held.conflicts, 7)
        XCTAssertEqual(held.conflictWords, ["語1", "語2", "語3"])
        let account = dir.appendingPathComponent(StudySync.identifier("a"))
        for item in held.duplicates {
            try Data("broken".utf8).write(to: account.appendingPathComponent(item.id))
        }
        let restored = StudyOutbox(directory: dir)
        let after = await restored.status(account: "a")
        XCTAssertEqual(after.conflicts, 7)
        XCTAssertEqual(after.conflictWords, ["語4", "語5", "語6"])
        try await restored.discardConflict(XCTUnwrap(after.duplicates.first), account: "a")
        let next = await restored.status(account: "a")
        XCTAssertEqual(next.conflicts, 6)
        XCTAssertEqual(next.conflictWords, ["語5", "語6", "語7"])
        let other = await restored.status(account: "b")
        XCTAssertEqual(other, .init())

        await client.configure(.reject)
        let failed = await restored.flush(account: "a", using: client, retryHeld: true)
        XCTAssertEqual(failed.conflicts, 0)
        XCTAssertEqual(failed.failed, 6)
        XCTAssertEqual(failed.failedWords, ["語5", "語6", "語7"])
    }

    func testCorruptEntryRemainsOnDiskAndDoesNotBlockFollowingNote() async throws {
        let dir = root(), client = JournalServer(), queue = StudyOutbox(directory: dir)
        _ = try await queue.submit(note(), account: "a", using: client)
        let account = dir.appendingPathComponent(StudySync.identifier("a"))
        let first = try XCTUnwrap(FileManager.default.contentsOfDirectory(at: account, includingPropertiesForKeys: nil).first)
        try Data("broken".utf8).write(to: first)
        _ = try await queue.submit(note("山", created: 2), account: "a", using: client)
        await client.configure(.online)
        let status = await queue.flush(account: "a", using: client)
        XCTAssertEqual(status.failedWords, [""])
        XCTAssertEqual(status.pending, 0)
        let keys = await client.puts
        XCTAssertEqual(keys, [StudySync.notes + StudySync.identifier("山")])
    }
}
#endif
