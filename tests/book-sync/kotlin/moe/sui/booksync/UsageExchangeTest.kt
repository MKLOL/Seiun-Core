package moe.sui.booksync

import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UsageExchangeTest {
    private val date = LocalDate.parse("2026-11-16")
    private val key = usageDayKey("phone", date)
    private val local = linkedSetOf("local")
    private var index = ""
    private val exchange = UsageExchange(
        ownDays = { listOf(UsageDay(date, local.size.toString())) },
        snapshotDays = { local.size.toString() to local.joinToString("\n", postfix = "\n").toByteArray() },
        mergeOwnDay = { _, text -> local.addAll(text.lines().filter(String::isNotEmpty)) },
        storeDeviceDay = { _, _, _ -> error("not a peer") }, clearDeviceDays = {},
        usageInstantZone = { _, _ -> ZoneOffset.UTC },
        readIndex = { index }, hasIndex = { index.isNotEmpty() }, saveIndexText = { index = it },
        today = { date },
    )

    private open class Store : HttpSyncKvTransport {
        var current: HttpSyncKvFetched? = null
        var reads = 0
        override suspend fun get(key: String) = error("expected a bounded GET")
        override suspend fun getBounded(key: String, maxBytes: Int): HttpSyncKvFetched? {
            assertEquals(16 * 1024 * 1024, maxBytes)
            reads++
            return current
        }
        override suspend fun put(key: String, contentType: String, body: ByteArray) = error("unguarded PUT")
        override suspend fun delete(key: String) = error("unexpected DELETE")
        override suspend fun list(prefix: String?, since: String?, cursor: String?, limit: Int?) = error("unexpected list")
    }

    @Test fun repeatedConflictsLeaveAnErrorAndDoNotAcknowledgeTheUpload() = runBlocking {
        val versions = mutableListOf<String?>()
        val store = object : Store() {
            override suspend fun putIfUnchanged(
                key: String, contentType: String, body: ByteArray, expectedEtag: String?,
            ): HttpSyncKvWriteResponse {
                versions.add(expectedEtag)
                check(versions.size <= 3)
                val n = versions.size
                current = HttpSyncKvFetched(UsageExchange.gzip("peer$n\n".toByteArray()), contentType, "now", "v$n")
                throw HttpSyncException("conflict", 412)
            }
        }
        val errors = exchange.run(store, emptyList(), "phone", flush = true, retryFailed = false)
        assertEquals(listOf(null, "v1", "v2"), versions)
        assertEquals(3, store.reads)
        assertEquals(1, errors.size)
        assertEquals(412, (exchange.pendingError as HttpSyncException).httpCode)
        assertFalse(exchange.needsRun(store, emptyList(), "phone"))
        assertEquals("an upload still waiting stays reported", 412, (exchange.pendingError as HttpSyncException).httpCode)
        // The next explicit attempt sees the same bytes already there. No fourth PUT is needed.
        val body = UsageExchange.gzip("local\npeer1\npeer2\npeer3\n".toByteArray())
        store.current = HttpSyncKvFetched(body, "application/gzip", "now", "v4")
        assertTrue(exchange.run(store, emptyList(), "phone", flush = true, retryFailed = true).isEmpty())
        assertNull(exchange.pendingError)
        val listing = listOf(HttpSyncKvKeyMeta(key, "now", "v4", body.size.toLong(), "application/gzip"))
        assertFalse(exchange.needsRun(store, listing, "phone"))
        assertTrue(exchange.run(store, listing, "phone", flush = true, retryFailed = true).isEmpty())
        assertEquals(4, store.reads)
        assertEquals(3, versions.size)
    }

    @Test fun cancellationDuringConflictRecoveryIsPropagatedWithoutAcknowledgingTheKey() = runBlocking {
        val store = object : Store() {
            override suspend fun putIfUnchanged(
                key: String, contentType: String, body: ByteArray, expectedEtag: String?,
            ): HttpSyncKvWriteResponse {
                if (reads == 1) throw HttpSyncException("conflict", 412)
                throw CancellationException("account changed")
            }
        }
        val failure = runCatching { exchange.run(store, emptyList(), "phone", true, false) }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertEquals(2, store.reads)
        assertNull(exchange.pendingError)
        assertEquals("", index)
    }

    private fun exchange(
        ownDays: () -> List<UsageDay> = { emptyList() },
        snapshot: () -> ByteArray = { ByteArray(0) },
        mergeOwnDay: (LocalDate, String) -> Unit = { _, _ -> },
        storeDeviceDay: (String) -> Unit = {},
    ) = UsageExchange(
        ownDays = { ownDays() },
        snapshotDays = { days -> days.joinToString("|") { it.stamp } to snapshot() },
        mergeOwnDay = { day, text -> mergeOwnDay(day, text) },
        storeDeviceDay = { _, _, text -> storeDeviceDay(text) }, clearDeviceDays = {},
        usageInstantZone = { _, _ -> ZoneOffset.UTC },
        readIndex = { index }, hasIndex = { index.isNotEmpty() }, saveIndexText = { index = it },
        today = { date },
    )

    private fun listed(key: String, etag: String) = HttpSyncKvKeyMeta(key, "now", etag, 1, "application/gzip")

    @Test fun aLineCutInsideACharacterLosesOnlyItself() = runBlocking {
        var bytes = "朝\n".toByteArray() + "食".toByteArray().first() + "\n夜\n".toByteArray()
        val peer = mutableListOf<String>()
        val exchange = exchange(
            ownDays = { listOf(UsageDay(date, bytes.size.toString())) }, snapshot = { bytes },
            mergeOwnDay = { _, text ->
                val known = bytes.inputStream().bufferedReader().readLines()
                for (line in text.lines()) if (line.isNotEmpty() && line !in known) bytes += "$line\n".toByteArray()
            },
            storeDeviceDay = { peer += it },
        )
        val sent = mutableListOf<ByteArray>()
        val store = object : Store() {
            override suspend fun putIfUnchanged(
                key: String, contentType: String, body: ByteArray, expectedEtag: String?,
            ): HttpSyncKvWriteResponse {
                assertEquals("v1", expectedEtag)
                sent += UsageExchange.gunzip(body)
                return HttpSyncKvWriteResponse(key, "now", "v2", body.size.toLong(), contentType)
            }
        }
        store.current = HttpSyncKvFetched(UsageExchange.gzip(bytes), "application/gzip", "now", "v1")
        val original = bytes
        val listing = listOf(listed(key, "v1"), listed(usageDayKey("tablet", date), "v1"))
        assertEquals(emptyList<String>(), exchange.run(store, listing, "phone", flush = true, retryFailed = false))
        assertTrue(peer.single().lines().containsAll(listOf("朝", "夜")))
        assertEquals("the damaged line is not added again", original.toList(), bytes.toList())

        bytes += "昼\n".toByteArray()
        assertEquals(emptyList<String>(), exchange.run(store, listing, "phone", flush = true, retryFailed = false))
        assertEquals(bytes.toList(), sent.single().toList())
        assertNull(exchange.pendingError)
    }

    @Test fun anOwnMonthWithoutEventsIsNotFetchedAgainOnEveryPass() = runBlocking {
        val days = sortedSetOf<LocalDate>()
        val exchange = exchange(
            ownDays = { days.map { UsageDay(it, "$it") } },
            mergeOwnDay = { day, text -> assertEquals("", text); days += day },
        )
        val store = Store()
        store.current = HttpSyncKvFetched(UsageExchange.gzip(ByteArray(0)), "application/gzip", "now", "v1")
        val listing = listOf(listed("sync/maps/usage/phone/2026-10.ndjson.gz", "v1"))
        assertEquals(emptyList<String>(), exchange.run(store, listing, "phone", flush = true, retryFailed = false))
        assertEquals(setOf(LocalDate.parse("2026-10-01")), days)
        assertFalse(exchange.needsRun(store, listing, "phone"))
        val reads = store.reads
        assertEquals(emptyList<String>(), exchange.run(store, listing, "phone", flush = true, retryFailed = false))
        assertEquals(reads, store.reads)
    }

    @Test fun aFailureEndsWhenItsKeyIsNeitherListedNorWaitingToBeSent() = runBlocking {
        val exchange = exchange()
        val store = Store()
        store.current = HttpSyncKvFetched(byteArrayOf(0), "application/gzip", "now", "v1")
        val listing = listOf(listed(usageDayKey("tablet", date), "v1"))
        assertEquals(1, exchange.run(store, listing, "phone", flush = false, retryFailed = false).size)
        assertFalse("the retry waits", exchange.needsRun(store, listing, "phone"))
        assertTrue("a listed key stays reported", exchange.pendingError != null)
        // Deleted from the server: no pass follows, because nothing is left to transfer.
        assertFalse(exchange.needsRun(store, emptyList(), "phone"))
        assertNull(exchange.pendingError)
    }
}
