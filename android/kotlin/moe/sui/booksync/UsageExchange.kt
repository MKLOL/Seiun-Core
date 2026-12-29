package moe.sui.booksync

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.time.ZoneId
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * `sync/maps/usage/{deviceId}/{yyyy-MM-dd}.ndjson.gz`: one device's usage log for one of its
 * calendar days; once that month is over, `…/{yyyy-MM}.ndjson.gz` also holds the whole month.
 */
internal const val USAGE_PREFIX: String = "sync/maps/usage/"
private const val USAGE_SUFFIX = ".ndjson.gz"
private val USAGE_DAY = Regex("^\\d{4}-\\d{2}-\\d{2}$")
private val USAGE_MONTH = Regex("^\\d{4}-\\d{2}$")

internal fun usageDayKey(deviceId: String, date: LocalDate): String = "$USAGE_PREFIX$deviceId/$date$USAGE_SUFFIX"

internal fun usageMonthKey(deviceId: String, month: YearMonth): String = "$USAGE_PREFIX$deviceId/$month$USAGE_SUFFIX"

/** One device's day ([date]) or, for a month that is over, its whole [month]. */
internal data class UsageSyncKey(val deviceId: String, val date: LocalDate?, val month: YearMonth)

internal fun parseUsageKey(key: String): UsageSyncKey? {
    if (!key.startsWith(USAGE_PREFIX) || !key.endsWith(USAGE_SUFFIX)) return null
    val parts = key.removePrefix(USAGE_PREFIX).removeSuffix(USAGE_SUFFIX).split('/')
    if (parts.size != 2 || !isValidSyncId(parts[0]) || parts[0].trim('.').isEmpty()) return null
    return when {
        USAGE_DAY.matches(parts[1]) -> runCatching { LocalDate.parse(parts[1]) }.getOrNull()
            ?.let { UsageSyncKey(parts[0], it, YearMonth.from(it)) }
        USAGE_MONTH.matches(parts[1]) -> runCatching { YearMonth.parse(parts[1]) }.getOrNull()
            ?.let { UsageSyncKey(parts[0], null, it) }
        else -> null
    }
}

data class UsageDay(val date: LocalDate, val stamp: String)

/**
 * Sends this device's usage log (lookups, bubbles, translations, reading spans) and keeps every
 * other device's, so Today, the timeline and the lookup trends count every device. Each device
 * writes only its own keys, one per day of the current month, then one per finished month.
 * Book Sync cannot atomically check the month and day versions on DELETE. Keep those daily
 * backups because even a fresh listing can change before deletion. Today's file goes up at most every
 * [PUSH_INTERVAL_MS] while it keeps changing, and at once on a flush; other devices' files are
 * fetched whenever their ETag changes.
 */
open class UsageExchange(
    private val ownDays: suspend () -> List<UsageDay>,
    private val snapshotDays: suspend (List<UsageDay>) -> Pair<String, ByteArray>,
    /** Adds the lines the day's file lacks. Creates the file even without lines, so [ownDays] lists it. */
    private val mergeOwnDay: suspend (LocalDate, String) -> Unit,
    private val storeDeviceDay: suspend (String, LocalDate, String) -> Unit,
    private val clearDeviceDays: suspend () -> Unit,
    private val usageInstantZone: (timeZone: String?, offset: String?) -> ZoneId,
    private val readIndex: () -> String,
    private val hasIndex: () -> Boolean,
    private val saveIndexText: (String) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
    private val today: () -> LocalDate = { LocalDate.now() },
    /** What [storeDeviceDay] keeps for another device's day, or null when there is none. */
    private val readDeviceDay: suspend (String, LocalDate) -> ByteArray? = { _, _ -> null },
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    /** Key -> the ETag that failed (null for this device's own writes), when to retry, attempts. */
    private val failures = ConcurrentHashMap<String, Failure>()

    /** A failed key stays visible on the statistics screen during its retry pause. */
    val pendingError: Exception? get() = failures.values.firstNotNullOfOrNull { it.error }

    @Volatile private var lastPushAtMillis = 0L
    @Volatile private var cached: Index? = null

    private data class Failure(val etag: String?, val retryAtMillis: Long, val attempts: Int, val error: Exception?)

    @Serializable
    private data class Index(
        val scope: String = "",
        /** Other devices' keys -> the ETag stored here. */
        val applied: Map<String, String> = emptyMap(),
        /** This device's keys -> the server ETag of a body it wrote or merged. */
        val published: Map<String, String> = emptyMap(),
        /** This device's keys -> the stamp of the day files last sent under them. */
        val sentStamps: Map<String, String> = emptyMap(),
    )

    /** What this device sends under one key: a day of the current month, or a whole month that is over. */
    private class OwnUpload(val key: String, val days: List<UsageDay>, val finished: Boolean) {
        val stamp: String = days.joinToString("|") { it.stamp }
    }

    /** Whether [run] has work: another device's day changed, or one of this device's needs sending. */
    suspend fun needsRun(transport: HttpSyncKvTransport, listing: List<HttpSyncKvKeyMeta>, deviceId: String): Boolean {
        val index = loadIndex(transport)
        val listed = usageKeys(listing)
        val local = ownDays()
        val localKeys = localKeys(deviceId, local)
        for ((key, meta) in listed) {
            val parsed = parseUsageKey(key) ?: continue
            if (blocked(key, meta.etag)) continue
            if (parsed.deviceId != deviceId) {
                if (index.applied[key] != meta.etag) return true
                continue
            }
            if (index.published[key] != meta.etag || key !in localKeys) return true
        }
        val units = ownUnits(deviceId, local)
        // Nothing is left to retry for a key deleted from the server, and no [run] may follow to say so.
        failures.keys.retainAll(listed.keys + units.map { it.key })
        val pushDue = now() - lastPushAtMillis >= PUSH_INTERVAL_MS
        for (unit in units) {
            if (blocked(unit.key, null) || blocked(unit.key, listed[unit.key]?.etag)) continue
            if ((index.sentStamps[unit.key] != unit.stamp || unit.key !in listed) && (unit.finished || pushDue)) return true
        }
        return false
    }

    /** Merges other devices' changed days and sends this device's ([flush]: today's too, at once). */
    suspend fun run(
        transport: HttpSyncKvTransport,
        listing: List<HttpSyncKvKeyMeta>,
        deviceId: String,
        flush: Boolean,
        retryFailed: Boolean,
    ): List<String> {
        var index = loadIndex(transport)
        val errors = mutableListOf<String>()
        val listed = usageKeys(listing)
        val local = ownDays()
        val localKeys = localKeys(deviceId, local)
        var mergedOwn = false
        fun skipped(key: String, etag: String?) = !retryFailed && blocked(key, etag)
        var reads = 0
        // Without a connection every other key would only wait for its own timeout.
        var cutOff = false

        // 1. Other devices' days and months, and this device's own when the server holds a copy
        //    this install never merged (a reinstall): store or merge what changed.
        //    YYYY-MM-DD sorts before YYYY-MM.ndjson.gz. Restore retained days first even
        //    when a queued listing is out of order, so the month can match undated events.
        for ((key, meta) in listed.entries.sortedBy { it.key }) {
            val parsed = parseUsageKey(key) ?: continue
            val own = parsed.deviceId == deviceId
            val known = if (own) index.published[key] else index.applied[key]
            if (known == meta.etag && (!own || key in localKeys)) continue
            if (skipped(key, meta.etag)) continue
            // A long first pass can be stopped or killed. The next one continues from here.
            if (reads > 0 && reads % READS_PER_CHECKPOINT == 0) saveIndex(index)
            reads++
            try {
                if (meta.size > MAX_GZIP_BYTES) throw HttpSyncException("Usage at $key exceeds $MAX_GZIP_BYTES bytes.")
                val fetched = transport.getBounded(key, MAX_GZIP_BYTES)
                if (fetched == null) {
                    // Gone since the listing: paused quietly until the key changes or the pause ends.
                    pause(key, meta.etag)
                    continue
                }
                val month = usageMonthKey(parsed.deviceId, parsed.month)
                val days = decodeDays(fetched, parsed, own, monthStored = month in (if (own) index.published else index.applied))
                if (own) {
                    days.forEach { (date, lines) -> mergeOwnDay(date, lines) }
                    // A month without events names no day. Without a local file it is missing on every pass.
                    if (days.isEmpty() && key !in localKeys) mergeOwnDay(parsed.month.atDay(1), "")
                    mergedOwn = true
                    index = index.copy(
                        published = index.published + (key to fetched.etag),
                        // A replaced server copy may omit lines already present locally.
                        sentStamps = index.sentStamps - key,
                    )
                } else {
                    days.forEach { (date, lines) -> storeDeviceDay(parsed.deviceId, date, lines) }
                    index = index.copy(applied = index.applied + (key to fetched.etag))
                }
                failures.remove(key)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                fail(key, meta.etag, errors, error)
                cutOff = (error as? HttpSyncException)?.stopsEveryRequest == true
                if (cutOff) break
            }
        }

        // 2. This device's own days: past ones whenever they changed, today's on the push cadence.
        val pushDue = flush || now() - lastPushAtMillis >= PUSH_INTERVAL_MS
        var pushed = false
        val units = ownUnits(deviceId, if (mergedOwn) ownDays() else local)
        for (unit in units) {
            if (cutOff) break
            if (!unit.finished && !pushDue) continue
            val onServer = listed[unit.key]
            if (onServer != null && index.published[unit.key] != onServer.etag) continue
            if (skipped(unit.key, null) || skipped(unit.key, onServer?.etag)) continue
            if (onServer != null && index.sentStamps[unit.key] == unit.stamp) continue
            try {
                val (stamp, etag, written) = publish(transport, unit)
                if (written) pushed = true
                index = index.copy(
                    published = index.published + (unit.key to etag),
                    sentStamps = index.sentStamps + (unit.key to stamp),
                )
                failures.remove(unit.key)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                fail(unit.key, null, errors, error)
                cutOff = (error as? HttpSyncException)?.stopsEveryRequest == true
            }
        }

        val live = listed.keys + units.map { it.key }
        failures.keys.retainAll(live)
        index = index.copy(
            applied = index.applied.filterKeys { it in live },
            published = index.published.filterKeys { it in live },
            sentStamps = index.sentStamps.filterKeys { it in live },
        )
        if (pushed) lastPushAtMillis = now()
        saveIndex(index)
        return errors
    }

    private data class Publication(val stamp: String, val etag: String, val written: Boolean)

    private suspend fun publish(transport: HttpSyncKvTransport, unit: OwnUpload): Publication {
        val key = unit.key
        val parsed = checkNotNull(parseUsageKey(key))
        var days = unit.days
        var attempts = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            // A queued listing can predate a new key, and a local file can have been shortened.
            // Merge the actual target and guard the write with the version of these exact bytes.
            val current = transport.getBounded(key, MAX_GZIP_BYTES)
            val restored = current?.let {
                if (it.etag.isBlank()) throw HttpSyncException("Missing Book Sync ETag for $key.")
                decodeDays(it, parsed, own = true, monthStored = false)
            }.orEmpty()
            restored.forEach { (date, lines) -> mergeOwnDay(date, lines) }
            if (restored.keys.any { date -> days.none { it.date == date } }) {
                // A competing monthly snapshot may add entire days. Keep them across retries.
                days = ownDays().filter { YearMonth.from(it.date) == parsed.month }
                check(days.map { it.date }.containsAll(restored.keys))
            }
            val (stamp, bytes) = snapshotDays(days)
            if (bytes.size > MAX_TEXT_BYTES) throw HttpSyncException("Usage at $key exceeds $MAX_TEXT_BYTES bytes.")
            val body = gzip(bytes)
            if (body.size > MAX_GZIP_BYTES) throw HttpSyncException("Compressed usage at $key exceeds $MAX_GZIP_BYTES bytes.")
            val covered = current?.takeIf { it.body.contentEquals(body) || sameEvents(restored.values, bytes) }
            currentCoroutineContext().ensureActive()
            if (covered != null) {
                return Publication(stamp, covered.etag, written = false)
            }
            attempts++
            val written = try {
                transport.putIfUnchanged(key, GZIP_CONTENT_TYPE, body, current?.etag)
            } catch (error: HttpSyncException) {
                if (error.httpCode != 412 || attempts >= MAX_WRITE_ATTEMPTS) throw error
                continue
            }
            if (written.key != key || written.size != body.size.toLong() || written.etag.isBlank() ||
                (written.etag.startsWith("sha256:") && written.etag != "sha256:${sha256(body)}")
            ) throw HttpSyncException("Book Sync could not verify usage at $key.")
            return Publication(stamp, written.etag, written = true)
        }
    }

    /**
     * Installs sharing a device ID append missing records in different orders. Compare whole
     * NDJSON lines so unknown fields and the number of occurrences of each event still matter.
     */
    private fun sameEvents(remoteDays: Collection<String>, snapshot: ByteArray): Boolean {
        val remote = remoteDays.asSequence().flatMap { it.lineSequence() }.filterNot { it.isBlank() }
        // Ordinary local appends change the record count. Avoid building another map for them.
        val count = snapshot.inputStream().bufferedReader().useLines { lines -> lines.count { it.isNotBlank() } }
        if (count != remote.count()) return false
        val remaining = remote.groupingBy { it }.eachCountTo(HashMap())
        snapshot.inputStream().bufferedReader().useLines { lines ->
            for (line in lines) {
                if (line.isBlank()) continue
                if (!remaining.takeCopy(line)) return false
            }
        }
        return remaining.isEmpty()
    }

    private fun MutableMap<String, Int>.takeCopy(line: String): Boolean {
        val copies = this[line] ?: return false
        if (copies == 1) remove(line) else this[line] = copies - 1
        return true
    }

    /** Both individual keys and their aggregate can describe the same local file. */
    private fun localKeys(deviceId: String, days: List<UsageDay>) = buildSet {
        for (day in days) {
            add(usageDayKey(deviceId, day.date))
            add(usageMonthKey(deviceId, YearMonth.from(day.date)))
        }
    }

    /** [monthStored]: whether this install already filed the month that [key]'s day belongs to. */
    private suspend fun decodeDays(
        fetched: HttpSyncKvFetched,
        key: UsageSyncKey,
        own: Boolean,
        monthStored: Boolean,
    ): Map<LocalDate, String> {
        // A write cut short inside a character damages one line, not the whole day. Read it with the
        // same decoder as the local files, so that the line still counts as the one stored here.
        val text = gunzip(fetched.body).inputStream().bufferedReader().readText()
        return if (key.date != null && !monthStored) mapOf(key.date to text) else fileByDay(text, key, own)
    }

    /** This device's day files as what it sends: each day of the current month, each month before as one. */
    private fun ownUnits(deviceId: String, local: List<UsageDay>): List<OwnUpload> {
        val current = YearMonth.from(today())
        return local.groupBy { YearMonth.from(it.date) }.flatMap { (month, days) ->
            if (month < current) {
                listOf(OwnUpload(usageMonthKey(deviceId, month), days, finished = true))
            } else {
                days.map { day -> OwnUpload(usageDayKey(deviceId, day.date), listOf(day), finished = day.date < today()) }
            }
        }
    }

    /**
     * Files a month's lines, or those of a day whose month came first, by day. Daily and monthly
     * backups overlap, and a writer can have kept an event under a day its clock does not give.
     * So match copies one for one with the days stored here, and file only the others.
     */
    private suspend fun fileByDay(text: String, key: UsageSyncKey, own: Boolean): Map<LocalDate, String> {
        val first = key.month.atDay(1)
        val last = key.month.atEndOfMonth()
        val days = linkedMapOf<LocalDate, StringBuilder>()
        fun add(date: LocalDate, line: String) {
            days.getOrPut(date) { StringBuilder() }.append(line).append('\n')
        }
        val remaining = text.lineSequence().filterNot { it.isBlank() }.groupingBy { it }.eachCountTo(HashMap())
        val local = if (own) ownDays().associateBy { it.date } else emptyMap()
        var date = first
        while (date <= last && remaining.isNotEmpty()) {
            val bytes = if (own) local[date]?.let { snapshotDays(listOf(it)).second } else readDeviceDay(key.deviceId, date)
            if (bytes != null) {
                if (bytes.size > MAX_TEXT_BYTES) throw HttpSyncException("Usage at $date exceeds $MAX_TEXT_BYTES bytes.")
                bytes.inputStream().bufferedReader().useLines { lines ->
                    for (line in lines) if (remaining.takeCopy(line)) add(date, line)
                }
            }
            date = date.plusDays(1)
        }
        for (line in text.lineSequence()) {
            if (line.isBlank() || !remaining.takeCopy(line)) continue
            if (key.date != null) {
                add(key.date, line)
                continue
            }
            val stamp = runCatching { json.decodeFromString(LineStamp.serializer(), line) }.getOrNull()
            if (stamp == null) {
                // We rewrite only our own month, so only there must unfamiliar records be kept.
                if (own) add(first, line)
                continue
            }
            val zone = usageInstantZone(stamp.timeZone, stamp.utcOffset)
            val day = Instant.ofEpochMilli(stamp.at).atZone(zone).toLocalDate()
            // The event retains its actual local time. Only the cache filename is constrained,
            // so that a misplaced line cannot reach a neighboring month's files.
            add(day.coerceIn(first, last), line)
        }
        // An own day needs its file even when all its events are kept under other days.
        if (key.date != null) days.getOrPut(key.date) { StringBuilder() }
        return days.mapValues { it.value.toString() }
    }

    @Serializable
    private data class LineStamp(val at: Long, val utcOffset: String? = null, val timeZone: String? = null)

    private fun usageKeys(listing: List<HttpSyncKvKeyMeta>): Map<String, HttpSyncKvKeyMeta> =
        listing.filter { it.key.startsWith(USAGE_PREFIX) && parseUsageKey(it.key) != null }.associateBy { it.key }

    private fun blocked(key: String, etag: String?): Boolean =
        failures[key]?.let { it.etag == etag && now() < it.retryAtMillis } == true

    private fun pause(key: String, etag: String?, error: Exception? = null): Failure {
        val previous = failures[key]
        val attempts = if (previous != null && previous.etag == etag) previous.attempts + 1 else 1
        val pause = (FIRST_RETRY_MS shl (attempts - 1).coerceAtMost(8)).coerceAtMost(MAX_RETRY_MS)
        return Failure(etag, now() + pause, attempts, error).also { failures[key] = it }
    }

    private fun fail(key: String, etag: String?, errors: MutableList<String>, error: Exception) {
        pause(key, etag, error)
        errors += "$key: ${error.message ?: error.javaClass.simpleName}"
    }

    private suspend fun loadIndex(transport: HttpSyncKvTransport): Index {
        val scope = transport.cacheIdentity.orEmpty()
        cached?.takeIf { it.scope == scope }?.let { return it }
        val stored = runCatching { json.decodeFromString(Index.serializer(), readIndex()) }.getOrNull()
        if (stored?.scope == scope) return stored.also { cached = it }
        // Another account (or server): its devices' days are not this account's. Forget that they
        // were applied before removing them. Going back to that account after an interrupted pass
        // would otherwise find its old index and never fetch them again. A first pass that was killed
        // before its first checkpoint also leaves days, and no index to tell whose they are.
        if (stored != null || cached != null) {
            cached = null
            saveIndexText(json.encodeToString(Index.serializer(), Index()))
        }
        clearDeviceDays()
        failures.clear()
        lastPushAtMillis = 0L
        return Index(scope = scope).also { cached = it }
    }

    private fun saveIndex(index: Index) {
        if (cached == index && hasIndex()) return
        saveIndexText(json.encodeToString(Index.serializer(), index))
        cached = index
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    companion object {
        /** While a day keeps changing, it goes up at most this often (and at once on a flush). */
        const val PUSH_INTERVAL_MS: Long = 2 * 60_000L
        private const val FIRST_RETRY_MS: Long = 30_000L
        private const val MAX_RETRY_MS: Long = 10 * 60_000L
        private const val MAX_WRITE_ATTEMPTS = 3
        private const val READS_PER_CHECKPOINT = 20
        private const val MAX_GZIP_BYTES: Int = 16 * 1024 * 1024
        private const val MAX_TEXT_BYTES: Int = 64 * 1024 * 1024
        private const val GZIP_CONTENT_TYPE = "application/gzip"

        /** Gzip without a timestamp, so the same day always has the same body and ETag. */
        internal fun gzip(bytes: ByteArray): ByteArray =
            ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(bytes) } }.toByteArray()

        internal fun gunzip(bytes: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            GZIPInputStream(ByteArrayInputStream(bytes)).use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    out.write(buffer, 0, read)
                    if (out.size() > MAX_TEXT_BYTES) throw HttpSyncException("Usage day expands beyond $MAX_TEXT_BYTES bytes.")
                }
            }
            return out.toByteArray()
        }
    }
}
