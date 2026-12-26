package moe.sui.booksync

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.time.Instant
import java.util.UUID

/**
 * A remote metadata index, NOT an acknowledgement that its contents were applied locally.
 * The batch exchange separately remembers successfully reconciled ETags, so failed work is
 * retried even if the next delta is empty. No-change polling is one request independent of
 * library size; the server returns only recent writes instead of every book/chat/payload key.
 * Callers serialize access with the batch exchange mutex and run on its IO dispatcher.
 */
internal open class BookSyncMetadataIndex(
    private val readSnapshot: () -> String,
    private val writeSnapshot: (String) -> Unit,
    private val invalidPagination: () -> HttpSyncException,
    private val now: () -> Long = System::currentTimeMillis,
) {
    @Serializable
    private data class Snapshot(
        val scope: String,
        val fullListedAt: Long,
        val watermark: String?,
        val keys: List<HttpSyncKvKeyMeta>,
    )

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private var loaded = false
    private var cached: Snapshot? = null
    private var restoredAccount: String? = null

    /** The identity saved by the preceding process also identifies pre-account bookmark caches. */
    @Synchronized
    fun restoredAccount(): String? {
        if (!loaded) {
            cached = runCatching { json.decodeFromString<Snapshot>(readSnapshot()) }.getOrNull()
            restoredAccount = cached?.scope
            loaded = true
        }
        return restoredAccount
    }

    suspend fun list(
        transport: HttpSyncKvTransport,
        requireCurrentAccount: suspend () -> Unit = {},
    ): List<HttpSyncKvKeyMeta> {
        requireCurrentAccount()
        val scope = transport.cacheIdentity
        if (scope != null) restoredAccount()
        val saved = cached?.takeIf { scope != null && it.scope == scope }
        val currentTime = now()
        // Application deletion uses metadata tombstones and is visible in deltas. A daily full
        // audit also detects raw DELETEs by legacy/external tools and namespace resets.
        val incremental = saved != null && saved.watermark != null &&
            currentTime >= saved.fullListedAt && currentTime - saved.fullListedAt < FULL_AUDIT_MS
        // Repeat the timestamp boundary to cover servers with second-resolution timestamps.
        val since = if (incremental) runCatching {
            Instant.parse(saved!!.watermark).minusSeconds(1).toString()
        }.getOrNull() else null
        val keys = if (since != null) saved!!.keys.associateBy { it.key }.toMutableMap() else linkedMapOf()
        // For a paginated scan we need a server-time boundary BEFORE scanning. The opaque
        // checkpoint is excluded from reconciliation like the other map keys. One fixed key
        // suffices for all devices: each uses its own PUT response, never the stored body.
        suspend fun checkpoint(): Instant = Instant.parse(transport.put(
            "sync/maps/checkpoint.json", "application/json; charset=utf-8",
            ("\"" + UUID.randomUUID().toString() + "\"").toByteArray(Charsets.UTF_8),
        ).also { requireCurrentAccount() }.lastModified)
        var scanBoundary = if (scope != null && since == null) checkpoint() else null
        var cursor: String? = null
        val cursors = mutableSetOf<String>()
        var firstPageStamp: Instant? = null
        do {
            val page = transport.list(since = since, cursor = cursor, limit = 2_000)
            requireCurrentAccount()
            if (cursor == null && page.truncated && scanBoundary == null && scope != null) {
                // Restart after establishing a boundary. Writes to a key passed on a later
                // page will be newer than it and therefore remain visible on the next poll.
                scanBoundary = checkpoint()
                continue
            }
            // Advance only to a timestamp observed in the FIRST page. A write into an already
            // scanned key during later pages must remain newer than our next polling floor.
            if (cursor == null) {
                firstPageStamp = page.keys.mapNotNull { runCatching { Instant.parse(it.lastModified) }.getOrNull() }.maxOrNull()
            }
            page.keys.forEach { keys[it.key] = it }
            if (!page.truncated) break
            cursor = page.nextCursor?.takeIf { cursors.add(it) }
                ?: throw invalidPagination()
        } while (true)
        val result = keys.values.toList()
        if (scope != null) {
            val previousStamp = if (since != null) runCatching { Instant.parse(saved!!.watermark) }.getOrNull() else null
            val watermark = listOfNotNull(previousStamp, scanBoundary ?: firstPageStamp).maxOrNull()?.toString()
            val snapshot = Snapshot(scope, if (since != null) saved!!.fullListedAt else currentTime, watermark, result)
            if (snapshot != cached) {
                writeSnapshot(json.encodeToString(Snapshot.serializer(), snapshot))
                cached = snapshot
            }
        }
        return result
    }

    private companion object {
        const val FULL_AUDIT_MS = 24 * 60 * 60 * 1_000L
    }
}
