package eu.kanade.domain.track.service

import android.content.Context
import eu.kanade.domain.track.store.DelayedTrackingStore
import eu.kanade.domain.track.store.DelayedTrackingStore.DelayedTrackingItem
import eu.kanade.tachiyomi.data.track.auto.TrackPreferenceStore
import eu.kanade.tachiyomi.data.track.mangaupdates.MangaUpdates
import eu.kanade.tachiyomi.data.track.mdlist.MdList
import eu.kanade.tachiyomi.data.track.shikimori.Shikimori
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.InjektScope
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.registry.default.DefaultRegistrar

/** A login sets up the job, with real services and credentials. The tests never run the job themselves. */
class DelayedTrackingLoginTest {
    private lateinit var previousInjekt: InjektScope
    private val preferences = TrackPreferences(TrackPreferenceStore())
    private val context = mockk<Context>()
    private var waiting = emptyList<DelayedTrackingItem>()
    private val queue = mockk<DelayedTrackingStore> { every { getItems() } answers { waiting } }
    private var setups = 0

    @BeforeEach
    fun setUp() {
        previousInjekt = Injekt
        Injekt = InjektScope(DefaultRegistrar()).apply { addSingleton(preferences) }
        mockkObject(DelayedTrackingUpdateJob.Companion)
        every { DelayedTrackingUpdateJob.setupTask(context) } answers { setups++ }
    }

    @AfterEach
    fun tearDown() {
        unmockkObject(DelayedTrackingUpdateJob.Companion)
        Injekt = previousInjekt
    }

    @Test
    fun `a login sets up the job when something waits for that service`() = runTest {
        val service = MangaUpdates(7L).apply { saveCredentials("1", "token") }
        val otherService = Shikimori(4L)
        val mdList = MdList(60L)
        DelayedTrackingUpdateJob.setupTaskAtLogins(context, listOf(service, otherService, mdList), queue)
            .launchIn(backgroundScope)
        fun setupsAfter(action: () -> Unit): Int {
            setups = 0
            action()
            runCurrent()
            return setups
        }
        fun waitFor(trackerId: Long) {
            waiting = listOf(DelayedTrackingItem(1L, trackerId, "5", 12.0))
        }

        waitFor(7L)
        // As it is when the app starts
        setupsAfter {} shouldBe 0
        setupsAfter { otherService.saveCredentials("1", "token") } shouldBe 0
        setupsAfter { service.logout() } shouldBe 0
        setupsAfter { service.saveCredentials("1", "token") } shouldBe 1

        waiting = emptyList()
        setupsAfter { service.logout() } shouldBe 0
        setupsAfter { service.saveCredentials("1", "token") } shouldBe 0

        // Logged in by its token alone
        waitFor(60L)
        setupsAfter { preferences.trackToken(mdList).set("token") } shouldBe 1
    }
}
