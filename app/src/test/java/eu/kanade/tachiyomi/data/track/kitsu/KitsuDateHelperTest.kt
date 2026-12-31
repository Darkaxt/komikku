package eu.kanade.tachiyomi.data.track.kitsu

import eu.kanade.tachiyomi.util.lang.convertEpochMillisZone
import eu.kanade.tachiyomi.util.lang.toLocalDate
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.TimeZone
import kotlin.time.Duration.Companion.hours

class KitsuDateHelperTest {
    private val deviceZone = TimeZone.getDefault()

    @AfterEach
    fun tearDown() = TimeZone.setDefault(deviceZone)

    @Test
    fun `a picked day is the same day after a refresh, east and west of UTC`() {
        val day = LocalDate.of(2024, 1, 2)
        val midnights = mapOf(
            "Asia/Tokyo" to "2024-01-01T15:00:00.000Z",
            "America/New_York" to "2024-01-02T05:00:00.000Z",
        )
        for ((zone, sent) in midnights) {
            withClue(zone) {
                TimeZone.setDefault(TimeZone.getTimeZone(zone))
                // As the date selector does it
                val picked = day.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
                    .convertEpochMillisZone(ZoneOffset.UTC, ZoneId.systemDefault())

                KitsuDateHelper.convert(picked) shouldBe sent
                KitsuDateHelper.parse(sent) shouldBe picked
                KitsuDateHelper.parse(sent).toLocalDate() shouldBe day

                val justBefore = picked - 1L
                KitsuDateHelper.parse(KitsuDateHelper.convert(justBefore)) shouldBe justBefore
                justBefore.toLocalDate() shouldBe day.minusDays(1L)

                val evening = picked + 23.hours.inWholeMilliseconds
                KitsuDateHelper.parse(KitsuDateHelper.convert(evening)).toLocalDate() shouldBe day
            }
        }
    }

    @Test
    fun `no date stays no date`() {
        KitsuDateHelper.convert(0L) shouldBe null
        KitsuDateHelper.parse(null) shouldBe 0L
    }
}
