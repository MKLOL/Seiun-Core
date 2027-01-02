// SPDX-License-Identifier: GPL-2.0-or-later
package moe.sui.booksync

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import moe.sui.anki.StudyNote as CoreStudyNote

internal data class StudyConflict(val id: String, val word: String, val sentence: String = "")

internal data class StudyPending(
    val queued: Int = 0, val conflicts: Int = 0, val failed: Int = 0,
    val heldDuplicates: List<StudyConflict> = emptyList(), val failedWords: List<String> = emptyList(),
) {
    val conflictWords get() = heldDuplicates.map { it.word }
}

/**
 * One complete note per file in application-private, non-backed-up storage. Neither a token nor
 * an upload URL is ever stored. The destination is journaled by atomic rename before the first PUT.
 * All calls run on an IO dispatcher. One instance per app co-ordinates tap and worker delivery.
 */
internal class StudyOutbox(
    private val root: File,
    private val mining: BookSyncMining,
    private val onQueuedBatchDelivery: suspend () -> Unit = {},
) {
    private val flushLock = Mutex()
    val changes = MutableStateFlow(0L)

    private fun directory(account: String): File {
        require(account.isNotBlank())
        return root.resolve(CoreStudyNote.hash(account.toByteArray()))
    }

    private fun entries(account: String) = directory(account).listFiles().orEmpty()
        .filter { it.extension == "pending" || it.extension == "conflict" || it.extension == "failed" }

    fun status(account: String): StudyPending = status(account, includeWords = false)

    fun status(account: String, includeWords: Boolean): StudyPending {
        val files = entries(account)
        val queued = files.count { it.extension == "pending" }
        val conflicts = files.count { it.extension == "conflict" }
        // Loading the full journal also decodes media. Only inspect the few held
        // entries shown on screen, never the whole backlog during recovery.
        fun shown(type: String) = files.asSequence().filter { includeWords && it.extension == type }
            .sortedBy { it.name }.take(3)
        val held = shown("conflict").mapNotNull { file ->
            runCatching {
                val note = read(file)
                StudyConflict(file.name, note.word, note.sentence.take(160))
            }.getOrNull()
        }.toList()
        val failed = shown("failed").mapNotNull { runCatching { read(it).word }.getOrNull() }.toList()
        return StudyPending(queued, conflicts, files.size - queued - conflicts, held, failed)
    }

    // Match an existing entry in the selected account, never construct a path from UI input.
    suspend fun discardConflict(account: String, item: StudyConflict): Boolean = flushLock.withLock {
        val file = entries(account).firstOrNull { it.extension == "conflict" && it.name == item.id }
            ?: return@withLock false
        if (runCatching { read(file).word }.getOrNull() != item.word || !file.delete()) return@withLock false
        changes.update { it + 1 }
        true
    }

    private fun File.moveTo(target: File): File {
        if (this != target) Files.move(toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
        return target
    }

    /** Returns true for a verified server save, false for a durably queued card. */
    suspend fun add(
        client: HttpSyncKvTransport, note: StudyRecord, tryNow: Boolean = true, batch: Boolean = false,
        onPersisted: (() -> Unit)? = null,
    ): Boolean {
        // Never wait behind an unavailable server or a worker before committing this tap.
        val send = tryNow && flushLock.tryLock()
        try {
            val file = persist(requireNotNull(client.cacheIdentity), note, batch)
            onPersisted?.invoke()
            if (!send) return false
            // Timeout can race synchronous receipt verification and deletion.
            // Keep a completed delivery even when the timeout discards its return value.
            var saved = false
            withTimeoutOrNull(2_500L) { saved = deliver(client, file, note, immediate = true) }
            return saved
        } finally {
            if (send) flushLock.unlock()
            changes.update { it + 1 }
        }
    }

    private fun persist(account: String, note: StudyRecord, batch: Boolean): File {
        require(note.id == studyNoteId(note.word) && note.v == 1 && note.destination == null)
        fun attached(field: String, mime: String) = note.media.any {
            it.mime == mime && it.data.isNotBlank() && it.name in note.fields[field].orEmpty()
        }
        if (note.source == "manga" || note.source == "video") require(attached("Picture", "image/jpeg"))
        if (note.source == "video") require(attached("SentenceAudio", "audio/mp4"))
        val bytes = Json.encodeToString(note).toByteArray()
        require(bytes.size <= STUDY_NOTE_BYTES)
        val folder = directory(account)
        Files.createDirectories(folder.toPath())
        // Persist only the local origin marker. Leave IDs, wire data and old entries unchanged.
        val origin = if (batch) "-batch-" else "-"
        val key = note.created.toString() + origin + UUID.randomUUID() + "-" + CoreStudyNote.hash(bytes)
        val temp = folder.resolve("$key.tmp")
        return try {
            temp.outputStream().use { it.write(bytes); it.fd.sync() }
            temp.moveTo(folder.resolve("$key.pending"))
        } finally {
            temp.delete()
        }
    }

    /** Let new taps interleave with a long backlog. Only one worker or manual retry drains at a time. */
    suspend fun flush(client: HttpSyncKvTransport, retryConflicts: Boolean = false): Boolean = flushLock.withLock {
        val account = requireNotNull(client.cacheIdentity)
        var files = entries(account).filter { retryConflicts || it.extension == "pending" }
        while (files.isNotEmpty()) {
            for (file in files.sortedBy { it.name }) {
                try {
                    if (!restoreAndDeliver(client, file)) return@withLock false
                } finally {
                    // A slow next upload must not hide the previous receipt.
                    changes.update { it + 1 }
                }
            }
            // An add is durable even while this worker owns the lock. Drain new
            // arrivals before releasing it. Never reattempt a held card here.
            files = entries(account).filter { it.extension == "pending" }
        }
        true
    }

    private fun File.holdForRetry() = moveTo(resolveSibling("$nameWithoutExtension.failed"))

    private fun read(file: File): StudyRecord {
        require(file.length() in 1L..STUDY_NOTE_BYTES.toLong())
        val bytes = file.readBytes()
        require(CoreStudyNote.hash(bytes) == file.name.substringBefore('.').substringAfterLast('-'))
        return Json.decodeFromString<StudyRecord>(bytes.decodeToString())
    }

    private suspend fun restoreAndDeliver(client: HttpSyncKvTransport, file: File): Boolean {
        val note = try {
            read(file)
        } catch (_: Exception) {
            // Keep an unreadable item for recovery; healthy items behind it can still upload.
            file.holdForRetry()
            return true
        }
        // A conflict is a confirmed different note. Only a fresh, explicit user retry
        // can request a different ID, and only if the server now allows duplicates.
        note.destination = file.nameWithoutExtension.substringAfter('.', "").ifEmpty { null }
        return deliver(client, file, note, immediate = false)
    }

    private suspend fun deliver(
        client: HttpSyncKvTransport, initial: File, note: StudyRecord, immediate: Boolean,
    ): Boolean {
        var file = initial
        val key = file.name.substringBefore('.')
        try {
            mining.save(client, note) { id ->
                file = file.moveTo(file.resolveSibling("$key.$id.pending"))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (duplicate: DuplicateStudyWord) {
            if (immediate) {
                file.delete()
                throw duplicate
            }
            file.moveTo(file.resolveSibling("$key.conflict"))
            return true
        } catch (_: RejectedStudyWrite) {
            if (immediate) return false
            file.holdForRetry()
            return true
        } catch (_: Exception) {
            return false
        }
        // The submitting batch handles immediate confirmations. Notify delayed
        // deliveries only after a successful removal so retries cannot double-count.
        if (!file.delete()) return false
        if (!immediate && "-batch-" in key) {
            try {
                onQueuedBatchDelivery()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // A local statistics failure cannot invalidate a confirmed write.
            }
        }
        return true
    }
}
