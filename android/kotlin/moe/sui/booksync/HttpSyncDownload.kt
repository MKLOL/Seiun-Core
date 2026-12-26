package moe.sui.booksync

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

@Serializable
private data class DownloadCheckpoint(val identity: String, val etag: String, val size: Long)

/** A server can cap an open-ended range. Check the exact advertised interval before appending. */
private fun HttpURLConnection.validatedEnd(offset: Long, saved: DownloadCheckpoint?): Long? {
    if (saved == null || offset <= 0) return null
    val last = getHeaderField("Content-Range")?.substringAfter('-')?.substringBefore('/')?.toLongOrNull()
        ?: return null
    if (last < offset || last >= saved.size) return null
    return (last + 1).takeIf { BookSyncHttp.validRange(this, offset, it, saved.size, saved.etag) }
}

/** Stable partial files survive connection loss and process death; only validated ranges append. */
internal suspend fun downloadHttpSyncFile(
    runtime: BookSyncRuntime,
    target: File,
    identity: String,
    openConnection: suspend ((HttpURLConnection) -> Unit) -> HttpURLConnection,
    progress: ((Long, Long) -> Unit)?,
): HttpSyncKvFileFetched? {
    val checkpointFile = File(target.path + ".resume")
    val json = Json { ignoreUnknownKeys = true }
    var failures = 0
    while (true) {
        currentCoroutineContext().ensureActive()
        val saved = runCatching {
            json.decodeFromString(DownloadCheckpoint.serializer(), checkpointFile.readText())
        }.getOrNull()?.takeIf {
            it.identity == identity && it.etag.isNotBlank() && !it.etag.startsWith("W/") &&
                target.isFile && target.length() in 1..it.size
        }
        val offset = if (saved == null) 0L else target.length()
        var activeConnection: HttpURLConnection? = null
        try {
            val connection = openConnection { candidate ->
                candidate.setRequestProperty("Accept-Encoding", "identity")
                if (offset > 0) {
                    candidate.setRequestProperty("Range", "bytes=$offset-")
                    candidate.setRequestProperty("If-Range", saved!!.etag)
                }
            }
            activeConnection = connection
            val context = currentCoroutineContext()
            var moreRanges = false
            val fetched = suspendCancellableCoroutine<HttpSyncKvFileFetched?> { continuation ->
                continuation.invokeOnCancellation { connection.disconnect() }
                try {
                    context.ensureActive()
                    val code = connection.responseCode
                    if (code == 404) {
                        target.delete()
                        checkpointFile.delete()
                        continuation.resume(null)
                        return@suspendCancellableCoroutine
                    }
                    if (code == 416 && offset > 0) {
                        // Complete-but-not-verified files are verified by the payload codec before
                        // calling us. Any other 416 means the object changed or the checkpoint is bad.
                        target.delete()
                        checkpointFile.delete()
                        throw IOException("Download range is no longer available")
                    }
                    if (code != 200 && code != 206) {
                        if (code in 500..599 || code == 408) throw IOException("HTTP $code")
                        throw runtime.downloadFailure(code).also { if (code == 429) it.retryAfterMillis = retryAfterMillis(connection) }
                    }
                    val etag = connection.getHeaderField("ETag").orEmpty()
                    val append = code == 206
                    val end = if (append) {
                        connection.validatedEnd(offset, saved) ?: run {
                            target.delete()
                            checkpointFile.delete()
                            throw IOException("Invalid partial download response")
                        }
                    } else connection.contentLengthLong
                    val total = if (append) checkNotNull(saved).size else connection.contentLengthLong
                    target.parentFile?.mkdirs()
                    // A server may ignore Range or replace the object: 200 always truncates first.
                    FileOutputStream(target, append).use { output ->
                        runtime.writeCheckpoint(checkpointFile, json.encodeToString(
                            DownloadCheckpoint.serializer(), DownloadCheckpoint(identity, etag, total),
                        ))
                        val initial = if (append) offset else 0L
                        progress?.invoke(initial, total)
                        connection.inputStream.use { input ->
                            BookSyncHttp.copy(input, output, end - initial, true, { context.ensureActive() }) {
                                progress?.invoke(initial + it, total)
                            }
                        }
                        output.fd.sync()
                    }
                    context.ensureActive()
                    moreRanges = end < total
                    continuation.resume(HttpSyncKvFileFetched(
                        contentType = connection.getHeaderField("Content-Type") ?: "application/octet-stream",
                        lastModified = connection.getHeaderField("Last-Modified").orEmpty(),
                        etag = etag,
                    ))
                } catch (error: Throwable) {
                    if (continuation.isActive) continuation.resumeWithException(error)
                }
            }
            if (!moreRanges) return fetched
            // A complete chunk advances the checkpoint without spending a network retry.
            continue
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: IOException) {
            currentCoroutineContext().ensureActive()
            if (error is BookSyncHttp.TooLarge) {
                target.delete()
                checkpointFile.delete()
            }
            if (++failures >= 3) throw error
        } finally {
            activeConnection?.disconnect()
        }
        delay(500L * failures)
    }
}
