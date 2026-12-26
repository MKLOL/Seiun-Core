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
}
