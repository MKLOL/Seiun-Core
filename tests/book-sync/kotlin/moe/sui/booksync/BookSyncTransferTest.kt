package moe.sui.booksync

import java.io.File
import java.io.RandomAccessFile
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Local HTTP and sparse files only. No device, account or external server is needed. */
class BookSyncTransferTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun resumedMangaBeyondTwoGiBUsesLongOffsetsAndOnlyReadsTheTail() = runBlocking {
        val file = temporary.newFile()
        val offset = 2_147_483_659L
        val total = offset + 4
        RandomAccessFile(file, "rw").use { it.setLength(offset) }
        File(file.path + ".resume").writeText(
            """{"identity":"reader","etag":"v1","size":$total}""",
        )
        val runtime = BookSyncRuntime(
            call = { _: String, _: JsonObject -> error("No bridge needed") },
            configured = { error("Only loopback is used") },
            sameOrigin = { _, _ -> false },
            writeCheckpoint = { target, text -> target.writeText(text) },
            downloadFailure = { HttpSyncException("Unexpected response", it) },
        )
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(206).setBody("tail")
                .setHeader("Content-Range", "bytes=$offset-${total - 1}/$total")
                .setHeader("ETag", "v1"))
            val progress = mutableListOf<Long>()
            val received = downloadHttpSyncFile(runtime, file, "reader", openConnection = { configure ->
                BookSyncHttp.open(server.url("/archive").toUrl(), "GET", emptyMap(), 3000, 3000).also(configure)
            }, progress = { bytes, size ->
                assertEquals(total, size)
                progress += bytes
            })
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
