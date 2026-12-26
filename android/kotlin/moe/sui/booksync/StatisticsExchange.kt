package moe.sui.booksync

import java.io.File
import java.security.MessageDigest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** `books/{syncId}/statistics`: the shared per-day reading statistics (`statistics.json`). */
internal fun statisticsKey(syncId: String): String = "books/$syncId/statistics"

/** `books/{syncId}/manga_statistics`: per-day OCR characters read for a manga (`manga_statistics.json`). */
internal fun mangaStatisticsKey(syncId: String): String = "books/$syncId/manga_statistics"

/** A day is ~250 bytes, so this allows tens of years of daily reading before a blob is refused. */
internal const val MAX_STATISTICS_BLOB_BYTES: Int = 4 * 1024 * 1024

/** A merge of two valid histories can exceed what peers can read. Reject it before
 * replacing the last readable copy or advancing the local publication stamp. */
internal suspend fun HttpSyncKvTransport.putStatistics(
    key: String,
    body: ByteArray,
    maxBytes: Int = MAX_STATISTICS_BLOB_BYTES,
): HttpSyncKvWriteResponse {
    if (body.size > maxBytes) throw StatisticsDataException("Statistics at $key exceed the $maxBytes-byte limit.")
    return put(key, StatisticsExchange.JSON_CONTENT_TYPE, body)
}

@Serializable
data class HttpSyncStatisticsBlob(
    val version: Int = 2,
    val syncId: String = "",
    val entries: List<ReadingStatistics> = emptyList(),
) {
    companion object {
        const val SUPPORTED_VERSION: Int = 2
    }
}

@Serializable
data class HttpSyncMangaStatisticsBlob(
    val version: Int = 2,
    val syncId: String = "",
    val entries: List<MangaTextStatistic> = emptyList(),
) {
    companion object {
        const val SUPPORTED_VERSION: Int = 2
    }
}

enum class StatisticsSyncKind {
    Reading,
    MangaText;

    fun key(syncId: String): String = when (this) {
        Reading -> statisticsKey(syncId)
        MangaText -> mangaStatisticsKey(syncId)
    }
}

/** What the caller knows about the remote key before the exchange. */
sealed interface StatisticsRemoteListing {
    /** The key was in the listing with this body size and (when the listing carries it) modification stamp. */
    data class Listed(
        val size: Int,
        val lastModified: String? = null,
        val remoteEtag: String? = null,
    ) : StatisticsRemoteListing

    /** The listing did not contain the key. */
    data object Absent : StatisticsRemoteListing

    /** No listing was taken (the reader's push path); the key is fetched if local data changed. */
    data object Unknown : StatisticsRemoteListing
}

data class StatisticsSyncOutcome(val downloaded: Boolean, val uploaded: Boolean) {
    companion object {
        val NONE = StatisticsSyncOutcome(downloaded = false, uploaded = false)
    }
}

@Serializable
internal data class StatisticsSyncStateEntry(
    val localSha256: String,
    val remoteSize: Int,
    /** The server's stamp for the body we last read or wrote; a same-size edit elsewhere changes it. */
    val remoteLastModified: String? = null,
    /** Content identity also distinguishes same-size writes within one server timestamp tick. */
    val remoteEtag: String? = null,
)

@Serializable
internal data class StatisticsSyncState(
    val reading: StatisticsSyncStateEntry? = null,
    val mangaText: StatisticsSyncStateEntry? = null,
)

/** A statistics body this build cannot use. */
internal open class StatisticsDataException(message: String) : Exception(message)

/** Written by a newer app version, or gone from the server: skipped quietly and checked again later. */
internal class StatisticsSkippedException(message: String) : StatisticsDataException(message)

/**
 * Two-way merge of a book's statistics with the server, per day and device: the union of
 * (day, device) entries, and for one both sides know, the entry with the newest modification
 * stamp. That is the same rule the sidecars apply on every write, so the exchange is idempotent
 * and converges from any interleaving without revision counters. Entries without a device
 * (older clients) form their own bucket and are never re-attributed by the exchange.
 *
 * The exchange is `read remote -> merge -> save locally if new -> PUT if the server lacks
 * something`. A per-book state file remembers the sha of the local body and the size of the
 * remote body after the last exchange; when neither changed, the book costs no request, which
 * keeps a converged library at exactly one listing per sync.
 */
internal class StatisticsExchange(
    private val loadReading: suspend (File) -> List<ReadingStatistics>,
    private val saveReading: suspend (File, List<ReadingStatistics>) -> Unit,
    private val loadManga: suspend (File) -> List<MangaTextStatistic>,
    private val saveManga: suspend (File, List<MangaTextStatistic>) -> Unit,
    private val mergeReading: (List<ReadingStatistics>, Boolean) -> List<ReadingStatistics>,
    private val mergeManga: (List<MangaTextStatistic>, Boolean) -> List<MangaTextStatistic>,
    private val entryKey: (String, String?) -> String,
    private val loadState: (File) -> StatisticsSyncState,
    private val updateState: suspend (File, (StatisticsSyncState) -> StatisticsSyncState) -> Unit,
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    suspend fun sync(
        transport: HttpSyncKvTransport,
        bookRoot: File,
        syncId: String,
        kind: StatisticsSyncKind,
        remote: StatisticsRemoteListing,
    ): StatisticsSyncOutcome {
        val key = kind.key(syncId)
        return when (kind) {
            StatisticsSyncKind.Reading -> exchange(
                transport = transport,
                bookRoot = bookRoot,
                key = key,
                remote = remote,
                loadLocal = { loadReading(bookRoot) },
                saveLocal = { saveReading(bookRoot, it) },
                merge = { mergeReading(it, false) },
                entryKey = { entryKey(it.dateKey, it.deviceId) },
                mergeConflicts = { mergeReading(it, true) },
                encode = { entries -> readingBody(syncId, entries) },
                decode = { body ->
                    val blob = json.decodeFromString(HttpSyncStatisticsBlob.serializer(), body)
                    if (blob.version > HttpSyncStatisticsBlob.SUPPORTED_VERSION) {
                        throw StatisticsSkippedException("Statistics at $key: written by a newer version (${blob.version}).")
                    }
                    blob.entries
                },
                readState = { it.reading },
                writeState = { state, entry -> state.copy(reading = entry) },
            )
            StatisticsSyncKind.MangaText -> exchange(
                transport = transport,
                bookRoot = bookRoot,
                key = key,
                remote = remote,
                loadLocal = { loadManga(bookRoot) },
                saveLocal = { saveManga(bookRoot, it) },
                merge = { mergeManga(it, false) },
                entryKey = { entryKey(it.dateKey, it.deviceId) },
                mergeConflicts = { mergeManga(it, true) },
                encode = { entries -> mangaBody(syncId, entries) },
                decode = { body ->
                    val blob = json.decodeFromString(HttpSyncMangaStatisticsBlob.serializer(), body)
                    if (blob.version > HttpSyncMangaStatisticsBlob.SUPPORTED_VERSION) {
                        throw StatisticsSkippedException("Manga statistics at $key: written by a newer version (${blob.version}).")
                    }
                    blob.entries
                },
                readState = { it.mangaText },
                writeState = { state, entry -> state.copy(mangaText = entry) },
            )
        }
    }

    fun readingBody(syncId: String, entries: List<ReadingStatistics>): String =
        json.encodeToString(HttpSyncStatisticsBlob.serializer(), HttpSyncStatisticsBlob(syncId = syncId, entries = entries))

    fun mangaBody(syncId: String, entries: List<MangaTextStatistic>): String =
        json.encodeToString(HttpSyncMangaStatisticsBlob.serializer(), HttpSyncMangaStatisticsBlob(syncId = syncId, entries = entries))

    private suspend fun <T> exchange(
        transport: HttpSyncKvTransport,
        bookRoot: File,
        key: String,
        remote: StatisticsRemoteListing,
        loadLocal: suspend () -> List<T>,
        saveLocal: suspend (List<T>) -> Unit,
        merge: (List<T>) -> List<T>,
        /** Sort key: day plus device, so bodies are byte-identical on every device. */
        entryKey: (T) -> String,
        mergeConflicts: (List<T>) -> List<T>,
        encode: (List<T>) -> String,
        decode: (String) -> List<T>,
        readState: (StatisticsSyncState) -> StatisticsSyncStateEntry?,
        writeState: (StatisticsSyncState, StatisticsSyncStateEntry) -> StatisticsSyncState,
    ): StatisticsSyncOutcome {
        val local = merge(loadLocal()).sortedBy(entryKey)
        val localBody = encode(local)
        val localSha = sha256(localBody)
        val state = loadState(bookRoot)
        val last = readState(state)
        val unchangedLocally = last != null && last.localSha256 == localSha
        when (remote) {
            is StatisticsRemoteListing.Listed -> {
                val sameStamp = remote.lastModified == null || last?.remoteLastModified == remote.lastModified
                // Older state files have no ETag: revalidate the applied body even if its
                // size and timestamp happen to match. The content proof below can avoid a GET.
                val sameEtag = remote.remoteEtag == null || last?.remoteEtag == remote.remoteEtag
                if (unchangedLocally && last.remoteSize == remote.size && sameStamp && sameEtag) return StatisticsSyncOutcome.NONE
                // A content-addressed ETag can prove the canonical local bytes already match
                // the server. Upgrade the validator without downloading unchanged histories;
                // opaque ETags and changed bodies still take the normal GET + merge path.
                if (remote.remoteEtag == "sha256:$localSha" &&
                    remote.size == localBody.toByteArray(Charsets.UTF_8).size
                ) {
                    updateState(bookRoot) { current ->
                        writeState(current, StatisticsSyncStateEntry(
                            localSha256 = localSha, remoteSize = remote.size,
                            remoteLastModified = remote.lastModified, remoteEtag = remote.remoteEtag,
                        ))
                    }
                    return StatisticsSyncOutcome.NONE
                }
            }
            // Nothing local and never exchanged: there is nothing to push, and a reconcile with a
            // listing pulls remote days, so the reader path must not fetch on every save.
            StatisticsRemoteListing.Unknown -> if (unchangedLocally || (last == null && local.isEmpty())) return StatisticsSyncOutcome.NONE
            // Absence is a listing snapshot, not a write lock. Another device can create
            // this key before our upload, so nonempty local data still gets a fresh merge.
            StatisticsRemoteListing.Absent -> if (local.isEmpty()) return StatisticsSyncOutcome.NONE
        }
        val fetched = transport.getBounded(key, MAX_STATISTICS_BLOB_BYTES)
        if (fetched == null) {
            // Listed but gone (deleted on the server, or the listing is out of date): with
            // nothing here to put back, there is nothing to do until the key reappears.
            if (remote is StatisticsRemoteListing.Listed && local.isEmpty()) {
                throw StatisticsSkippedException("Statistics at $key are no longer on the server.")
            }
            return uploadWhole(transport, bookRoot, key, local, localBody, localSha, writeState)
        }
        val remoteEntries = try {
            merge(decode(fetched.body.toString(Charsets.UTF_8))).sortedBy(entryKey)
        } catch (error: HttpSyncException) {
            throw error
        } catch (error: StatisticsSkippedException) {
            throw error
        } catch (error: Exception) {
            throw HttpSyncException("Statistics at $key: malformed JSON (${error.message ?: error.javaClass.simpleName})")
        }
        val merged = mergeConflicts(local + remoteEntries).sortedBy(entryKey)
        val downloaded = merged != local
        if (downloaded) {
            // This file also distinguishes imported legacy rows from this device's own
            // pre-device history. Establish it before saveLocal notifies statistics readers,
            // including when the following upload fails or the caller is cancelled.
            updateState(bookRoot) { it }
            saveLocal(merged)
        }
        val uploaded = merged != remoteEntries
        val mergedBody = encode(merged)
        val remoteSize: Int
        val remoteStamp: String?
        val remoteEtag: String?
        if (uploaded) {
            val bytes = mergedBody.toByteArray(Charsets.UTF_8)
            val written = transport.putStatistics(key, bytes)
            remoteStamp = written.lastModified
            remoteEtag = written.etag
            remoteSize = bytes.size
        } else {
            remoteSize = fetched.body.size
            remoteStamp = fetched.lastModified
            remoteEtag = fetched.etag
        }
        updateState(bookRoot) { current ->
            writeState(current, StatisticsSyncStateEntry(
                localSha256 = sha256(mergedBody), remoteSize = remoteSize,
                remoteLastModified = remoteStamp, remoteEtag = remoteEtag,
            ))
        }
        return StatisticsSyncOutcome(downloaded = downloaded, uploaded = uploaded)
    }

    private suspend fun <T> uploadWhole(
        transport: HttpSyncKvTransport,
        bookRoot: File,
        key: String,
        local: List<T>,
        localBody: String,
        localSha: String,
        writeState: (StatisticsSyncState, StatisticsSyncStateEntry) -> StatisticsSyncState,
    ): StatisticsSyncOutcome {
        if (local.isEmpty()) return StatisticsSyncOutcome.NONE
        val bytes = localBody.toByteArray(Charsets.UTF_8)
        val written = transport.putStatistics(key, bytes)
        updateState(bookRoot) { current ->
            writeState(current, StatisticsSyncStateEntry(
                localSha256 = localSha, remoteSize = bytes.size,
                remoteLastModified = written.lastModified, remoteEtag = written.etag,
            ))
        }
        return StatisticsSyncOutcome(downloaded = false, uploaded = true)
    }

    companion object {
        const val JSON_CONTENT_TYPE = "application/json; charset=utf-8"

        fun sha256(text: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest(text.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
    }
}
