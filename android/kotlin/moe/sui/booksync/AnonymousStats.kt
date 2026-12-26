package moe.sui.booksync

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** The fixed, unauthenticated endpoint is separate from every configured Book Sync account. */
internal const val ANONYMOUS_STATS_ENDPOINT = "https://dragos.games/api/book_sync/v1/stats"

internal fun anonymousReportHandled(status: Int?): Boolean =
    status != null && status in 200..499 && status != 408 && status != 429

internal fun interface AnonymousStatsTransport {
    /** POSTs [json] to [url] and returns the HTTP status. Throws on a network failure. */
    suspend fun post(url: String, json: String): Int
}

/**
 * Plain JSON POST: no Authorization header, no sync token and no cookies (OkHttp keeps none by
 * default). Redirects are not followed, so the body never reaches another server. Cancelling the
 * calling coroutine cancels the request.
 */
internal class OkHttpAnonymousStatsTransport(
    clientFactory: () -> OkHttpClient = ::anonymousStatsHttpClient,
) : AnonymousStatsTransport {
    // Built on the first report, on the IO thread, not while the app starts.
    private val client by lazy(clientFactory)

    override suspend fun post(url: String, json: String): Int {
        val request = Request.Builder()
            .url(url)
            // A byte body keeps the content type exactly `application/json` (no charset suffix).
            .post(json.toByteArray(Charsets.UTF_8).toRequestBody(JSON_MEDIA_TYPE))
            .build()
        return suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { continuation.resume(it.code) }
                }
            })
        }
    }

    private companion object {
        val JSON_MEDIA_TYPE = "application/json".toMediaType()
    }
}

internal fun anonymousStatsHttpClient(): OkHttpClient =
    OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()
