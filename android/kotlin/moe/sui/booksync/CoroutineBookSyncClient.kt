package moe.sui.booksync

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.Required
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import java.io.File
import java.io.InputStream
import java.net.URI
import kotlinx.serialization.json.JsonElement
import java.net.HttpURLConnection
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Platform callbacks supplied by the host, shared by every request from one client. */
class BookSyncRuntime(
    val call: (operation: String, payload: JsonObject) -> JsonElement,
    val configured: (String) -> URI?,
    val sameOrigin: (String, String) -> Boolean,
    val writeCheckpoint: (file: File, json: String) -> Unit,
    val downloadFailure: (status: Int) -> HttpSyncException,
)

// ----- Wire records (mirror the server JSON) ---------------------------------------------

/** One entry in a `GET /v1/kv` list response. Mirrors the server's per-key metadata shape. */
@Serializable
data class HttpSyncKvKeyMeta(
    val key: String,
    val lastModified: String,
    val etag: String,
    val size: Long,
    val contentType: String,
)

/** Body of a `GET /v1/kv` list response. */
@Serializable
data class HttpSyncKvList(
    // The server always sends both. Missing fields must never acknowledge an empty or final page.
    @Required val keys: List<HttpSyncKvKeyMeta> = emptyList(),
    @Required val truncated: Boolean = false,
    val nextCursor: String? = null,
    val storage: HttpSyncKvStorage? = null,
)

/** For limited accounts the first page of an episode's file listing includes its index size. */
@Serializable
data class HttpSyncKvStorage(
    val usedBytes: Long,
    val limitBytes: Long,
    val usedFiles: Long,
    val limitFiles: Long,
    val entryBytes: Long? = null,
) {
    init {
        require(usedBytes >= 0 && limitBytes >= 0 && usedFiles >= 0 && limitFiles >= 0)
        require(entryBytes == null || entryBytes in 0..usedBytes && usedFiles > 0)
    }
}

/** Body of a successful `PUT /v1/kv/{key}` response. */
@Serializable
data class HttpSyncKvWriteResponse(
    val key: String,
    val lastModified: String,
    val etag: String,
    val size: Long,
    val contentType: String,
)

/** Body + headers from a successful `GET /v1/kv/{key}`. */
data class HttpSyncKvFetched(
    val body: ByteArray,
    val contentType: String,
    val lastModified: String,
    val etag: String,
) {
    // ByteArray identity equality is the default and that's what we want for this struct —
    // tests compare via `key` or by decoding the body; nothing relies on structural equality.
    override fun equals(other: Any?): Boolean = this === other
    override fun hashCode(): Int = System.identityHashCode(this)
}

/** One byte range of a stored value, returned with `206 Partial Content`. */
class HttpSyncKvRange(
    val body: ByteArray,
    /** Offset of [body]'s first byte within the stored value. */
    val start: Long,
    /** Size of the whole stored value. */
    val totalSize: Long,
)

/** Headers from a successful `GET /v1/kv/{key}` streamed directly to disk. */
data class HttpSyncKvFileFetched(
    val contentType: String,
    val lastModified: String,
    val etag: String,
)

@Serializable
private data class HttpSyncMultipartStartResponse(
    val uploadId: String,
    /** Largest assembled value the server accepts. Servers before this field do not send it. */
    val maxBodyBytes: Long? = null,
)

@Serializable
private data class HttpSyncMultipartCompleteResponse(
    val key: String,
    val lastModified: String,
    val etag: String,
    val size: Long,
    val contentType: String? = null,
)

open class HttpSyncException(message: String, val httpCode: Int? = null) : Exception(message) {
    var messageResource: Int? = null
        private set

    /** With status 429: how long the server asked to wait. */
    internal var retryAfterMillis: Long? = null

    /** The request got no answer. A size limit or malformed value also has no [httpCode]. */
    var connectionLost: Boolean = false
        internal set

    /** Whether any other request would fail as well: no connection, or the server refused the token. */
    val stopsEveryRequest: Boolean get() = connectionLost || httpCode == 401

    constructor(messageResource: Int) : this("") {
        this.messageResource = messageResource
    }

    /** Shown localized through [messageResource]; [message] is the detail sync error lists keep. */
    constructor(messageResource: Int, message: String, httpCode: Int? = null) :
        this(message, httpCode) {
        this.messageResource = messageResource
    }
}

/** A body larger than the caller's limit: the blob is unusable, the connection is not at fault. */
class HttpSyncTooLargeException(key: String, maxBytes: Int) :
    HttpSyncException("Blob at $key exceeds the $maxBytes-byte download limit.")

// ----- Transport interface ---------------------------------------------------------------

/**
 * The four blob-store operations the sync code needs. An interface so unit tests fake the
 * network with an in-memory map and never touch [CoroutineBookSyncClient].
 */
interface HttpSyncKvTransport {
    /** Opaque account/server identity for caches. Null disables persisted transport caches. */
    val cacheIdentity: String? get() = null

    suspend fun put(key: String, contentType: String, body: ByteArray): HttpSyncKvWriteResponse

    /**
     * Replace only the version read by the caller, or create only if absent when [expectedEtag]
     * is null. A lost race throws [HttpSyncException] with status 412. Never fall back to [put].
     */
    suspend fun putIfUnchanged(
        key: String,
        contentType: String,
        body: ByteArray,
        expectedEtag: String?,
    ): HttpSyncKvWriteResponse = throw UnsupportedOperationException("Conditional Book Sync writes are unavailable.")

    /**
     * Uploads [file] without requiring callers to materialize it as a [ByteArray].
     * The default keeps older fakes simple; production transports should stream.
     *
     * [onByteProgress] is invoked as bytes leave the wire so callers can drive a
     * per-file progress bar. It's optional and defaults to `null` — existing callers
     * and fakes are unaffected.
     */
    suspend fun putFile(
        key: String,
        contentType: String,
        file: File,
        onByteProgress: ((bytesTransferred: Long, totalBytes: Long) -> Unit)? = null,
    ): HttpSyncKvWriteResponse = put(key, contentType, file.readBytes())

    /** Uploads [length] bytes of [file] from [offset] as the whole value of [key]. */
    suspend fun putFileSlice(
        key: String,
        contentType: String,
        file: File,
        offset: Long,
        length: Long,
        onByteProgress: ((bytesTransferred: Long, totalBytes: Long) -> Unit)? = null,
    ): HttpSyncKvWriteResponse = put(key, contentType, file.inputStream().use { input ->
        input.channel.position(offset)
        checkNotNull(BookSyncHttp.readExactly(input, Math.toIntExact(length))) { "The file ends before byte ${offset + length}." }
    })

    /** Returns `null` on `404` (key not present). All other non-2xx responses throw. */
    suspend fun get(key: String): HttpSyncKvFetched?

    /** Like [get], but aborts before retaining more than [maxBytes] in memory. */
    suspend fun getBounded(key: String, maxBytes: Int): HttpSyncKvFetched? {
        require(maxBytes >= 0)
        val fetched = get(key) ?: return null
        if (fetched.body.size > maxBytes) {
            throw HttpSyncTooLargeException(key, maxBytes)
        }
        return fetched
    }

    /**
     * Downloads [key] into [targetFile] without requiring callers to keep the body in memory.
     * The default keeps older fakes simple; production transports should stream.
     *
     * [onByteProgress] is invoked as bytes arrive so callers can drive a per-file
     * progress bar. It's optional and defaults to `null` — existing callers and fakes
     * are unaffected.
     */
    suspend fun downloadToFile(
        key: String,
        targetFile: File,
        onByteProgress: ((bytesTransferred: Long, totalBytes: Long) -> Unit)? = null,
    ): HttpSyncKvFileFetched? {
        val fetched = get(key) ?: return null
        targetFile.parentFile?.mkdirs()
        targetFile.writeBytes(fetched.body)
        return HttpSyncKvFileFetched(
            contentType = fetched.contentType,
            lastModified = fetched.lastModified,
            etag = fetched.etag,
        )
    }

    suspend fun list(
        prefix: String? = null,
        since: String? = null,
        cursor: String? = null,
        limit: Int? = null,
    ): HttpSyncKvList

    /** `204` and `404` both succeed silently — the post-condition is "this key is gone." */
    suspend fun delete(key: String)

    /**
     * Reads at most [length] bytes of [key] from [start], or its last [length] bytes when [start]
     * is null. Returns null when the key is missing, the range lies past its end, or the server
     * does not honour byte ranges — never the whole value, which may be a multi-GB archive.
     * The default suits transports without range support.
     */
    suspend fun getRange(key: String, start: Long?, length: Int): HttpSyncKvRange? = null
}

// ----- HttpURLConnection client ----------------------------------------------------------

internal const val HOSTED_BOOK_SYNC_BASE_URL = "https://seiun.moe/api/book_sync"
internal const val LEGACY_BOOK_SYNC_BASE_URL = "https://dragos.games/api/book_sync"

internal fun httpSyncCacheIdentity(baseUrl: String, bearerToken: String): String {
    // Both hosts serve the same library. Never use the local namespace to build a request.
    val endpoint = baseUrl.trimEnd('/')
    val storageBase = if (endpoint == HOSTED_BOOK_SYNC_BASE_URL) LEGACY_BOOK_SYNC_BASE_URL else endpoint
    return java.security.MessageDigest.getInstance("SHA-256")
        .digest((storageBase + "\n" + bearerToken).toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
}

/** Coroutine adapter over the Rust request rules and the shared Android HTTP transport. */
open class CoroutineBookSyncClient(
    private val runtime: BookSyncRuntime,
    private val baseUrl: String,
    private val bearerToken: String,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val multipartPartSizeBytes: Long = DEFAULT_MULTIPART_PART_SIZE_BYTES,
    private val multipartThresholdBytes: Long = DEFAULT_MULTIPART_UPLOAD_THRESHOLD_BYTES,
    private val gate: HttpSyncRequestGate = HttpSyncRequestGate.of(baseUrl),
    private val requireCurrentAccount: suspend () -> Unit = {},
) : HttpSyncKvTransport {
    override val cacheIdentity: String by lazy { httpSyncCacheIdentity(baseUrl, bearerToken) }

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    override suspend fun put(
        key: String,
        contentType: String,
        body: ByteArray,
    ): HttpSyncKvWriteResponse = putBytes(key, contentType, body, null)

    override suspend fun putIfUnchanged(
        key: String,
        contentType: String,
        body: ByteArray,
        expectedEtag: String?,
    ): HttpSyncKvWriteResponse {
        val condition = if (expectedEtag == null) {
            "If-None-Match" to "*"
        } else {
            val tag = expectedEtag.removeSurrounding("\"")
            if (!BOOK_SYNC_ETAG.matches(tag)) throw HttpSyncException("Invalid Book Sync ETag for $key.")
            "If-Match" to "\"$tag\""
        }
        return putBytes(key, contentType, body, condition)
    }

    private suspend fun putBytes(
        key: String,
        contentType: String,
        body: ByteArray,
        condition: Pair<String, String>?,
    ): HttpSyncKvWriteResponse = attempts {
        val connection = openConnection(makeRequest("put") {
            put("key", key)
            put("contentType", contentType)
        })
        connection.doOutput = true
        try {
            condition?.let { (name, value) -> connection.setRequestProperty(name, value) }
            val context = currentCoroutineContext()
            connection.runCancellable {
                connection.outputStream.use { it.write(body) }
                context.ensureActive()
                val (code, raw) = readBody(connection)
                context.ensureActive()
                if (code !in 200..299) throw httpFailure(connection, code, raw)
                json.decodeFromString(HttpSyncKvWriteResponse.serializer(), raw)
            }
        } catch (e: HttpSyncException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw requestFailure(e)
        } finally {
            connection.disconnect()
        }
    }.also { requireCurrentAccount() }

    override suspend fun putFile(
        key: String,
        contentType: String,
        file: File,
        onByteProgress: ((bytesTransferred: Long, totalBytes: Long) -> Unit)?,
    ): HttpSyncKvWriteResponse = withContext(ioDispatcher) {
        if (file.length() > multipartThresholdBytes) {
            return@withContext putFileMultipart(key, contentType, file, onByteProgress)
        }
        attempts { putFileSingleRequest(key, contentType, file, 0, file.length(), onByteProgress) }
    }.also { requireCurrentAccount() }

    override suspend fun putFileSlice(
        key: String,
        contentType: String,
        file: File,
        offset: Long,
        length: Long,
        onByteProgress: ((bytesTransferred: Long, totalBytes: Long) -> Unit)?,
    ): HttpSyncKvWriteResponse = attempts {
        putFileSingleRequest(key, contentType, file, offset, length, onByteProgress)
    }.also { requireCurrentAccount() }

    private suspend fun putFileSingleRequest(
        key: String,
        contentType: String,
        file: File,
        offset: Long,
        totalBytes: Long,
        onByteProgress: ((bytesTransferred: Long, totalBytes: Long) -> Unit)?,
    ): HttpSyncKvWriteResponse {
        val connection = openConnection(makeRequest("put") {
            put("key", key)
            put("contentType", contentType)
        })
        connection.doOutput = true
        connection.setFixedLengthStreamingMode(totalBytes)
        return try {
            val context = currentCoroutineContext()
            connection.runCancellable {
                onByteProgress?.invoke(0, totalBytes)
                file.inputStream().use { input ->
                    input.channel.position(offset)
                    connection.outputStream.buffered(DEFAULT_STREAM_BUFFER_SIZE).use { output ->
                        BookSyncHttp.copy(input, output, totalBytes, false, { context.ensureActive() }) {
                            onByteProgress?.invoke(it, totalBytes)
                        }
                    }
                }
                context.ensureActive()
                val (code, raw) = readBody(connection)
                context.ensureActive()
                if (code !in 200..299) throw httpFailure(connection, code, raw)
                json.decodeFromString(HttpSyncKvWriteResponse.serializer(), raw)
            }
        } catch (e: HttpSyncException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw requestFailure(e)
        } finally {
            connection.disconnect()
        }
    }

    private suspend fun putFileMultipart(
        key: String,
        contentType: String,
        file: File,
        onByteProgress: ((bytesTransferred: Long, totalBytes: Long) -> Unit)?,
    ): HttpSyncKvWriteResponse {
        require(multipartPartSizeBytes in 1..MAX_MULTIPART_PART_SIZE_BYTES) {
            "multipartPartSizeBytes must be between 1 and $MAX_MULTIPART_PART_SIZE_BYTES."
        }
        var uploadId: String? = null
        try {
            val started = attempts { startMultipartUpload(key, contentType) }
            uploadId = started.uploadId
            // Said before the parts are sent, not after all of them.
            if (started.maxBodyBytes != null && file.length() > started.maxBodyBytes) {
                throw HttpSyncException("The sync server accepts at most ${started.maxBodyBytes} bytes per file.", httpCode = 413)
            }
            val parts = uploadMultipartParts(uploadId, file, onByteProgress)
            currentCoroutineContext().ensureActive()
            return attempts { completeMultipartUpload(uploadId, parts, fallbackContentType = contentType) }
        } catch (e: CancellationException) {
            uploadId?.let { cancelMultipartUploadQuietly(it) }
            throw e
        } catch (e: HttpSyncException) {
            uploadId?.let { cancelMultipartUploadQuietly(it) }
            throw e
        } catch (e: Exception) {
            uploadId?.let { cancelMultipartUploadQuietly(it) }
            throw requestFailure(e)
        }
    }

    private suspend fun startMultipartUpload(key: String, contentType: String): HttpSyncMultipartStartResponse {
        val request = makeRequest("multipart-start") {
            put("key", key)
            put("contentType", contentType)
        }
        val body = checkNotNull(request.body).toByteArray(Charsets.UTF_8)
        val connection = openConnection(request)
        connection.doOutput = true
        connection.setFixedLengthStreamingMode(body.size)
        try {
            val context = currentCoroutineContext()
            return connection.runCancellable {
                connection.outputStream.use { it.write(body) }
                context.ensureActive()
                val (code, raw) = readBody(connection)
                context.ensureActive()
                if (code !in 200..299) throw httpFailure(connection, code, raw)
                json.decodeFromString(HttpSyncMultipartStartResponse.serializer(), raw)
            }
        } finally {
            connection.disconnect()
        }
    }

    private suspend fun uploadMultipartParts(
        uploadId: String,
        file: File,
        onByteProgress: ((bytesTransferred: Long, totalBytes: Long) -> Unit)?,
    ): List<Int> {
        val parts = mutableListOf<Int>()
        var partNumber = 1
        val totalFileBytes = file.length()
        var remainingFileBytes = totalFileBytes
        // Bytes already accounted for by completed parts — the per-part counter is
        // offset by this so the callback reports whole-file progress, not per-part.
        var transferredFileBytes = 0L
        onByteProgress?.invoke(0, totalFileBytes)
        file.inputStream().use { input ->
            while (remainingFileBytes > 0L) {
                currentCoroutineContext().ensureActive()
                val partLength = minOf(multipartPartSizeBytes, remainingFileBytes)
                attempts {
                    input.channel.position(transferredFileBytes)
                    uploadMultipartPart(
                        uploadId,
                        partNumber,
                        input,
                        partLength,
                        transferredFileBytes,
                        totalFileBytes,
                        onByteProgress,
                    )
                }
                parts += partNumber
                partNumber += 1
                remainingFileBytes -= partLength
                transferredFileBytes += partLength
            }
        }
        return parts
    }

    private suspend fun uploadMultipartPart(
        uploadId: String,
        partNumber: Int,
        input: InputStream,
        partLength: Long,
        transferredFileBytesBefore: Long,
        totalFileBytes: Long,
        onByteProgress: ((bytesTransferred: Long, totalBytes: Long) -> Unit)?,
    ) {
        val connection = openConnection(makeRequest("multipart-part") {
            put("uploadId", uploadId)
            put("partNumber", partNumber)
        })
        connection.doOutput = true
        connection.setFixedLengthStreamingMode(partLength)
        try {
            val context = currentCoroutineContext()
            connection.runCancellable {
                connection.outputStream.buffered(DEFAULT_STREAM_BUFFER_SIZE).use { output ->
                    BookSyncHttp.copy(input, output, partLength, false, { context.ensureActive() }) {
                        onByteProgress?.invoke(transferredFileBytesBefore + it, totalFileBytes)
                    }
                }
                context.ensureActive()
                val (code, raw) = readBody(connection)
                context.ensureActive()
                if (code !in 200..299) throw httpFailure(connection, code, raw)
            }
        } finally {
            connection.disconnect()
        }
    }

    private suspend fun completeMultipartUpload(
        uploadId: String,
        parts: List<Int>,
        fallbackContentType: String,
    ): HttpSyncKvWriteResponse {
        val request = makeRequest("multipart-complete") {
            put("uploadId", uploadId)
            put("parts", JsonArray(parts.map { JsonPrimitive(it) }))
        }
        val body = checkNotNull(request.body).toByteArray(Charsets.UTF_8)
        val connection = openConnection(request)
        connection.doOutput = true
        // The server joins and hashes every part before it answers, minutes for the largest ones.
        // Giving up earlier would upload the whole archive again.
        connection.readTimeout = MULTIPART_COMPLETE_TIMEOUT_MS
        connection.setFixedLengthStreamingMode(body.size)
        try {
            val context = currentCoroutineContext()
            return connection.runCancellable {
                connection.outputStream.use { it.write(body) }
                context.ensureActive()
                val (code, raw) = readBody(connection)
                context.ensureActive()
                if (code !in 200..299) throw httpFailure(connection, code, raw)
                val response = json.decodeFromString(HttpSyncMultipartCompleteResponse.serializer(), raw)
                HttpSyncKvWriteResponse(
                    key = response.key,
                    lastModified = response.lastModified,
                    etag = response.etag,
                    size = response.size,
                    contentType = response.contentType ?: fallbackContentType,
                )
            }
        } finally {
            connection.disconnect()
        }
    }

    private suspend fun cancelMultipartUploadQuietly(uploadId: String) {
        runCatching {
            val connection = openConnection(makeRequest("multipart-abort") { put("uploadId", uploadId) })
            try {
                connection.responseCode
            } finally {
                connection.disconnect()
            }
        }
        // Best effort only; the user-facing error should be the original upload failure.
    }

    override suspend fun get(key: String): HttpSyncKvFetched? = getWithLimit(key, maxBytes = null)

    override suspend fun getBounded(key: String, maxBytes: Int): HttpSyncKvFetched? {
        require(maxBytes >= 0)
        return getWithLimit(key, maxBytes)
    }

    private suspend fun getWithLimit(key: String, maxBytes: Int?): HttpSyncKvFetched? = attempts {
        val connection = connectGet(makeRequest("get") { put("key", key) })
        connection.readResponse {
            val code = connection.responseCode
            if (code == 404) return@readResponse null
            if (code !in 200..299) {
                val raw = (connection.errorStream ?: connection.inputStream)
                    ?.use { BookSyncHttp.readLimited(it, MAX_RESPONSE_BYTES).toString(Charsets.UTF_8) }
                    .orEmpty()
                throw httpFailure(connection, code, raw)
            }
            // Defensive null check: per HTTP spec a 2xx with a body always has a non-null
            // inputStream, but a misbehaving proxy / Cloudflare worker could return 200 with
            // an empty payload, and dereferencing would NPE under that pathology.
            val declaredLength = connection.contentLengthLong
            if (maxBytes != null && declaredLength > maxBytes) {
                throw HttpSyncTooLargeException(key, maxBytes)
            }
            val body = connection.inputStream?.use { input ->
                if (maxBytes == null) input.readBytes() else try {
                    BookSyncHttp.readLimited(input, maxBytes)
                } catch (_: BookSyncHttp.TooLarge) {
                    throw HttpSyncTooLargeException(key, maxBytes)
                }
            } ?: byteArrayOf()
            HttpSyncKvFetched(
                body = body,
                contentType = connection.getHeaderField("Content-Type")
                    ?: "application/octet-stream",
                lastModified = connection.getHeaderField("Last-Modified") ?: "",
                etag = connection.getHeaderField("ETag") ?: "",
            )
        }
    }.also { requireCurrentAccount() }

    override suspend fun downloadToFile(
        key: String,
        targetFile: File,
        onByteProgress: ((bytesTransferred: Long, totalBytes: Long) -> Unit)?,
    ): HttpSyncKvFileFetched? =
        attempts {
            try {
                downloadHttpSyncFile(
                    runtime = runtime,
                    target = targetFile,
                    identity = "$cacheIdentity\n$key",
                    openConnection = { configure -> openGet(makeRequest("get") { put("key", key) }, configure) },
                    progress = onByteProgress,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: HttpSyncException) {
                throw error
            } catch (error: Exception) {
                throw requestFailure(error)
            }
        }.also { requireCurrentAccount() }

    override suspend fun getRange(key: String, start: Long?, length: Int): HttpSyncKvRange? = attempts {
        require(length > 0) { "Range length must be positive." }
        require(start == null || start >= 0) { "Range start must not be negative." }
        val connection = connectGet(makeRequest("range") {
            put("key", key)
            put("start", start)
            put("length", length)
        })
        try {
            val code = connection.runCancellable { connection.responseCode }
            // 200 means the range was ignored: closing here never reads the whole value.
            if (code == 404 || code == 416 || code == 200) return@attempts null
            if (code != 206) {
                val raw = (connection.errorStream ?: connection.inputStream)
                    ?.use { BookSyncHttp.readLimited(it, MAX_RESPONSE_BYTES).toString(Charsets.UTF_8) }
                    .orEmpty()
                throw httpFailure(connection, code, raw)
            }
            val range = try {
                runtime.call("sync.content-range", buildJsonObject {
                    put("header", connection.getHeaderField("Content-Range").orEmpty())
                    put("start", start)
                    put("length", length)
                    put("contentLength", connection.contentLengthLong.takeIf { it >= 0 })
                }).jsonObject
            } catch (_: Exception) {
                throw HttpSyncException("Invalid partial response for $key.")
            }
            val expected = range.getValue("length").jsonPrimitive.int
            val body = connection.runCancellable {
                connection.inputStream.use { input -> BookSyncHttp.readExactly(input, expected) }
            } ?: throw HttpSyncException("Incomplete partial response for $key.")
            HttpSyncKvRange(
                body = body,
                start = range.getValue("start").jsonPrimitive.long,
                totalSize = range.getValue("total").jsonPrimitive.long,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: HttpSyncException) {
            throw e
        } catch (e: Exception) {
            throw requestFailure(e)
        } finally {
            connection.disconnect()
        }
    }.also { requireCurrentAccount() }

    override suspend fun list(
        prefix: String?,
        since: String?,
        cursor: String?,
        limit: Int?,
    ): HttpSyncKvList = attempts {
        val connection = connectGet(makeRequest("list") {
            put("prefix", prefix)
            put("since", since)
            put("cursor", cursor)
            put("limit", limit)
        })
        connection.readResponse {
            val (code, raw) = readBody(connection)
            if (code !in 200..299) throw httpFailure(connection, code, raw)
            val page = json.decodeFromString(HttpSyncKvList.serializer(), raw)
            // The KV server orders by key and uses the final key as its continuation cursor.
            var previous = cursor.orEmpty()
            for (row in page.keys) {
                if (row.key.isBlank() || row.key <= previous || row.etag.isBlank()) {
                    throw HttpSyncException("Invalid Book Sync listing metadata.")
                }
                previous = row.key
            }
            val expected = if (page.truncated) page.keys.lastOrNull()?.key else null
            if ((page.truncated && expected == null) || page.nextCursor != expected) {
                throw HttpSyncException("Invalid Book Sync listing cursor.")
            }
            page
        }
    }.also { requireCurrentAccount() }

    override suspend fun delete(key: String) {
        attempts {
            val connection = openConnection(makeRequest("delete") { put("key", key) })
            try {
                val code = connection.responseCode
                // 204 (deleted) and 404 (already gone) both satisfy the post-condition.
                if (code == 204 || code == 404) return@attempts
                val raw = (connection.errorStream ?: connection.inputStream)
                    ?.use { BookSyncHttp.readLimited(it, MAX_RESPONSE_BYTES).toString(Charsets.UTF_8) }
                    .orEmpty()
                throw httpFailure(connection, code, raw)
            } catch (e: HttpSyncException) {
                throw e
            } catch (e: Exception) {
                throw HttpSyncException(e.message ?: "Book Sync request failed.")
            } finally {
                connection.disconnect()
            }
        }
        requireCurrentAccount()
    }

    private data class Request(
        val url: String,
        val method: String,
        val headers: JsonObject,
        val body: String?,
    )

    private fun makeRequest(
        action: String,
        options: JsonObjectBuilder.() -> Unit,
    ): Request {
        val result = runtime.call("sync.request", buildJsonObject {
            put("baseUrl", baseUrl)
            put("bearerToken", bearerToken)
            put("action", action)
            options()
        }).jsonObject
        return Request(
            url = result.getValue("url").jsonPrimitive.content,
            method = result.getValue("method").jsonPrimitive.content,
            headers = result.getValue("headers").jsonObject,
            body = result.getValue("body").jsonPrimitive.contentOrNull,
        )
    }

    /** Replay read headers only within the configured origin. Writes are never redirected. */
    private suspend fun openGet(
        request: Request,
        configure: (HttpURLConnection) -> Unit = {},
    ): HttpURLConnection {
        var current = request
        repeat(6) {
            val connection = openConnection(current)
            try {
                configure(connection)
                val code = connection.runCancellable { connection.responseCode }
                if (code !in setOf(301, 302, 303, 307, 308)) return connection
                val location = connection.getHeaderField("Location") ?: throw HttpSyncException("Invalid sync redirect", code)
                val next = java.net.URI(current.url).resolve(location)
                if (!runtime.sameOrigin(current.url, next.toString())) {
                    throw HttpSyncException("Sync server redirected to a different origin", code)
                }
                current = current.copy(url = next.toString())
            } catch (error: Throwable) {
                connection.disconnect()
                throw error
            }
            connection.disconnect()
        }
        throw HttpSyncException("Too many sync redirects")
    }

    /**
     * [openGet] for a caller that does not try again. It waits for the answer's status itself, so a
     * server that cannot be reached fails here and not where the answer is read.
     */
    private suspend fun connectGet(request: Request): HttpURLConnection = try {
        openGet(request)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: HttpSyncException) {
        throw error
    } catch (error: Exception) {
        throw requestFailure(error)
    }

    /**
     * Waits as long as a rate limit asks and tries again. Every other answer goes to the caller at
     * once. In particular 413 is about the file, not the moment: the caller remembers it.
     */
    private suspend fun <T> attempts(request: suspend CoroutineScope.() -> T): T = withContext(ioDispatcher) {
        repeat(RATE_LIMIT_RETRIES) { attempt ->
            try {
                return@withContext request()
            } catch (limited: HttpSyncException) {
                if (limited.httpCode != 429) throw limited
                gate.block(limited.retryAfterMillis ?: (2_000L shl attempt).coerceAtMost(30_000L))
            }
        }
        request()
    }

    private suspend fun openConnection(request: Request): HttpURLConnection {
        gate.await()
        requireCurrentAccount()
        val url = runtime.configured(request.url) ?: throw IOException("Invalid sync endpoint")
        return BookSyncHttp.open(
            url.toURL(), request.method, request.headers.mapValues { it.value.jsonPrimitive.content },
            15_000, 30_000,
        )
    }

    private fun readBody(connection: HttpURLConnection): Pair<Int, String> {
        val code = connection.responseCode
        val stream = if (code in 200..299) connection.inputStream else connection.errorStream
        val body = stream?.use { BookSyncHttp.readLimited(it, MAX_RESPONSE_BYTES).toString(Charsets.UTF_8) }.orEmpty()
        return code to body
    }

    /**
     * Some URL connections serialize disconnect() behind a blocked body read. Keep the read and
     * cleanup off the waiting continuation so an offline deadline can return the queued result.
     * Only in-memory GETs use this path. A late response cannot write a file or publish a value.
     */
    private suspend fun <T> HttpURLConnection.readResponse(block: () -> T): T =
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation {
                Dispatchers.IO.dispatch(kotlin.coroutines.EmptyCoroutineContext, Runnable { disconnect() })
            }
            Dispatchers.IO.dispatch(continuation.context, Runnable {
                if (!continuation.isActive) return@Runnable
                val result = runCatching {
                    try {
                        block()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: HttpSyncException) {
                        throw e
                    } catch (e: Exception) {
                        throw requestFailure(e)
                    } finally {
                        disconnect()
                    }
                }
                if (continuation.isActive) continuation.resumeWith(result)
            })
        }

    private suspend fun <T> HttpURLConnection.runCancellable(block: () -> T): T =
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation {
                Dispatchers.IO.dispatch(kotlin.coroutines.EmptyCoroutineContext, Runnable { disconnect() })
            }
            try {
                val result = block()
                if (continuation.isActive) {
                    continuation.resume(result)
                }
            } catch (e: Throwable) {
                if (continuation.isActive) {
                    continuation.resumeWithException(e)
                }
            }
        }

    private fun httpFailure(connection: HttpURLConnection, code: Int, rawBody: String) =
        HttpSyncException(parseError(code, rawBody), httpCode = code)
            .also { if (code == 429) it.retryAfterMillis = retryAfterMillis(connection) }

    private fun parseError(code: Int, rawBody: String): String =
        runtime.call("sync.error-message", buildJsonObject {
            put("status", code)
            put("rawBody", rawBody)
        }).jsonPrimitive.content

    /**
     * Turns raw JVM I/O exceptions into messages a user can act on. The transport sees
     * these as `e.message` from `HttpURLConnection`, which is fine for Logcat but useless
     * for an in-app error toast ("Failed to connect to ...example.com/...: connect failed:
     * ENETUNREACH (Network is unreachable)" is not friendly).
     */
    private fun requestFailure(e: Throwable): HttpSyncException = HttpSyncException(friendlyMessage(e)).also {
        it.connectionLost = e is IOException && e !is BookSyncHttp.TooLarge
    }

    private fun friendlyMessage(e: Throwable): String {
        val raw = e.message.orEmpty()
        return when (e) {
            is java.net.UnknownHostException ->
                "Can't reach the sync server — check your network or the base URL."
            is java.net.ConnectException ->
                "Sync server is not reachable (connection refused). Is it up?"
            is java.net.SocketTimeoutException ->
                "Sync request timed out. Network is too slow or the server is hung."
            is javax.net.ssl.SSLException ->
                "TLS handshake with the sync server failed (${raw.ifBlank { "unknown SSL error" }})."
            is java.io.IOException -> {
                val lower = raw.lowercase()
                when {
                    "network is unreachable" in lower || "enetunreach" in lower ->
                        "No network — try again when you're back online."
                    "permission denied" in lower ->
                        "Network permission denied. Restart the app or check system settings."
                    else -> "Network error: ${raw.ifBlank { e.javaClass.simpleName }}."
                }
            }
            is kotlinx.serialization.SerializationException ->
                "Sync server returned malformed JSON. Either the URL is wrong or the server crashed."
            else -> raw.ifBlank { "Book Sync request failed (${e.javaClass.simpleName})." }
        }
    }

}

private val BOOK_SYNC_ETAG = Regex("sha256:[0-9a-f]{64}")
private const val MAX_RESPONSE_BYTES = 8 * 1024 * 1024
private const val RATE_LIMIT_RETRIES = 5
private const val DEFAULT_STREAM_BUFFER_SIZE = 64 * 1024
private const val MULTIPART_COMPLETE_TIMEOUT_MS = 5 * 60_000
private const val MAX_MULTIPART_PART_SIZE_BYTES = 64L * 1024L * 1024L
internal const val DEFAULT_MULTIPART_PART_SIZE_BYTES = MAX_MULTIPART_PART_SIZE_BYTES
internal const val DEFAULT_MULTIPART_UPLOAD_THRESHOLD_BYTES = MAX_MULTIPART_PART_SIZE_BYTES
