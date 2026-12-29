package eu.kanade.presentation.scores

import eu.kanade.tachiyomi.data.scores.ChipPosition
import eu.kanade.tachiyomi.data.scores.ScoreEntry
import eu.kanade.tachiyomi.data.scores.ScoreRating
import eu.kanade.tachiyomi.data.scores.ScoreSite
import eu.kanade.tachiyomi.data.scores.ScoreStatus
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.Test

class ScoreRulesTest {

    private fun place(width: Int, density: Float = 2f, aspect: Float? = 0.667f) =
        CoverPlace.of(width, density, aspect, ChipPosition.BOTTOM)

    @Test
    fun `columns that differ by a pixel ask for the same picture`() {
        place(341) shouldBe place(342)
        place(341)!!.widthPx shouldBe 352
        place(352)!!.widthPx shouldBe 352
        place(353)!!.widthPx shouldBe 384
        place(200) shouldNotBe place(400)
    }

    @Test
    fun `three chips from 130 dp`() {
        place(258)!!.maxChips shouldBe 2
        place(260)!!.maxChips shouldBe 3
    }

    @Test
    fun `no place without a width or a shape`() {
        place(0) shouldBe null
        place(100, aspect = null) shouldBe null
        place(100, aspect = Float.NaN) shouldBe null
        place(100, aspect = 0f) shouldBe null
    }

    @Test
    fun `ratings follow the user's order and skip sites without a score`() {
        val entry = ScoreEntry(
            status = ScoreStatus.MATCHED,
            id = 1,
            ratings = listOf(
                ScoreRating("anilist", 86.0, 86),
                ScoreRating("myanimelist", 8.7, 87),
                ScoreRating("kitsu", 80.0, 80),
            ),
        )
        val sites = listOf(ScoreSite.MANGAUPDATES, ScoreSite.MYANIMELIST, ScoreSite.ANILIST)
        entry.ratingsOf(sites).map { it.score } shouldBe listOf(87, 86)
        entry.copy(status = ScoreStatus.UNRATED).ratingsOf(sites) shouldBe emptyList()
        entry.copy(id = null).ratingsOf(sites) shouldBe emptyList()
    }

    @Test
    fun `the title of a list row keeps half of it`() {
        fun count(free: Int) = listChipCount(
            rowWidth = 328,
            freeWidth = free,
            chipWidths = listOf(43, 43),
            spacing = 4,
            endSpacing = 0,
        )
        count(164 + 90) shouldBe 2
        count(164 + 89) shouldBe 1
        count(164 + 43) shouldBe 1
        count(164 + 42) shouldBe 0
        listChipCount(328, 300, emptyList(), 4, 0) shouldBe 0
    }
}
