package moe.sui.booksync

import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class BookSyncStatisticsSizeTest {
    private class Store(var saved: ByteArray? = null) : HttpSyncKvTransport {
        var puts = 0
        override suspend fun get(key: String) = saved?.let { HttpSyncKvFetched(it, "application/json", "now", "old") }
        override suspend fun put(key: String, contentType: String, body: ByteArray): HttpSyncKvWriteResponse {
            puts++
            saved = body
            return HttpSyncKvWriteResponse(key, "now", "new", body.size.toLong(), contentType)
        }
        override suspend fun list(prefix: String?, since: String?, cursor: String?, limit: Int?) = error("unexpected list")
        override suspend fun delete(key: String) = error("unexpected delete")
    }

    private suspend fun reject(store: Store, send: suspend () -> Unit) {
        val before = store.saved
        val count = store.puts
        try {
            send()
            fail("Oversized statistics were published")
        } catch (_: StatisticsDataException) {
            assertEquals(count, store.puts)
            assertSame(before, store.saved)
        }
    }

    @Test fun monthStaysReadableAtTheLimit() = runBlocking {
        val store = Store()
        StatisticsMaps.publishMonth(store, "device", "2026-12", ByteArray(MAX_STATISTICS_BLOB_BYTES))
        assertEquals(1, store.puts)
        reject(store) { StatisticsMaps.publishMonth(store, "device", "2026-12", ByteArray(MAX_STATISTICS_BLOB_BYTES + 1)) }
    }

    @Test fun preferencesLimitIsMeasuredInEncodedBytes() = runBlocking {
        val store = Store()
        val prefs = HttpSyncStatisticsPreferences(streakMinimumMinutes = 5, dayResetHour = 3, updatedAt = 1)
        val remaining = 65536 - StatisticsMaps.publishPreferences(store, "device", prefs).second.size
        val exact = prefs.copy(goalHistory = "日" + "x".repeat(remaining - 3))
        StatisticsMaps.publishPreferences(store, "device", exact)
        assertEquals(65536, store.saved!!.size)
        reject(store) { StatisticsMaps.publishPreferences(store, "device", exact.copy(goalHistory = exact.goalHistory + "x")) }
    }

    @Test fun initialAndMergedLegacyHistoryDoNotStampAnUnreadableUpload() = runBlocking {
        val row = ReadingStatistics("Book", "2026-12-01")
        var history = listOf(row.copy(title = "x".repeat(MAX_STATISTICS_BLOB_BYTES)))
        var state = StatisticsSyncState()
        val exchange = StatisticsExchange(
            loadReading = { history }, saveReading = { _, rows -> history = rows },
            loadManga = { emptyList() }, saveManga = { _, _ -> },
            mergeReading = { rows, _ -> rows }, mergeManga = { rows, _ -> rows },
            entryKey = { date, _ -> date }, loadState = { state }, updateState = { _, apply -> state = apply(state) },
        )
        val store = Store()
        suspend fun send() { exchange.sync(store, File("."), "book", StatisticsSyncKind.Reading, StatisticsRemoteListing.Unknown) }
        reject(store) { send() }
        assertNull(state.reading)
        history = listOf(row.copy(title = "x".repeat(MAX_STATISTICS_BLOB_BYTES / 2)))
        store.saved = exchange.readingBody("book", listOf(history.single().copy(dateKey = "2026-12-02"))).toByteArray()
        reject(store) { send() }
        assertEquals(2, history.size)
        assertNull(state.reading)
    }
}
