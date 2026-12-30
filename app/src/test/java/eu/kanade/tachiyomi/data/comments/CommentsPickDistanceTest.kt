package eu.kanade.tachiyomi.data.comments

import eu.kanade.tachiyomi.data.scores.InMemoryPreferenceStore
import eu.kanade.tachiyomi.data.scores.ScoreIds
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import tachiyomi.domain.chapter.model.Chapter

class CommentsPickDistanceTest {

    /** As most sources list them: the newest first. */
    private fun newestFirst(vararg oldestFirst: Pair<Double, String>): List<Chapter> =
        oldestFirst.mapIndexed { index, (number, name) ->
            Chapter.create().copy(
                url = "/c/$index",
                chapterNumber = number,
                name = name,
                sourceOrder = (oldestFirst.size - index).toLong(),
            )
        }

    private fun plain(numbers: IntRange) = numbers.map { it.toDouble() to "Chapter $it" }

    private fun isUnbroken(picked: Chapter, asked: Chapter, list: List<Chapter>): Boolean {
        // The order in which the list is handed over says nothing
        val result = CommentsPickDistance.isUnbroken(picked, asked, list)
        CommentsPickDistance.isUnbroken(picked, asked, list.reversed()) shouldBe result
        return result
    }

    @Test
    fun `a season that only its first chapter names breaks the distance in both directions`() {
        val list = newestFirst(
            1.0 to "Season 1 Premiere",
            *plain(2..12).toTypedArray(),
            13.0 to "Season 2 Premiere",
            *plain(14..15).toTypedArray(),
        )
        fun chapter(number: Int) = list[number - 1]

        isUnbroken(chapter(12), chapter(13), list) shouldBe false
        isUnbroken(chapter(13), chapter(12), list) shouldBe false
        isUnbroken(chapter(15), chapter(2), list) shouldBe false
        isUnbroken(chapter(1), chapter(12), list) shouldBe true
        isUnbroken(chapter(12), chapter(2), list) shouldBe true
        isUnbroken(chapter(13), chapter(15), list) shouldBe true
        isUnbroken(chapter(15), chapter(14), list) shouldBe true
    }

    @Test
    fun `a season named after a chapter of an unknown one breaks the distance`() {
        val list = newestFirst(*plain(1..3).toTypedArray(), 4.0 to "S2E4", 5.0 to "S2E5")

        isUnbroken(list[2], list[3], list) shouldBe false
        isUnbroken(list[3], list[2], list) shouldBe false
        isUnbroken(list[3], list[4], list) shouldBe true
        isUnbroken(list[0], list[2], list) shouldBe true
    }

    @Test
    fun `a chapter without a number between the two breaks the distance`() {
        val list = newestFirst(1.0 to "Chapter 1", -1.0 to "Extra", 2.0 to "Chapter 2", 3.0 to "Chapter 3", -1.0 to "Notice")

        isUnbroken(list[0], list[2], list) shouldBe false
        isUnbroken(list[2], list[0], list) shouldBe false
        isUnbroken(list[2], list[3], list) shouldBe true
    }

    @Test
    fun `a double anywhere in the list and a list out of order break the distance`() {
        val double = newestFirst(2.0 to "Chapter 2 again", *plain(1..4).toTypedArray())
        isUnbroken(double[1], double[3], double) shouldBe false
        isUnbroken(double[3], double[4], double) shouldBe true

        val mixed = newestFirst(1.0 to "Chapter 1", 3.0 to "Chapter 3", 2.0 to "Chapter 2", 4.0 to "Chapter 4")
        isUnbroken(mixed[0], mixed[3], mixed) shouldBe false
    }

    @Test
    fun `the picked chapter's present number counts, and none without the chapter`() {
        val store = CommentsPickedStore(CommentsPreferences(InMemoryPreferenceStore()))
        val match = PickMatch.of(null, ScoreIds())
        val before = Chapter.create().copy(url = "/c/a", chapterNumber = 10.0, name = "Chapter 10", sourceOrder = 1)
        val other = Chapter.create().copy(url = "/c/z", chapterNumber = 14.0, name = "Chapter 14", sourceOrder = 5)
        val from = PickFrom("toons", "95", "en")
        store.pick(10L, "/m", match, from, before, Episode("e10", 10.0, "", null))
        store.pick(10L, "/m", match, from, other, Episode("e14", 14.0, "", null))

        // The source numbered it anew since
        val now = before.copy(chapterNumber = 11.0, name = "Chapter 11")
        val asked = Chapter.create().copy(url = "/c/b", chapterNumber = 12.0, name = "Chapter 12", sourceOrder = 2)
        val sent = store.resolvePicks(10L, "/m", match, asked, listOf(now, asked, other)).single()
        sent.episode shouldBe "e10"
        sent.number shouldBe 11.0
        sent.unbroken shouldBe true

        val exact = store.resolvePicks(10L, "/m", match, now, listOf(now, asked, other)).single()
        exact.exact shouldBe true
        exact.number shouldBe 11.0

        store.resolvePicks(10L, "/m", match, asked, listOf(asked)).shouldBeEmpty()
    }
}
