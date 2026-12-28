package moe.sui.booksync

import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Archives too large for one value on the server, in the format the iOS app introduced: the usual
 * manifest at `books/{id}/payload.parts.v1` (or `epub.parts.v1`) and the archive cut into
 * `book-parts/v1/{id}/{archive sha256}/{n}.part`. Clients that do not know the format ignore both.
 * Every part key follows from the verified archive identity, so no list of addresses is trusted.
 *
 * The sizes are fixed by the format; tests use smaller ones on both sides.
 */
class HttpSyncBookParts(
    /** Archives above this are stored in parts. The server assembles at most this much in one value. */
    val thresholdBytes: Long = 900L * 1024 * 1024,
    private val partBytes: Int = 32 * 1024 * 1024,
) {
    init {
        require(thresholdBytes >= 0 && partBytes in 1..32 * 1024 * 1024)
    }

    /**
     * Uploads every part the server does not already hold with this content. The caller publishes
     * the manifest only afterwards, so an interrupted upload is invisible and the next one of the
     * same archive goes on where it stopped.
     */
    internal suspend fun upload(
        transport: HttpSyncKvTransport,
        archive: File,
        syncId: String,
        archiveSha256: String,
        invalidPagination: () -> HttpSyncException,
        onByteProgress: ((bytesTransferred: Long, totalBytes: Long) -> Unit)? = null,
    ) {
        val prefix = prefix(syncId, archiveSha256)
        val stored = listBookSyncKeys(transport, prefix, invalidPagination).associateBy { it.key }
        val size = archive.length()
        var offset = 0L
        onByteProgress?.invoke(0, size)
        while (offset < size) {
            currentCoroutineContext().ensureActive()
            val key = prefix + "${offset / partBytes}.part"
            val length = minOf(partBytes.toLong(), size - offset)
            val etag = sliceSha256(archive, offset, length)
            if (stored[key]?.let { it.etag == etag && it.size == length } != true) {
                val start = offset
                val receipt = transport.putFileSlice(key, "application/octet-stream", archive, start, length) { sent, _ ->
                    onByteProgress?.invoke(start + sent, size)
                }
                if (receipt.size != length || receipt.etag != etag) {
                    throw HttpSyncException("Book Sync could not verify part $key.")
                }
            }
            offset += length
            onByteProgress?.invoke(offset, size)
        }
    }

    /**
     * Assembles the archive [manifest] describes into [archive], going on after the last whole
     * part a stopped download left there. The caller verifies the finished file's hash and deletes
     * it when it does not match.
     */
    internal suspend fun download(
        transport: HttpSyncKvTransport,
        archive: File,
        syncId: String,
        manifest: HttpSyncPayloadManifest,
        missingPart: (String) -> HttpSyncException,
        onByteProgress: ((bytesTransferred: Long, totalBytes: Long) -> Unit)? = null,
    ) {
        val prefix = prefix(syncId, manifest.sha256)
        val part = File(archive.path + ".part")
        var offset = archive.length().coerceAtMost(manifest.sizeBytes) / partBytes * partBytes
        RandomAccessFile(archive, "rw").use { it.setLength(offset) }
        onByteProgress?.invoke(offset, manifest.sizeBytes)
        while (offset < manifest.sizeBytes) {
            val name = "${offset / partBytes}.part"
            val length = minOf(partBytes.toLong(), manifest.sizeBytes - offset)
            val start = offset
            transport.downloadToFile(prefix + name, part) { received, _ ->
                onByteProgress?.invoke(start + received, manifest.sizeBytes)
            } ?: throw missingPart("Part $name of $syncId is missing on the server.")
            val received = part.length()
            if (received == length) {
                currentCoroutineContext().ensureActive()
                FileOutputStream(archive, true).use { output ->
                    part.inputStream().use { it.copyTo(output, COPY_BUFFER_BYTES) }
                    output.fd.sync()
                }
            }
            part.delete()
            File(part.path + ".resume").delete()
            if (received != length) throw HttpSyncException("Part $name of $syncId has $received bytes instead of $length.")
            offset += length
        }
    }

    companion object {
        internal const val PREFIX = "book-parts/"
        private const val COPY_BUFFER_BYTES = 1024 * 1024

        internal fun prefix(syncId: String, archiveSha256: String): String =
            "${PREFIX}v1/$syncId/${archiveSha256.removePrefix("sha256:")}/"

        private fun sliceSha256(file: File, offset: Long, length: Long): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                input.channel.position(offset)
                val buffer = ByteArray(COPY_BUFFER_BYTES)
                var remaining = length
                while (remaining > 0) {
                    val read = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                    if (read < 0) throw HttpSyncException("The book archive changed while uploading.")
                    digest.update(buffer, 0, read)
                    remaining -= read
                }
            }
            return "sha256:" + digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}

/** A fresh prefix listing; it never acknowledges keys in the library-wide delta index. */
internal suspend fun listBookSyncKeys(
    transport: HttpSyncKvTransport,
    prefix: String,
    invalidPagination: () -> HttpSyncException,
): List<HttpSyncKvKeyMeta> = listBookSyncInventory(transport, prefix, invalidPagination).keys

/** Keep the first page's account snapshot even when the file list spans several pages. */
internal suspend fun listBookSyncInventory(
    transport: HttpSyncKvTransport,
    prefix: String,
    invalidPagination: () -> HttpSyncException,
): HttpSyncKvList {
    val keys = mutableListOf<HttpSyncKvKeyMeta>()
    val cursors = mutableSetOf<String>()
    var cursor: String? = null
    var storage: HttpSyncKvStorage? = null
    do {
        val page = transport.list(prefix = prefix, cursor = cursor, limit = 200)
        if (cursor == null) storage = page.storage
        keys += page.keys
        if (!page.truncated) return HttpSyncKvList(keys, storage = storage)
        cursor = page.nextCursor?.takeIf { it.isNotBlank() && cursors.add(it) }
            ?: throw invalidPagination()
    } while (true)
}
