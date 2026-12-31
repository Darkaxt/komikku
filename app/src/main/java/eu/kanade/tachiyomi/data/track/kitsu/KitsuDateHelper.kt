package eu.kanade.tachiyomi.data.track.kitsu

import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

object KitsuDateHelper {

    private const val PATTERN = "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'"

    // KMK -->
    // The Z stands for UTC, whatever the zone of the device
    private val formatter = DateTimeFormatter.ofPattern(PATTERN, Locale.ENGLISH).withZone(ZoneOffset.UTC)
    // KMK <--

    fun convert(dateValue: Long): String? {
        if (dateValue == 0L) return null

        return /* KMK --> */ formatter.format(Instant.ofEpochMilli(dateValue)) /* KMK <-- */
    }

    fun parse(dateString: String?): Long {
        if (dateString == null) return 0L

        return /* KMK --> */ OffsetDateTime.parse(dateString).toInstant().toEpochMilli() /* KMK <-- */
    }
}
