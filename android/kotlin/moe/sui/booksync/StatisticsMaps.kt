package moe.sui.booksync

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import moe.sui.booksync.StatisticsExchange.Companion.JSON_CONTENT_TYPE

/**
 * Per-device statistics live under the map prefix. Every installed build (0.11.15+) skips
 * `sync/maps/` keys it does not know when it looks for changes, so these keys never make an
 * older device run a full reconcile.
 */
internal const val STATISTICS_SHARD_PREFIX: String = "sync/maps/stats/"
private const val PREFERENCES_FILE_NAME = "settings.json"
private val SHARD_MONTH = Regex("^\\d{4}-\\d{2}$")

/** `sync/maps/stats/{deviceId}/{yyyy-MM}.json`: one device's own statistics for one month. */
internal fun statisticsShardKey(deviceId: String, month: String): String =
    "$STATISTICS_SHARD_PREFIX$deviceId/$month.json"

/** `sync/maps/stats/{deviceId}/settings.json`: the streak goal and day reset that device last chose. */
internal fun statisticsPreferencesKey(deviceId: String): String =
    "$STATISTICS_SHARD_PREFIX$deviceId/$PREFERENCES_FILE_NAME"

internal sealed interface StatisticsLaneKey {
    val deviceId: String

    data class Shard(override val deviceId: String, val month: String) : StatisticsLaneKey
    data class Preferences(override val deviceId: String) : StatisticsLaneKey
}

internal fun parseStatisticsLaneKey(key: String): StatisticsLaneKey? {
    if (!key.startsWith(STATISTICS_SHARD_PREFIX)) return null
    val parts = key.removePrefix(STATISTICS_SHARD_PREFIX).split('/')
    if (parts.size != 2 || !isUsableDeviceId(parts[0])) return null
    val (deviceId, file) = parts
    if (file == PREFERENCES_FILE_NAME) return StatisticsLaneKey.Preferences(deviceId)
    val month = file.removeSuffix(".json").takeIf { file.endsWith(".json") && SHARD_MONTH.matches(it) }
        ?: return null
    return StatisticsLaneKey.Shard(deviceId, month)
}

internal fun isUsableDeviceId(deviceId: String): Boolean = isValidSyncId(deviceId) && deviceId.trim('.').isNotEmpty()

/**
 * One device's own reading for one month, every book. Only that device ever writes the key, so
 * a plain PUT can never drop another device's days — the generic KV store has no
 * compare-and-swap, and this is how statistics stay correct without one.
 */
@Serializable
data class HttpSyncStatisticsShard(
    val version: Int = SUPPORTED_VERSION,
    val deviceId: String = "",
    val month: String = "",
    /** By sync id, so a day survives the book being renamed, re-imported, deleted or never downloaded. */
    val books: Map<String, HttpSyncStatisticsShardBook> = emptyMap(),
) {
    companion object {
        const val SUPPORTED_VERSION: Int = 1
    }
}

@Serializable
data class HttpSyncStatisticsShardBook(
    val title: String? = null,
    val contentType: ContentType? = null,
    val reading: List<ReadingStatistics> = emptyList(),
    val mangaText: List<MangaTextStatistic> = emptyList(),
)

/** The streak goal and day reset a device chose; the newest choice of any device applies everywhere. */
@Serializable
data class HttpSyncStatisticsPreferences(
    val version: Int = 1,
    val streakMinimumMinutes: Int,
    val dayResetHour: Int,
    /** Epoch milliseconds of the choice; 1 marks a value chosen before choices were synced. */
    val updatedAt: Long,
    /** The IANA zone reading days are counted in; absent from builds before it was chosen. */
    val timeZone: String? = null,
    val goalHistory: String = "",
)

/** Book Sync reading history, per-device monthly shards and streak preferences. */
internal object StatisticsMaps {
    private const val MAX_METADATA_BYTES: Int = 64 * 1024
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    data class LegacyKeys(
        val reading: HttpSyncKvKeyMeta? = null,
        val manga: HttpSyncKvKeyMeta? = null,
        val metadata: HttpSyncKvKeyMeta? = null,
        val epubManifest: HttpSyncKvKeyMeta? = null,
        val payloadManifest: HttpSyncKvKeyMeta? = null,
    ) {
        val statistics: List<HttpSyncKvKeyMeta> get() = listOfNotNull(reading, manga)
    }

    fun legacyKeys(listing: List<HttpSyncKvKeyMeta>): Map<String, LegacyKeys> {
        val keys = mutableMapOf<String, LegacyKeys>()
        for (meta in listing) {
            val parts = meta.key.split('/')
            if (parts.size != 3 || parts[0] != "books" || !isValidSyncId(parts[1])) continue
            val current = keys[parts[1]] ?: LegacyKeys()
            keys[parts[1]] = when (parts[2]) {
                "statistics" -> current.copy(reading = meta)
                "manga_statistics" -> current.copy(manga = meta)
                "metadata" -> current.copy(metadata = meta)
                "epub.manifest" -> current.copy(epubManifest = meta)
                "payload.manifest" -> current.copy(payloadManifest = meta)
                else -> continue
            }
        }
        return keys
    }

    /**
     * Title and type of a book known only from the server. The listing usually tells the type
     * (OCR statistics or a manifest), and the days carry the title; the book's metadata is
     * fetched only when the type is still open.
     */
    suspend fun describeRemoteBook(transport: HttpSyncKvTransport, remote: LegacyKeys?): Pair<String?, ContentType?> {
        val listedType = when {
            remote?.manga != null -> ContentType.Mokuro
            remote?.epubManifest != null -> ContentType.Epub
            else -> null
        }
        val metadata = remote?.metadata
        if (listedType != null || metadata == null) return null to listedType
        val blob = try {
            transport.getBounded(metadata.key, MAX_METADATA_BYTES)?.let {
                json.decodeFromString(HttpSyncMetadataBlob.serializer(), it.body.toString(Charsets.UTF_8))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        return blob?.title?.takeIf { it.isNotBlank() } to blob?.contentType?.toLocal()
    }

    private fun decodeShard(key: String, parsed: StatisticsLaneKey.Shard, body: ByteArray): HttpSyncStatisticsShard {
        val version = runCatching {
            json.decodeFromString(VersionProbe.serializer(), body.toString(Charsets.UTF_8)).version
        }.getOrNull()
        if (version != null && version > HttpSyncStatisticsShard.SUPPORTED_VERSION) {
            throw StatisticsSkippedException("Statistics at $key: written by a newer version ($version).")
        }
        val shard = try {
            json.decodeFromString(HttpSyncStatisticsShard.serializer(), body.toString(Charsets.UTF_8))
        } catch (error: Exception) {
            throw StatisticsDataException("Statistics at $key: malformed JSON (${error.message ?: error.javaClass.simpleName})")
        }
        if (shard.deviceId != parsed.deviceId || shard.month != parsed.month) {
            throw StatisticsDataException("Statistics at $key: written for another device or month.")
        }
        return shard
    }

    @Serializable
    private data class VersionProbe(val version: Int = 1)

    fun listed(meta: HttpSyncKvKeyMeta?): StatisticsRemoteListing {
        if (meta == null) return StatisticsRemoteListing.Absent
        checkSize(meta)
        return StatisticsRemoteListing.Listed(meta.size.toInt(), meta.lastModified, meta.etag)
    }

    private fun checkSize(meta: HttpSyncKvKeyMeta) {
        if (meta.size > MAX_STATISTICS_BLOB_BYTES) {
            throw StatisticsDataException("Statistics at ${meta.key} exceed the $MAX_STATISTICS_BLOB_BYTES-byte limit.")
        }
    }

    suspend fun fetchShard(
        transport: HttpSyncKvTransport,
        meta: HttpSyncKvKeyMeta,
        key: StatisticsLaneKey.Shard,
    ): Pair<HttpSyncKvFetched, HttpSyncStatisticsShard> {
        checkSize(meta)
        val fetched = transport.getBounded(meta.key, MAX_STATISTICS_BLOB_BYTES)
            ?: throw StatisticsSkippedException("Statistics at ${meta.key} are no longer on the server.")
        val shard = decodeShard(meta.key, key, fetched.body)
        return fetched to shard
    }

    suspend fun fetchPreferences(
        transport: HttpSyncKvTransport,
        meta: HttpSyncKvKeyMeta,
    ): Pair<HttpSyncKvFetched, HttpSyncStatisticsPreferences> {
        val fetched = transport.getBounded(meta.key, MAX_METADATA_BYTES)
            ?: throw StatisticsSkippedException("Settings at ${meta.key} are no longer on the server.")
        val text = fetched.body.toString(Charsets.UTF_8)
        val version = runCatching { json.decodeFromString(VersionProbe.serializer(), text).version }.getOrNull()
        if (version != null && version > 1) throw StatisticsSkippedException("Settings at ${meta.key}: written by a newer version.")
        val value = try {
            json.decodeFromString(HttpSyncStatisticsPreferences.serializer(), text)
        } catch (error: Exception) {
            throw StatisticsDataException("Settings at ${meta.key}: malformed JSON (${error.message ?: error.javaClass.simpleName})")
        }
        return fetched to value
    }

    fun encodeMonth(deviceId: String, month: String, byBook: Map<String, HttpSyncStatisticsShardBook>): ByteArray =
        json.encodeToString(
            HttpSyncStatisticsShard.serializer(),
            HttpSyncStatisticsShard(deviceId = deviceId, month = month, books = byBook.toSortedMap()),
        ).toByteArray(Charsets.UTF_8)

    suspend fun publishMonth(transport: HttpSyncKvTransport, deviceId: String, month: String, body: ByteArray) =
        transport.put(statisticsShardKey(deviceId, month), JSON_CONTENT_TYPE, body)

    suspend fun publishPreferences(
        transport: HttpSyncKvTransport,
        deviceId: String,
        value: HttpSyncStatisticsPreferences,
    ): Pair<HttpSyncKvWriteResponse, ByteArray> {
        val body = json.encodeToString(HttpSyncStatisticsPreferences.serializer(), value).toByteArray(Charsets.UTF_8)
        return transport.put(statisticsPreferencesKey(deviceId), JSON_CONTENT_TYPE, body) to body
    }
}
