// SPDX-License-Identifier: GPL-2.0-or-later
package moe.sui.booksync

import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import moe.sui.anki.StudyNote as CoreStudyNote
import org.json.JSONArray
import org.json.JSONObject

private const val PREFIX = "study/v1/"
private const val DUPLICATES = "study/v1/duplicates"
private const val EVENT_BYTES = 8192
private val preferenceRevision = AtomicLong()
private val eventKey = Regex("study/v1/events/[a-f0-9-]{36}")
private val noteKey = Regex("study/v1/notes/[a-f0-9]{64}")
private val partKey = Regex("study/v1/data/[a-f0-9]{64}")

/** Only this page's namespace crosses the bridge. No endpoint, token or generic KV access. */
internal class StudyBridge(private val transport: HttpSyncKvTransport, private val account: String) {
    suspend fun run(op: String, key: String, value: String): Any = when (op) {
        "identity" -> account
        "get" -> {
            val max = when {
                key == DUPLICATES -> 5
                key == PREFIX + "new-order" -> 512 * 1024
                key == PREFIX + "manifest" -> 256 * 1024
                partKey.matches(key) -> 1024 * 1024
                noteKey.matches(key) -> CoreStudyNote.MAX
                eventKey.matches(key) -> EVENT_BYTES
                else -> error("Invalid resource")
            }
            transport.getBounded(key, max)?.body?.let {
                if (key == DUPLICATES) it.decodeToString().toBooleanStrict()
                Base64.getEncoder().encodeToString(it)
            } ?: JSONObject.NULL
        }
        "list" -> {
            require(key == PREFIX + "notes/" || key == PREFIX + "events/")
            val result = JSONArray()
            var cursor: String? = null
            do {
                val page = transport.list(
                    prefix = key, since = value.takeIf { it.isNotBlank() }, cursor = cursor, limit = 1000,
                )
                for (row in page.keys) {
                    require(row.key.startsWith(key))
                    result.put(JSONObject().put("key", row.key).put("etag", row.etag)
                        .put("lastModified", row.lastModified))
                }
                val previous = cursor
                cursor = if (page.truncated) requireNotNull(page.nextCursor).also {
                    require(it.isNotEmpty() && (previous == null || it > previous))
                } else null
            } while (cursor != null)
            result
        }
        "put" -> {
            val bytes = value.toByteArray()
            if (key == DUPLICATES) {
                value.toBooleanStrict() // no strings, numbers or JSON objects
                val receipt = transport.put(key, "application/json", bytes)
                verifyStudyWrite(transport, key, bytes, receipt)
                preferenceRevision.incrementAndGet()
            } else {
                require(eventKey.matches(key) && bytes.size <= EVENT_BYTES)
                val event = JSONObject(value)
                require(event.getInt("v") == 1 && event.getString("id") == key.substringAfterLast('/'))
                require(event.getString("type") in setOf("rate", "undo", "suspend", "bury", "settings"))
                check(createOrConfirm(transport, key, bytes, EVENT_BYTES))
            }
            true
        }
        else -> error("Unsupported operation")
    }
}

internal fun studyNoteId(word: String): String {
    require(word.isNotBlank())
    return CoreStudyNote.id(word)
}

@Serializable
internal data class StudyAttachment(val name: String, val mime: String, val data: String)

@Serializable
internal data class StudyRecord(
    val v: Int, val id: String, val created: Long, val deck: String, val model: String,
    val source: String, val word: String, val reading: String, val meaning: String, val sentence: String,
    val fields: Map<String, String>, val media: List<StudyAttachment>,
) {
    // One explicit Add owns one destination, even if its acknowledgement is lost.
    @kotlinx.serialization.Transient
    internal var destination: String? = null
}

internal const val STUDY_PICTURE_BYTES = 512 * 1024
internal const val STUDY_SOUND_BYTES = 640 * 1024
internal const val STUDY_NOTE_BYTES = 2 * 1024 * 1024

internal class DuplicateStudyWord : Exception()
internal class RejectedStudyWrite(cause: HttpSyncException) : Exception(cause)

private suspend fun verifyStudyWrite(
    client: HttpSyncKvTransport, key: String, body: ByteArray, receipt: HttpSyncKvWriteResponse,
) {
    check(receipt.key == key && receipt.size == body.size.toLong())
    if (receipt.etag.removeSurrounding("\"").removePrefix("sha256:") != CoreStudyNote.hash(body)) {
        check(client.getBounded(key, body.size)?.body?.contentEquals(body) == true)
    }
}

// A lost reply can leave a committed event or note on the server. Only an exact replay succeeds.
// Use the shared read limit even if this sender has a smaller cap on new notes.
private suspend fun createOrConfirm(
    client: HttpSyncKvTransport, key: String, body: ByteArray, readLimit: Int,
): Boolean {
    val receipt = try {
        client.putIfUnchanged(key, "application/json", body, expectedEtag = null)
    } catch (error: HttpSyncException) {
        // Only the write itself can reject this card. A failed read, even
        // while confirming a conflict or receipt, leaves delivery uncertain.
        if (error.httpCode in setOf(400, 413, 422)) throw RejectedStudyWrite(error)
        if (error.httpCode != 409 && error.httpCode != 412) throw error
        val existing = client.getBounded(key, readLimit) ?: throw error
        return existing.body.contentEquals(body)
    }
    verifyStudyWrite(client, key, body, receipt)
    return true
}

/** The popup's advisory duplicate check shares one listing per account. Creation is always conditional. */
internal class BookSyncMining {
    private val mutex = Mutex()
    private val saveLock = Mutex()
    private var account: String? = null
    private var expires = 0L
    private var ids = mutableSetOf<String>()
    private var permissionExpiry = 0L
    private var permissionRevision = -1L
    private var allowDuplicates = false

    private suspend fun readPermission(client: HttpSyncKvTransport): Boolean =
        client.getBounded(DUPLICATES, 5)?.body?.decodeToString()?.toBooleanStrict() ?: false

    private suspend fun imported(client: HttpSyncKvTransport): Set<String> =
        client.getBounded("study/v1/known", 8 * 1024 * 1024)?.let { Json.decodeFromString<Set<String>>(it.body.decodeToString()) }.orEmpty()

    suspend fun isDuplicate(client: HttpSyncKvTransport, word: String): Boolean = mutex.withLock {
        val now = System.nanoTime()
        if (account == null || account != client.cacheIdentity || now >= expires) {
            val updated = imported(client).toMutableSet()
            var cursor: String? = null
            val cursors = mutableSetOf<String>()
            do {
                val page = client.list(prefix = NOTE_PREFIX, cursor = cursor)
                page.keys.forEach { updated.add(it.key.removePrefix(NOTE_PREFIX)) }
                cursor = if (page.truncated) requireNotNull(page.nextCursor).also { check(cursors.add(it)) } else null
            } while (cursor != null)
            ids = updated
            permissionRevision = -1L
            account = client.cacheIdentity
            expires = now + 120_000_000_000L
        }
        if (studyNoteId(word) !in ids) return@withLock false
        val revision = preferenceRevision.get()
        if (now >= permissionExpiry || revision != permissionRevision) {
            allowDuplicates = readPermission(client)
            permissionRevision = revision
            permissionExpiry = now + 10_000_000_000L
        }
        !allowDuplicates
    }

    suspend fun save(
        client: HttpSyncKvTransport, note: StudyRecord, beforeUpload: (String) -> Unit = {},
    ) = saveLock.withLock {
        require(note.id == studyNoteId(note.word) && note.v == 1)
        // Always re-read the account preference for a save. The popup cache is advisory.
        val allowed = readPermission(client)
        fun duplicateId() = CoreStudyNote.hash(UUID.randomUUID().toString().toByteArray())
        val destination = note.destination ?: run {
            val exists = note.id in imported(client) ||
                client.getBounded(NOTE_PREFIX + note.id, CoreStudyNote.MAX) != null
            if (exists && !allowed) {
                remember(client, note.id)
                throw DuplicateStudyWord()
            }
            if (exists) duplicateId() else note.id
        }
        suspend fun confirm(id: String): Boolean {
            val key = NOTE_PREFIX + id
            require(noteKey.matches(key))
            val body = Json.encodeToString(note.copy(id = id)).toByteArray()
            require(body.size <= STUDY_NOTE_BYTES)
            // A lost acknowledgement is accepted even if the preference changed afterwards.
            if (id != note.id || note.destination != null) {
                val prior = client.getBounded(key, CoreStudyNote.MAX)
                if (prior != null) return prior.body.contentEquals(body)
            }
            if (!allowed && (id != note.id || (note.destination != null && note.id in imported(client)))) {
                throw DuplicateStudyWord()
            }
            beforeUpload(id)
            note.destination = id
            return createOrConfirm(client, key, body, CoreStudyNote.MAX)
        }
        // Only a confirmed collision on the canonical key permits one new ID.
        // An uncertain write always retries the journaled destination.
        val confirmed = confirm(destination) || (allowed && destination == note.id && confirm(duplicateId()))
        remember(client, note.id)
        if (!confirmed) throw DuplicateStudyWord()
    }

    private suspend fun remember(client: HttpSyncKvTransport, id: String) {
        mutex.withLock { if (account == client.cacheIdentity) ids.add(id) }
    }

    private companion object {
        const val NOTE_PREFIX = "study/v1/notes/"
    }
}
