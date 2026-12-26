package moe.sui.booksync

import java.net.URI
import java.net.HttpURLConnection
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.delay

/**
 * Paces every request to one server, whichever client sends it. The server counts requests per
 * address and refuses them with 429 after 500 in a minute. A library of a few hundred episodes
 * needs more than that to read its positions once.
 *
 * iOS spaces all requests by the same interval. Here a short burst passes at once, so that a page
 * turn or an opening video does not wait behind nothing: at most 460 requests in any minute.
 */
class HttpSyncRequestGate(
    private val intervalMillis: Long = 150,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
    private val sleep: suspend (Long) -> Unit = { delay(it) },
) {
    /** When the requests let through so far would have finished at the steady rate. */
    private var spent = Long.MIN_VALUE
    private var blockedUntil = Long.MIN_VALUE

    suspend fun await() {
        // Take the place before waiting, or callers waking together would all go at once.
        val turn = synchronized(this) {
            val time = now()
            spent = maxOf(spent, time) + intervalMillis
            maxOf(time, spent - BURST * intervalMillis)
        }
        while (true) {
            val wait = synchronized(this) { maxOf(turn, blockedUntil) - now() }
            if (wait <= 0) return
            sleep(wait)
        }
    }

    /** The server's answer to one request holds back all of them. */
    @Synchronized fun block(millis: Long) { blockedUntil = maxOf(blockedUntil, now() + millis) }

    companion object {
        private const val BURST = 60
        private val servers = ConcurrentHashMap<String, HttpSyncRequestGate>()

        /** A server on this device has no such limit in front of it. */
        fun of(baseUrl: String): HttpSyncRequestGate {
            val uri = runCatching { URI(baseUrl.trim()) }.getOrNull()
            val host = uri?.host?.lowercase().orEmpty()
            return servers.getOrPut("${uri?.scheme}://$host:${uri?.port}") {
                HttpSyncRequestGate(if (host == "localhost" || host == "127.0.0.1" || host == "[::1]") 0 else 150)
            }
        }
    }
}

/** Seconds or a date, as RFC 9110 allows. A proxy may drop the header, so later attempts wait longer. */
internal fun retryAfterMillis(connection: HttpURLConnection, clock: () -> Long = System::currentTimeMillis): Long? {
    val value = connection.getHeaderField("Retry-After")?.trim().orEmpty()
    val millis = value.toDoubleOrNull()?.takeIf { it.isFinite() }?.let { (it * 1000).toLong() }
        ?: connection.getHeaderFieldDate("Retry-After", 0L).takeIf { it > 0 }?.let { it - clock() }
    return millis?.coerceIn(500, 120_000)
}
