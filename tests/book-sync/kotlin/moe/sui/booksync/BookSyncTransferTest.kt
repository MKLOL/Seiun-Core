package moe.sui.booksync

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Local HTTP and sparse files only. No device, account or external server is needed. */
class BookSyncTransferTest {
    @Test
    fun hostedDomainUpgradeRetainsLibraryIdentityAndMovesReports() {
        val old = "https://dragos.games/api/book_sync"
        val current = "https://seiun.moe/api/book_sync"
        val expected = httpSyncCacheIdentity(old, "fixture")
        assertEquals(expected, httpSyncCacheIdentity(current, "fixture"))
        assertEquals(expected, httpSyncCacheIdentity("$current/", "fixture"))
        assertFalse(expected == httpSyncCacheIdentity(current, "other"))
        assertFalse(expected == httpSyncCacheIdentity("$current/other", "fixture"))
        assertFalse(expected == httpSyncCacheIdentity("https://seiun.moe.example/api/book_sync", "fixture"))
        assertEquals("$current/v1/stats", ANONYMOUS_STATS_ENDPOINT)
    }

    @get:Rule val temporary = TemporaryFolder()

    private val runtime = BookSyncRuntime(
        call = { _: String, _: JsonObject -> error("No bridge needed") },
        configured = { error("Only loopback is used") },
        sameOrigin = { _, _ -> false },
        writeCheckpoint = { target, text -> target.writeText(text) },
        downloadFailure = { HttpSyncException("Unexpected response", it) },
    )

    private fun partial(offset: Long, total: Long): File {
        val file = temporary.newFile()
        RandomAccessFile(file, "rw").use { it.setLength(offset) }
        File(file.path + ".resume").writeText(
            """{"identity":"reader","etag":"v1","size":$total}""",
        )
        return file
    }

    private suspend fun MockWebServer.resumeFile(file: File, progress: ((Long, Long) -> Unit)? = null) =
        downloadHttpSyncFile(runtime, file, "reader", openConnection = { configure ->
            BookSyncHttp.open(url("/archive").toUrl(), "GET", emptyMap(), 3000, 3000).also(configure)
        }, progress = progress)

    /** The address of a server that was just shut down refuses the connection, as when it is offline. */
    @Test(timeout = 20_000) fun everyRequestThatCannotConnectSaysThatTheConnectionIsLost() = runBlocking {
        val address = MockWebServer().run { start(); url("/kv").toString().also { shutdown() } }
        val client = CoroutineBookSyncClient(
            BookSyncRuntime(
                call = { _, _ -> buildJsonObject {
                    put("url", address)
                    put("method", "GET")
                    putJsonObject("headers") {}
                    put("body", null as String?)
                } },
                configured = java.net.URI::create, sameOrigin = { _, _ -> true },
                writeCheckpoint = { _, _ -> }, downloadFailure = { HttpSyncException("Unexpected response", it) },
            ),
            address, "reader",
        )
        val requests = mapOf<String, suspend () -> Any?>(
            "get" to { client.get("key") }, "getBounded" to { client.getBounded("key", 10) },
            "getRange" to { client.getRange("key", 0, 10) }, "list" to { client.list() },
            "downloadToFile" to { client.downloadToFile("key", temporary.newFile()) },
        )
        for ((name, request) in requests) {
            val error = runCatching { request() }.exceptionOrNull()
            assertTrue("$name: $error", (error as? HttpSyncException)?.stopsEveryRequest == true)
        }
    }

    @Test fun resumedMangaBeyondTwoGiBUsesLongOffsetsAndOnlyReadsTheTail() = runBlocking {
        val offset = 2_147_483_659L
        val total = offset + 4
        val file = partial(offset, total)
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(206).setBody("tail")
                .setHeader("Content-Range", "bytes $offset-${total - 1}/$total")
                .setHeader("ETag", "v1"))
            val progress = mutableListOf<Long>()
            val received = server.resumeFile(file) { bytes, size ->
                assertEquals(total, size)
                progress += bytes
            }
            val request = server.takeRequest()
            assertEquals("bytes=$offset-", request.getHeader("Range"))
            assertEquals("v1", request.getHeader("If-Range"))
            assertEquals("v1", received?.etag)
            assertEquals(offset, progress.first())
            assertEquals(total, progress.last())
            assertEquals(total, file.length())
            RandomAccessFile(file, "r").use {
                it.seek(offset)
                assertEquals("tail", it.readLine())
            }
        }
    }

    @Test(timeout = 10_000) fun cappedRangesAdvanceWithoutDiscardingTheValidatedPrefix() = runBlocking {
        val file = partial(2, 8).apply { writeText("ab") }
        MockWebServer().use { server ->
            for (start in listOf(2, 4, 6)) {
                val chunk = "abcdefgh".substring(start, start + 2)
                server.enqueue(MockResponse().setResponseCode(206).setChunkedBody(chunk, 1)
                    .setHeader("Content-Range", "bytes $start-${start + 1}/8")
                    .setHeader("ETag", "v1"))
            }
            val progress = mutableListOf<Long>()
            val received = server.resumeFile(file) { bytes, size ->
                assertEquals(8L, size)
                progress += bytes
            }
            assertEquals("v1", received?.etag)
            assertEquals("abcdefgh", file.readText())
            assertEquals(3, server.requestCount)
            for (offset in listOf(2, 4, 6)) {
                val request = server.takeRequest()
                assertEquals("bytes=$offset-", request.getHeader("Range"))
                assertEquals("v1", request.getHeader("If-Range"))
            }
            assertEquals(2L, progress.first())
            assertEquals(8L, progress.last())
            assertTrue(progress.zipWithNext().all { (a, b) -> a <= b })
        }
    }

    @Test(timeout = 10_000) fun missingOrReplacedValidatorAfterShortChunkForcesAFullRestart() = runBlocking {
        for (etag in listOf(null, "v2")) {
            val file = partial(2, 6).apply { writeText("ab") }
            MockWebServer().use { server ->
                server.enqueue(MockResponse().setResponseCode(206).setBody("cd")
                    .setHeader("Content-Range", "bytes 2-3/6").setHeader("ETag", "v1"))
                server.enqueue(MockResponse().setResponseCode(206).setBody("XY")
                    .setHeader("Content-Range", "bytes 4-5/6").apply {
                        if (etag != null) setHeader("ETag", etag)
                    })
                server.enqueue(MockResponse().setBody("UVWXYZ").setHeader("ETag", "v2"))
                assertEquals("v2", server.resumeFile(file)?.etag)
                assertEquals("UVWXYZ", file.readText())
                assertEquals(3, server.requestCount)
                assertEquals("bytes=2-", server.takeRequest().getHeader("Range"))
                assertEquals("bytes=4-", server.takeRequest().getHeader("Range"))
                val restart = server.takeRequest()
                assertNull(restart.getHeader("Range"))
                assertNull(restart.getHeader("If-Range"))
            }
        }
    }

    @Test(timeout = 10_000) fun invalidPartialRepliesAreDiscardedAndRetriesStop() = runBlocking {
        val file = partial(2, 6).apply { writeText("ab") }
        MockWebServer().use { server ->
            for (range in listOf("bytes=2-3/6", "bytes 0-1/6", "bytes 0-9223372036854775807/6")) {
                server.enqueue(MockResponse().setResponseCode(206).setBody("xy")
                    .setHeader("Content-Range", range).setHeader("ETag", "v1"))
            }
            val error = runCatching { server.resumeFile(file) }.exceptionOrNull()
            assertTrue(error is IOException)
            assertEquals(3, server.requestCount)
            assertFalse(file.exists())
            assertFalse(File(file.path + ".resume").exists())
        }
    }

    @Test fun podcastAudioChecksTypeAndDistinguishesLessonsFromOriginals() = runBlocking {
        MockWebServer().use { server ->
            val api = PodcastTransport(debug = true)
            val base = server.url("/api/book_sync").toString()
            val id = "a".repeat(64)
            val file = temporary.newFile()
            for (original in listOf(true, false)) {
                val path = if (original) "original" else "audio"
                server.enqueue(MockResponse().setHeader("Content-Type", "audio/mpeg").setBody(path))
                api.download(base, "fixture", id, original, file) {}
                val request = server.takeRequest()
                assertEquals("/api/book_sync/v1/podcasts/$id/$path", request.path)
                assertEquals("Bearer fixture", request.getHeader("Authorization"))
                assertArrayEquals(path.encodeToByteArray(), file.readBytes())
            }
            server.enqueue(MockResponse().setHeader("Content-Type", "text/html").setBody("error"))
            val failure = runCatching { api.download(base, "fixture", id, false, file) {} }.exceptionOrNull()
            assertEquals("content_type", (failure as PodcastDownloadProblem).code)
            assertEquals("audio", file.readText())
        }
    }

    @Test fun mismatchedStatisticsShardCannotBeApplied() = runBlocking {
        val good = StatisticsMaps.encodeMonth("tablet", "2026-11", emptyMap())
        val key = statisticsShardKey("phone", "2026-11")
        val transport = object : HttpSyncKvTransport {
            override suspend fun get(key: String) = HttpSyncKvFetched(good, "application/json", "", "v1")
            override suspend fun put(key: String, contentType: String, body: ByteArray) = error("Unexpected PUT")
            override suspend fun delete(key: String) = error("Unexpected DELETE")
            override suspend fun list(prefix: String?, since: String?, cursor: String?, limit: Int?) = error("Unexpected LIST")
        }
        val meta = HttpSyncKvKeyMeta(key, "", "v1", good.size.toLong(), "application/json")
        val error = runCatching {
            StatisticsMaps.fetchShard(transport, meta, StatisticsLaneKey.Shard("phone", "2026-11"))
        }.exceptionOrNull()
        assertTrue(error is StatisticsDataException)
    }
}
