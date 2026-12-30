package eu.kanade.tachiyomi.data.track.auto

import eu.kanade.domain.track.service.TrackPreferences
import eu.kanade.tachiyomi.data.backup.create.creators.PreferenceBackupCreator
import eu.kanade.tachiyomi.data.scores.ScoresTestBed
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

class AutoTrackRemovalsTest {
    private val store = TrackPreferenceStore()
    private val preferences = TrackPreferences(store)
    private val titles = listOf(ScoresTestBed.manga(1), ScoresTestBed.manga(11))
    private val removals = AutoTrackRemovals(preferences) { id -> titles.find { it.id == id } }

    @Test
    fun `a removal counts for one title and one service`(): Unit = runBlocking {
        removals.remember(1, 2)

        removals.contains(titles[0], 2) shouldBe true
        removals.contains(titles[0], 3) shouldBe false
        removals.contains(titles[1], 2) shouldBe false
        // By source and address, as another device gives the title another number
        removals.contains(titles[0].copy(id = 99), 2) shouldBe true

        removals.forget(1, 2)
        removals.contains(titles[0], 2) shouldBe false
    }

    @Test
    fun `a title that moves to another source takes its removals along`(): Unit = runBlocking {
        val target = titles[0].copy(id = 5, source = 9, url = "/new")
        removals.remember(1, 2)
        removals.remember(11, 3)

        removals.copy(titles[0], target)

        removals.contains(target, 2) shouldBe true
        removals.contains(target, 3) shouldBe false
        removals.contains(titles[0], 2) shouldBe true
    }

    @Test
    fun `switch and removals are backed up, remembered answers are not`() {
        runBlocking { removals.remember(1, 2) }
        preferences.autoLinkTitles.set(false)
        preferences.autoLinkAnswers.set(setOf("x 1"))

        val keys = PreferenceBackupCreator(mockk(), store).createApp(includePrivatePreferences = false).map { it.key }

        keys shouldContain preferences.autoLinkRemoved.key()
        keys shouldContain preferences.autoLinkTitles.key()
        keys shouldNotContain preferences.autoLinkAnswers.key()
    }
}
