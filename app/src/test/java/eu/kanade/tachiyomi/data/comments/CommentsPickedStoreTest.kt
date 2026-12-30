package eu.kanade.tachiyomi.data.comments

import eu.kanade.tachiyomi.data.scores.InMemoryPreferenceStore
import eu.kanade.tachiyomi.data.scores.ScoreIds
import eu.kanade.tachiyomi.data.scores.ScoreOverride
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import tachiyomi.domain.chapter.model.Chapter

class CommentsPickedStoreTest {

    private fun ch(url: String, num: Double, name: String = "Chapter $num"): Chapter =
        Chapter.create().copy(url = url, chapterNumber = num, name = name)

    private val autoMatch = PickMatch.of(null, ScoreIds())

    @Test
    fun `distance sends app chapter number not episode number`() {
        val pickedStore = CommentsPickedStore(CommentsPreferences(InMemoryPreferenceStore()))
        val from = PickFrom("toons", "95", "en")
        val c105 = ch("/c/105", 105.0, "Chapter 105")
        val c106 = ch("/c/106", 106.0, "Chapter 106")
        val siblings = listOf(c105, c106)

        // Chapter 105 picked as episode with number 5 -> asked 106 must send number = 105 (Item 1)
        pickedStore.pick(10L, "/m/1", autoMatch, from, c105, Episode("e5", 5.0, "Ep 5", null))
        val picks = pickedStore.resolvePicks(10L, "/m/1", autoMatch, c106, siblings)
        picks shouldHaveSize 1
        picks[0].episode shouldBe "e5"
        picks[0].number shouldBe 105.0
        picks[0].exact shouldBe false
        picks[0].unbroken shouldBe true
    }

    @Test
    fun `supports one pick per site independently and removes one site only`() {
        val pickedStore = CommentsPickedStore(CommentsPreferences(InMemoryPreferenceStore()))
        val webtoon = PickFrom("webtoon", "95", "en")
        val mangadex = PickFrom("mangadex", "uuid-1", "")
        val c1 = ch("/c/1", 1.0)
        val c2 = ch("/c/2", 2.0)
        val siblings = listOf(c1, c2)

        pickedStore.pick(10L, "/m/1", autoMatch, webtoon, c1, Episode("ep-w1", 1.0, "W1", null))
        pickedStore.pick(10L, "/m/1", autoMatch, mangadex, c2, Episode("ep-m2", 2.0, "M2", null))

        val resolved = pickedStore.resolvePicks(10L, "/m/1", autoMatch, c2, siblings)
        resolved shouldHaveSize 2
        resolved.first { it.site == "webtoon" }.let {
            it.exact shouldBe false
            it.number shouldBe 1.0
        }
        resolved.first { it.site == "mangadex" }.let {
            it.exact shouldBe true
            it.number shouldBe 2.0
        }

        // Removing webtoon keeps mangadex (Item 3)
        pickedStore.removePick(10L, "/m/1", "webtoon", autoMatch)
        val afterRemove = pickedStore.resolvePicks(10L, "/m/1", autoMatch, c2, siblings)
        afterRemove shouldHaveSize 1
        afterRemove[0].site shouldBe "mangadex"
    }

    @Test
    fun `of two equally near picks the one reached without a break counts, whichever was made first`() {
        val from = PickFrom("toons", "95", "en")
        val c10 = ch("/c/10", 10.0, "Chapter 10")
        val c11 = ch("/c/11", 11.0, "Season 2 Chapter 11")
        val c12 = ch("/c/12", 12.0, "Chapter 12")

        fun resolve(picked: List<Chapter>, siblings: List<Chapter>): PickedChapterPayload {
            val pickedStore = CommentsPickedStore(CommentsPreferences(InMemoryPreferenceStore()))
            picked.forEach {
                val episode = Episode("e${it.chapterNumber.toInt()}", null, "", null)
                pickedStore.pick(10L, "/m/1", autoMatch, from, it, episode)
            }
            return pickedStore.resolvePicks(10L, "/m/1", autoMatch, c11, siblings).single()
        }

        for (picked in listOf(listOf(c10, c12), listOf(c12, c10))) {
            resolve(picked, listOf(c10, c11, c12)).let {
                it.episode shouldBe "e12"
                it.unbroken shouldBe true
            }
            // With 12 twice in the list neither way is unbroken
            resolve(picked, listOf(c10, c11, c12, ch("/c/12b", 12.0))).let {
                it.number shouldBe picked.first().chapterNumber
                it.unbroken shouldBe false
            }
        }
    }

    @Test
    fun `picks are bound to match and survive backup restore regardless of order`() {
        val store = InMemoryPreferenceStore()
        val prefs = CommentsPreferences(store)
        val pickedStore = CommentsPickedStore(prefs)
        val from = PickFrom("toons", "95", "en")
        val c1 = ch("/c/1", 1.0)
        val linked42 = PickMatch.of(ScoreOverride.Link(42L), ScoreIds())
        val suppressed = PickMatch.of(ScoreOverride.Suppress, ScoreIds())

        // Pick under auto match
        pickedStore.pick(10L, "/m/1", autoMatch, from, c1, Episode("e1", 1.0, "Ep 1", null))
        pickedStore.resolvePicks(10L, "/m/1", autoMatch, c1, listOf(c1)) shouldHaveSize 1

        // Under corrected match (even if title was never observed before), old pick is ignored (Item 4)
        pickedStore.resolvePicks(10L, "/m/1", linked42, c1, listOf(c1)).shouldBeEmpty()
        pickedStore.resolvePicks(10L, "/m/1", suppressed, c1, listOf(c1)).shouldBeEmpty()

        // Pick under linked(42), save backup, restore in any order
        pickedStore.pick(10L, "/m/1", linked42, from, c1, Episode("e42", 1.0, "Ep 42", null))
        val saved = prefs.pickedEpisodes.get()
        pickedStore.removePick(10L, "/m/1", "toons")
        pickedStore.resolvePicks(10L, "/m/1", linked42, c1, listOf(c1)).shouldBeEmpty()

        prefs.pickedEpisodes.set(saved)
        // Old auto pick was pruned when writing linked42; linked42 pick is restored intact
        pickedStore.resolvePicks(10L, "/m/1", autoMatch, c1, listOf(c1)).shouldBeEmpty()
        pickedStore.resolvePicks(10L, "/m/1", linked42, c1, listOf(c1)).first().episode shouldBe "e42"
    }

    @Test
    fun `exact works without a chapter number`() {
        val pickedStore = CommentsPickedStore(CommentsPreferences(InMemoryPreferenceStore()))
        val from = PickFrom("toons", "95", "en")
        val prologue = ch("/c/prologue", -1.0, "Prologue")

        pickedStore.pick(10L, "/m/1", autoMatch, from, prologue, Episode("e0", null, "Prologue", null))
        val resolved = pickedStore.resolvePicks(10L, "/m/1", autoMatch, prologue, listOf(prologue))
        resolved shouldHaveSize 1
        resolved[0].exact shouldBe true
        resolved[0].number shouldBe null
        resolved[0].episode shouldBe "e0"
    }

    @Test
    fun `unbroken detects gaps, half numbers, doubles, and new seasons`() {
        val c1 = ch("/c/1", 1.0, "Chapter 1")
        val c2 = ch("/c/2", 2.0, "Chapter 2")
        val c3 = ch("/c/3", 3.0, "Chapter 3")

        CommentsPickDistance.isUnbroken(c1, c3, listOf(c1, c2, c3)) shouldBe true
        CommentsPickDistance.isUnbroken(c1, c3, listOf(c1, c3)) shouldBe false
        CommentsPickDistance.isUnbroken(c1, c3, listOf(c1, ch("/c/1.5", 1.5), c2, c3)) shouldBe false
        CommentsPickDistance.isUnbroken(c1, c3, listOf(c1, c2, ch("/c/2b", 2.0), c3)) shouldBe false
        CommentsPickDistance.isUnbroken(
            c1,
            c3,
            listOf(ch("/c/1", 1.0, "Season 1 Ch 1"), c2, ch("/c/3", 3.0, "Season 2 Ch 3")),
        ) shouldBe false
    }
}
