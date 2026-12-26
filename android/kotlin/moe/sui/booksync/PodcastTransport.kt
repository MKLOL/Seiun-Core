package moe.sui.booksync

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.HttpUrl.Companion.toHttpUrl

/** [serverMessage] is the server's `error` text when the body carried one; shown to the user. */
internal class PodcastHttpException(val status: Int, val serverMessage: String? = null) : IOException(serverMessage ?: "HTTP $status")

private const val MAX_ERROR_BYTES = 8L * 1024

@Serializable
data class PodcastEpisode(
    val id: String,
    val title: String,
    @SerialName("published_at") val publishedAt: String,
    /** Original recording length; 0 (or a missing field) means unknown. */
    @SerialName("duration_seconds") val durationSeconds: Int = 0,
    val status: String,
    @SerialName("lesson_duration_seconds") val lessonDurationSeconds: Double? = null,
    @SerialName("error_code") val errorCode: String? = null,
    /** The server's one-sentence reason for the last failed preparation (stage and cause). */
    @SerialName("error_message") val errorMessage: String? = null,
    @SerialName("failure_count") val failureCount: Int = 0,
    /** The show this episode belongs to; empty when the server predates shows. */
    val show: String = "",
    /** False when the server needs an administrator to resolve and reset this failure. */
    val retryable: Boolean = true,
    /** The server has the original recording and its timed transcript for this episode. */
    val transcript: Boolean = false,
    /** The lesson was uploaded by an administrator instead of made by the server's pipeline. */
    val uploaded: Boolean = false,
)

/** The server's lesson worker as seen by the web tier: heartbeat liveness and start-up problems. */
@Serializable
internal data class PodcastWorkerStatus(
    val alive: Boolean = true,
    @SerialName("last_seen_seconds") val lastSeenSeconds: Int? = null,
    val problems: List<String> = emptyList(),
)

/** One podcast the server prepares lessons from; [feedStale] is that show's own listing. */
@Serializable
internal data class PodcastShow(
    val id: String,
    val name: String,
    @SerialName("feed_stale") val feedStale: Boolean = false,
)

/** How far the server has got with the one lesson it is generating. */
@Serializable
internal data class PodcastGeneration(
    val episode: String = "",
    val stage: String = "",
    val done: Int = 0,
    val total: Int = 0,
    val percent: Int = 0,
    /** Seconds since the worker last reported; null when the server did not say. */
    @SerialName("age_seconds") val ageSeconds: Int? = null,
)

@Serializable
internal data class PodcastCatalogue(
    val episodes: List<PodcastEpisode>,
    /** Empty when the server predates shows; the app then lists every episode together. */
    val shows: List<PodcastShow> = emptyList(),
    @SerialName("feed_stale") val feedStale: Boolean = false,
    val worker: PodcastWorkerStatus? = null,
    /** Null when the server did not say; the app then shows no attempt count. */
    @SerialName("max_failures") val maxFailures: Int? = null,
    /** Null on a server without progress reporting, or when nothing is being generated. */
    val generating: PodcastGeneration? = null,
)

@Serializable
internal data class PodcastAccess(val enabled: Boolean = false)

internal fun validPodcastId(value: String) = value.matches(Regex("[a-f0-9]{64}"))

internal class PodcastDownloadProblem(val code: String) : IOException(code)

internal class PodcastTransport(private val debug: Boolean) {
    private val json = Json { ignoreUnknownKeys = true }
    private val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()

    fun request(baseUrl: String, bearerToken: String, suffix: String, post: Boolean = false): Request {
        val base = baseUrl.trimEnd('/').toHttpUrl()
        require(base.isHttps || (debug && base.host in setOf("127.0.0.1", "localhost", "10.0.2.2")))
        require(base.username.isEmpty() && base.password.isEmpty() && base.query == null && base.fragment == null)
        require(bearerToken.isNotBlank())
        return Request.Builder().url("${base.toString().trimEnd('/')}/v1/podcasts$suffix")
            .header("Authorization", "Bearer $bearerToken")
            .apply { if (post) post(ByteArray(0).toRequestBody()) }.build()
    }

    private suspend fun text(baseUrl: String, bearerToken: String, suffix: String, post: Boolean = false): String =
        suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request(baseUrl, bearerToken, suffix, post))
            call.timeout().timeout(45, TimeUnit.SECONDS)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) { continuation.resumeWithException(e) }
                override fun onResponse(call: Call, response: Response) {
                    try {
                        response.use {
                            if (!it.isSuccessful) throw PodcastHttpException(it.code, serverMessage(it))
                            val source = it.body?.source() ?: throw IOException()
                            source.request(2L * 1024 * 1024 + 1)
                            if (source.buffer.size > 2 * 1024 * 1024) throw IOException()
                            continuation.resume(source.readUtf8())
                        }
                    } catch (error: Exception) { continuation.resumeWithException(error) }
                }
            })
        }

    /** The `error` field of a bounded JSON error body, or null; never the raw body. */
    private fun serverMessage(response: Response): String? = runCatching {
        val source = response.body?.source() ?: return null
        source.request(MAX_ERROR_BYTES)
        val raw = source.buffer.readUtf8(minOf(source.buffer.size, MAX_ERROR_BYTES))
        json.parseToJsonElement(raw).jsonObject["error"]?.jsonPrimitive?.contentOrNull?.trim()?.take(300)?.takeIf { it.isNotEmpty() }
    }.getOrNull()

    suspend fun access(baseUrl: String, bearerToken: String): Boolean =
        json.decodeFromString<PodcastAccess>(text(baseUrl, bearerToken, "/access")).enabled
    suspend fun catalogue(baseUrl: String, bearerToken: String): PodcastCatalogue =
        json.decodeFromString(text(baseUrl, bearerToken, ""))
    suspend fun prepare(baseUrl: String, bearerToken: String, id: String): PodcastEpisode {
        require(validPodcastId(id))
        return json.decodeFromString(text(baseUrl, bearerToken, "/$id/prepare", true))
    }
    /** The raw transcript JSON (at most 2 MB); [parsePodcastTranscript] decides whether it is usable. */
    suspend fun transcript(baseUrl: String, bearerToken: String, id: String): String {
        require(validPodcastId(id))
        return text(baseUrl, bearerToken, "/$id/transcript")
    }

    /** Runs on the worker's IO dispatcher. The host publishes the temporary file after checking the account. */
    suspend fun download(
        baseUrl: String,
        bearerToken: String,
        id: String,
        original: Boolean,
        temporary: File,
        progress: suspend (Int) -> Unit,
    ) = coroutineScope {
        require(validPodcastId(id))
        val suffix = if (original) "/$id/original" else "/$id/audio"
        val call = client.newCall(request(baseUrl, bearerToken, suffix))
        val cancelRequest = launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { call.cancel() }
        }
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) throw PodcastHttpException(response.code)
                if (response.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase() != "audio/mpeg") throw PodcastDownloadProblem("content_type")
                val body = response.body ?: throw PodcastDownloadProblem("empty")
                val total = body.contentLength()
                val limit = 512L * 1024 * 1024
                if (total > limit) throw PodcastDownloadProblem("too_large")
                temporary.parentFile?.mkdirs()
                var downloaded = 0L
                var lastProgress = 0L
                body.byteStream().use { source ->
                    temporary.outputStream().use { target ->
                        val buffer = ByteArray(256 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val size = source.read(buffer)
                            if (size < 0) break
                            downloaded += size
                            if (downloaded > limit) throw PodcastDownloadProblem("too_large")
                            target.write(buffer, 0, size)
                            if (downloaded - lastProgress >= 1024 * 1024) {
                                progress(if (total > 0) (downloaded * 100 / total).toInt() else 0)
                                lastProgress = downloaded
                            }
                        }
                    }
                }
                if (downloaded == 0L) throw PodcastDownloadProblem("empty")
                if (total >= 0 && total != downloaded) throw PodcastDownloadProblem("incomplete")
            }
        } finally {
            cancelRequest.cancel()
        }
    }
}
