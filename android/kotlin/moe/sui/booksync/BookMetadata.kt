package moe.sui.booksync

import kotlinx.serialization.Serializable

@Serializable
data class HttpSyncMetadataBlob(
    val title: String,
    val contentType: HttpSyncContentType,
    /**
     * Bookshelf shelf/folder placement. `null` means the book is intentionally unshelved.
     * Older blobs may omit this field entirely; pull code treats omission as "leave the
     * local shelf alone" so legacy sync metadata cannot wipe local organization.
     */
    val shelfName: String? = null,
    /**
     * RFC 3339 UTC — when local shelf organization last changed. Used to avoid applying
     * stale remote shelf placement over a newer local move. Optional for older blobs.
     */
    val shelfUpdatedAt: String? = null,
    /** RFC 3339 UTC — when the book was first imported on this device. Optional. */
    val importedAt: String? = null,
    /** RFC 3339 UTC — set when the user deletes the book; other devices honour it. */
    val deletedAt: String? = null,
    /**
     * Edit-depth revision (Lamport counter). Each deliberate local edit sets
     * `rev = max(localRev, lastSeenRemoteRev) + 1`. The event timestamp chooses the winner;
     * `rev` is the deterministic tie-breaker. `null` (legacy blobs) is treated as 0.
     */
    val rev: Int? = null,
)

internal fun isValidSyncId(syncId: String): Boolean =
    syncId.length in 1..SYNC_ID_MAX_SEGMENT_LENGTH && syncId.all {
        it in 'a'..'z' ||
            it in 'A'..'Z' ||
            it in '0'..'9' ||
            it == '_' ||
            it == '.' ||
            it == '-'
    }

internal const val SYNC_ID_MAX_SEGMENT_LENGTH = 64
