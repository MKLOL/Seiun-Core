package moe.sui.booksync

import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
enum class HttpSyncContentType {
    @SerialName("epub") Epub,
    @SerialName("mokuro") Mokuro;

    fun toLocal(): ContentType = when (this) {
        Epub -> ContentType.Epub
        Mokuro -> ContentType.Mokuro
    }

    companion object {
        fun fromLocal(content: ContentType): HttpSyncContentType = when (content) {
            ContentType.Epub -> Epub
            ContentType.Mokuro -> Mokuro
        }
    }
}

@Serializable
data class HttpSyncPayloadManifest(
    /** `sha256:<hex>` of the zip bytes — same shape the server stamps on PUT etags. */
    val sha256: String,
    val sizeBytes: Long,
    /** The local folder name used at import time. Receiving devices reuse this. */
    val originalName: String,
    val format: HttpSyncContentType,
    /** Cross-platform hash of sorted static paths + bytes (independent of ZIP metadata). */
    val contentSha256: String? = null,
)

/** Small cover of a manga, bound to the archive it was made from. */
internal fun mangaCoverKey(syncId: String, archiveSha256: String): String =
    "books/$syncId/cover/${archiveSha256.removePrefix("sha256:")}"

internal fun payloadZipKey(syncId: String): String = "books/$syncId/payload.zip"
internal fun payloadManifestKey(syncId: String): String = "books/$syncId/payload.manifest"
internal fun epubZipKey(syncId: String): String = "books/$syncId/epub.zip"
internal fun epubManifestKey(syncId: String): String = "books/$syncId/epub.manifest"

data class HttpSyncPayloadKeys(
    val zip: String,
    val manifest: String,
) {
    /** The archive is stored as [HttpSyncBookParts]; [zip] then names the book, not a stored value. */
    val split: Boolean get() = isSplitManifest(manifest)

    companion object {
        private const val PARTS_MANIFEST_SUFFIX = ".parts.v1"

        internal fun isSplitManifest(key: String): Boolean = key.endsWith(PARTS_MANIFEST_SUFFIX)

        /** Where the manifest of a book stored in parts lives. */
        fun split(format: HttpSyncContentType, syncId: String): HttpSyncPayloadKeys {
            val name = if (format == HttpSyncContentType.Mokuro) "payload" else "epub"
            val key = "books/$syncId/$name$PARTS_MANIFEST_SUFFIX"
            return HttpSyncPayloadKeys(zip = key, manifest = key)
        }

        fun forFormat(format: HttpSyncContentType, syncId: String): HttpSyncPayloadKeys =
            when (format) {
                HttpSyncContentType.Mokuro -> HttpSyncPayloadKeys(
                    zip = payloadZipKey(syncId),
                    manifest = payloadManifestKey(syncId),
                )
                HttpSyncContentType.Epub -> HttpSyncPayloadKeys(
                    zip = epubZipKey(syncId),
                    manifest = epubManifestKey(syncId),
                )
            }

        /** Android 0.11 wrote EPUBs to the original shared Mokuro key pair. */
        fun legacy(syncId: String): HttpSyncPayloadKeys = HttpSyncPayloadKeys(
            zip = payloadZipKey(syncId),
            manifest = payloadManifestKey(syncId),
        )
    }
}

/** Transfer only immutable ZIPs. The reader owns staging, disk budgets and installation. */
internal class BookArchives(
    private val parts: HttpSyncBookParts,
    private val invalidPagination: () -> HttpSyncException,
    private val missingPart: (String) -> HttpSyncException,
    private val changedElsewhere: () -> HttpSyncException,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    suspend fun upload(
        transport: HttpSyncKvTransport,
        zipFile: File,
        syncId: String,
        keys: HttpSyncPayloadKeys,
        manifest: HttpSyncPayloadManifest,
        remoteManifest: HttpSyncPayloadManifest?,
        onByteProgress: ((Long, Long) -> Unit)?,
        tooLarge: () -> HttpSyncException,
    ) {
        // A refusal applies to this archive, never to a later manifest or catalogue operation.
        try {
            if (keys.split) {
                parts.upload(transport, zipFile, syncId, manifest.sha256, invalidPagination, onByteProgress)
            } else {
                transport.putFile(keys.zip, "application/zip", zipFile, onByteProgress)
            }
        } catch (error: HttpSyncException) {
            throw if (error.httpCode == 413) tooLarge() else error
        }
        // Parts are invisible until their manifest exists, and sending them takes minutes in
        // which another device can publish its own edition.
        if (keys.split && (fetchManifest(transport, syncId, HttpSyncPayloadKeys.forFormat(manifest.format, syncId)) != null ||
                fetchManifest(transport, syncId, keys) != remoteManifest)
        ) {
            throw changedElsewhere()
        }
        publishVerifiedContentSha(transport, keys, manifest)
    }

    suspend fun download(
        transport: HttpSyncKvTransport,
        zipFile: File,
        syncId: String,
        keys: HttpSyncPayloadKeys,
        manifest: HttpSyncPayloadManifest,
        onByteProgress: ((Long, Long) -> Unit)?,
        checkFreeSpace: (downloaded: Long) -> Unit,
    ) {
        val alreadyComplete = zipFile.isFile && zipFile.length() == manifest.sizeBytes &&
            sha256Hex(zipFile) == manifest.sha256
        if (!alreadyComplete && zipFile.length() >= manifest.sizeBytes) {
            zipFile.delete()
            File(zipFile.path + ".resume").delete()
        }
        checkFreeSpace(zipFile.length())
        if (!alreadyComplete) {
            if (keys.split) {
                parts.download(transport, zipFile, syncId, manifest, missingPart, onByteProgress)
            } else {
                transport.downloadToFile(keys.zip, zipFile, onByteProgress)
                    ?: throw HttpSyncException("Payload zip missing for $syncId (manifest existed).")
            }
        } else {
            onByteProgress?.invoke(manifest.sizeBytes, manifest.sizeBytes)
        }
        val actualSize = zipFile.length()
        if (actualSize != manifest.sizeBytes) {
            zipFile.delete()
            File(zipFile.path + ".resume").delete()
            throw HttpSyncException(
                "Payload zip for $syncId has $actualSize bytes; manifest declares ${manifest.sizeBytes}.",
            )
        }
        // Validate sha256 before unpacking — a corrupted zip should fail loud, not produce a
        // half-imported book directory.
        val actualSha = if (alreadyComplete) manifest.sha256 else sha256Hex(zipFile)
        if (actualSha != manifest.sha256) {
            zipFile.delete()
            File(zipFile.path + ".resume").delete()
            throw HttpSyncException(
                "Payload zip for $syncId failed sha256 check (expected ${manifest.sha256}, got $actualSha).",
            )
        }
        currentCoroutineContext().ensureActive()
    }

    /**
     * Republishes [verified] only while the server still serves byte-for-byte the manifest the
     * archive was checked against ([verifiedAgainst], its raw body). Another device may have
     * published a new archive during this download; overwriting its manifest with the old sha256
     * and size would break the book for every device until that publisher syncs again. The raw
     * bytes are compared rather than decoded fields so a rewrite this client cannot represent
     * (an unknown field, a different note) is never clobbered either. The KV API has no
     * conditional PUT, so this re-fetch is the narrowest window available. A failed repair just
     * repeats on the next sync.
     */
    suspend fun repairManifest(
        transport: HttpSyncKvTransport,
        keys: HttpSyncPayloadKeys,
        verifiedAgainst: ByteArray,
        verified: HttpSyncPayloadManifest,
    ) {
        try {
            val current = transport.get(keys.manifest) ?: return
            if (!current.body.contentEquals(verifiedAgainst)) return
            publishVerifiedContentSha(transport, keys, verified)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // The archive is verified and unpacked; only the server-side note is stale.
        }
    }

    /**
     * Fetches just the remote manifest (no payload). Returns `null` if the server has no
     * manifest for this book. Throws on network / 5xx errors.
     */
    suspend fun fetchManifest(
        transport: HttpSyncKvTransport,
        syncId: String,
        keys: HttpSyncPayloadKeys = HttpSyncPayloadKeys.legacy(syncId),
    ): HttpSyncPayloadManifest? {
        val fetched = transport.get(keys.manifest) ?: return null
        return decodeManifest(syncId, fetched)
    }

    fun decodeManifest(syncId: String, fetched: HttpSyncKvFetched): HttpSyncPayloadManifest =
        runCatching {
            json.decodeFromString(
                HttpSyncPayloadManifest.serializer(),
                fetched.body.toString(Charsets.UTF_8),
            )
        }.getOrElse { error ->
            throw HttpSyncException("Manifest for $syncId: malformed JSON (${error.message})")
        }

    /** Publish a content hash only after it was computed from the verified remote ZIP. */
    internal suspend fun publishVerifiedContentSha(
        transport: HttpSyncKvTransport,
        keys: HttpSyncPayloadKeys,
        manifest: HttpSyncPayloadManifest,
    ) {
        require(manifest.contentSha256 != null)
        transport.put(
            key = keys.manifest,
            contentType = "application/json; charset=utf-8",
            body = json.encodeToString(HttpSyncPayloadManifest.serializer(), manifest).toByteArray(),
        )
    }

    private suspend fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered(64 * 1024).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                currentCoroutineContext().ensureActive()
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return "sha256:" + digest.digest().joinToString("") { "%02x".format(it) }
    }
}
