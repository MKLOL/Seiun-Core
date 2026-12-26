package moe.sui.booksync

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable

/** ContentType uses legacy title-case names in statistics shards. Archive manifests use lowercase. */
@Serializable
enum class ContentType {
    Epub,
    Mokuro,
}

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class ReadingStatistics(
    val title: String,
    val dateKey: String,
    val charactersRead: Int = 0,
    val readingTime: Double = 0.0,
    val minReadingSpeed: Int = 0,
    val altMinReadingSpeed: Int = 0,
    val lastReadingSpeed: Int = 0,
    val maxReadingSpeed: Int = 0,
    val lastStatisticModified: Long = 0,
    /**
     * The device this day was read on (see the install identity). Every device keeps its own entry
     * per day, so totals are sums across devices and the Statistics screens can show how much
     * was read on which device. `null` only in files written before devices were tracked;
     * the reader attributes those to the device that wrote them. Left out of the JSON
     * while null so a device-less file keeps the exact shape iOS and ッツ write.
     */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val deviceId: String? = null,
    /** The device's name when this day was recorded; the newest entry's name is shown. */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val deviceName: String? = null,
    /** Counted seconds by local ISO date/hour, with a partial hour at the travel cutoff.
     * Missing time is legacy history with unknown time of day. Calendar totals stay compatible
     * with iOS; a tick across midnight can contain an hour from the preceding date.
     */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val readingTimeByHour: Map<String, Double> = emptyMap(),
    /**
     * The recording device's time zone for a uniform row. Older records without a zone
     * use US Eastern. A row that spans zones names them in [readingTimeByZone].
     */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val timeZone: String? = null,
    /** Collapsed TTU history has one shared origin, even when imported on several devices. */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val importedBaseline: ImportedReadingBaseline? = null,
    /**
     * Completed manga pages by active reading duration, rounded to seconds. A histogram keeps
     * the median reproducible across openings/devices without retaining a record per turn.
     * Like the other counters, this is cumulative for this (calendar day, device) only.
     */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val mangaPageSeconds: Map<Int, Int> = emptyMap(),
    /** Local hourly buckets split by time zone when this same device/date spans zones. */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val readingTimeByZone: Map<String, Map<String, Double>> = emptyMap(),
)

/** The device counters already included in one external day total. Never used by a tracker. */
@Serializable
data class ImportedReadingCheckpoint(
    val charactersRead: Int,
    val readingTime: Double,
    val lastStatisticModified: Long,
    val readingTimeByHour: Map<String, Double> = emptyMap(),
    val timeZone: String? = null,
)

@Serializable
data class ImportedReadingBaseline(
    val charactersRead: Int,
    val readingTime: Double,
    val sourceModified: Long,
    val readingTimeByHour: Map<String, Double> = emptyMap(),
    val timeZone: String? = null,
    val includedDevices: Map<String, ImportedReadingCheckpoint> = emptyMap(),
)

/**
 * One day's manga text read, in OCR characters, for one book. Stored in the book's
 * `manga_statistics.json` (Android-only and excluded from the sync payload). The shared
 * `statistics.json` keeps counting pages for manga so its numbers mean the same thing on
 * every platform; this sidecar adds the "how much text" dimension next to it.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class MangaTextStatistic(
    val dateKey: String,
    val charactersRead: Int = 0,
    val lastModified: Long = 0,
    /** The device these characters were read on; see [ReadingStatistics.deviceId]. */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val deviceId: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val deviceName: String? = null,
)
