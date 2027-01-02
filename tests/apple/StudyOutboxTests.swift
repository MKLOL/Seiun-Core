// SPDX-License-Identifier: GPL-3.0-or-later
#if SEIUN_MAC_BUILD || (DEBUG && SEIUN_PRIVATE_STUDY)
import Foundation
import XCTest
@testable import SuiStudy

private actor JournalServer: HttpSyncKvTransport {
    enum Mode { case offline, online, loseReply, falseReceipt, reject, stalled }
    var mode: Mode = .offline
    var duplicates = false
    var imported: [String] = []
    var notes: [String: Data] = [:]
    var puts: [String] = []
    private var stalled: CheckedContinuation<Void,Never>?

    func configure(_ mode: Mode, duplicates: Bool = false, imported: [String] = []) {
        self.mode = mode
        self.duplicates = duplicates
        self.imported = imported
        stalled?.resume()
        stalled = nil
    }

    func get(key: String) async throws -> HttpSyncKvFetched? {
        if mode == .offline { throw URLError(.notConnectedToInternet) }
        if mode == .stalled { await withCheckedContinuation { stalled = $0 } }
        let value: Data?
        switch key {
        case StudySync.duplicates: value = try JSONEncoder().encode(duplicates)
        case "study/v1/known": value = try JSONEncoder().encode(imported)
        default: value = notes[key]
        }
        return value.map { .init(body: $0, contentType: "application/json", lastModified: "", etag: "") }
    }

    func put(key: String, contentType: String, body: Data, condition: HttpSyncKvWriteCondition) async throws -> HttpSyncKvWriteResponse {
        XCTAssertEqual(condition, .absent)
        puts.append(key)
        if mode == .reject { throw HttpSyncError("Too large", statusCode: 413) }
        if notes[key] != nil { throw HttpSyncError("Existing", statusCode: 412) }
        if mode != .falseReceipt { notes[key] = body }
        if mode == .loseReply { throw URLError(.networkConnectionLost) }
        return .init(key: key, lastModified: "", etag: nil)
    }

    func put(key: String, contentType: String, body: Data) async throws -> HttpSyncKvWriteResponse {
        XCTFail("Must be conditional")
        throw URLError(.badURL)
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
            if await queue.status(account: "a").conflicts == 1 { break }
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
