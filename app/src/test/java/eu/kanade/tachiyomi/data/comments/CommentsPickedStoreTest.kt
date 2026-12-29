package eu.kanade.tachiyomi.data.comments

import eu.kanade.tachiyomi.data.scores.InMemoryPreferenceStore
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import tachiyomi.domain.chapter.model.Chapter

class CommentsPickedStoreTest {

    private fun ch(url: String, num: Double, name: String = "Chapter $num"): Chapter =
        Chapter.create().copy(url = url, chapterNumber = num, name = name)

    @Test
    fun `episode picked, changed, removed, and restored`() {
        val store = InMemoryPreferenceStore()
        val prefs = CommentsPreferences(store)
        val pickedStore = CommentsPickedStore(prefs)
        val from = PickFrom("toons", "95", "en")

        val c1 = ch("/c/1", 1.0)
        val c2 = ch("/c/2", 2.0)
        val siblings = listOf(c1, c2)

        pickedStore.pick(10L, "/m/1", from, c1.url, Episode("e1", 1.0, "Ep 1", null))
        val exact = pickedStore.resolvePick(10L, "/m/1", c1, siblings).shouldNotBeNull()
        exact.episode shouldBe "e1"
        exact.exact shouldBe true
        exact.unbroken shouldBe true

        val next = pickedStore.resolvePick(10L, "/m/1", c2, siblings).shouldNotBeNull()
        next.episode shouldBe "e1"
        next.exact shouldBe false
        next.unbroken shouldBe true

        // Change pick for c1
        pickedStore.pick(10L, "/m/1", from, c1.url, Episode("e2", 2.0, "Ep 2", null))
        pickedStore.resolvePick(10L, "/m/1", c1, siblings)?.episode shouldBe "e2"

        // Backup & restore via preference string
        val saved = prefs.pickedEpisodes.get()
        pickedStore.removePick(10L, "/m/1", "toons")
        pickedStore.resolvePick(10L, "/m/1", c1, siblings).shouldBeNull()

        prefs.pickedEpisodes.set(saved)
        pickedStore.resolvePick(10L, "/m/1", c1, siblings)?.episode shouldBe "e2"
    }

    @Test
    fun `exact works without a chapter number`() {
        val pickedStore = CommentsPickedStore(CommentsPreferences(InMemoryPreferenceStore()))
        val from = PickFrom("toons", "95", "en")
        val prologue = ch("/c/prologue", -1.0, "Prologue")

        pickedStore.pick(10L, "/m/1", from, prologue.url, Episode("e0", null, "Prologue", null))
        val resolved = pickedStore.resolvePick(10L, "/m/1", prologue, listOf(prologue)).shouldNotBeNull()
        resolved.exact shouldBe true
        resolved.episode shouldBe "e0"
    }

    @Test
    fun `unbroken detects gaps, half numbers, doubles, and new seasons`() {
        val c1 = ch("/c/1", 1.0, "Chapter 1")
        val c2 = ch("/c/2", 2.0, "Chapter 2")
        val c3 = ch("/c/3", 3.0, "Chapter 3")

        CommentsPickedStore.isUnbroken(c1, c3, listOf(c1, c2, c3)) shouldBe true
        // Gap (missing 2)
        CommentsPickedStore.isUnbroken(c1, c3, listOf(c1, c3)) shouldBe false
        // Half number in range
        CommentsPickedStore.isUnbroken(c1, c3, listOf(c1, ch("/c/1.5", 1.5), c2, c3)) shouldBe false
        // Duplicate number in range
        CommentsPickedStore.isUnbroken(c1, c3, listOf(c1, c2, ch("/c/2b", 2.0), c3)) shouldBe false
        // New season in range
        CommentsPickedStore.isUnbroken(
            c1,
            c3,
            listOf(ch("/c/1", 1.0, "Season 1 Ch 1"), c2, ch("/c/3", 3.0, "Season 2 Ch 3")),
        ) shouldBe false
    }
}
