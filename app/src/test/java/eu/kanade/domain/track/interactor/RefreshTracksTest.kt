package eu.kanade.domain.track.interactor

import eu.kanade.tachiyomi.data.track.BaseTracker
import eu.kanade.tachiyomi.data.track.NotInListException
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import tachiyomi.domain.track.model.Track
import java.io.IOException

class RefreshTracksTest {
    private val link = Track(
        id = 4_711L,
        mangaId = 1L,
        trackerId = 1L,
        remoteId = 5L,
        libraryId = null,
        title = "Title",
        lastChapterRead = 3.0,
        totalChapters = 0L,
        status = 1L,
        score = 0.0,
        remoteUrl = "",
        startDate = 0L,
        finishDate = 0L,
        private = false,
    )

    @Test
    fun `an entry that is gone from the list is told once and its progress is not synced`(): Unit = runBlocking {
        var failure: Exception? = NotInListException()
        val tracker = mockk<BaseTracker> {
            every { isLoggedIn } returns true
            coEvery { refresh(any()) } answers { failure?.let { throw it } ?: firstArg() }
        }
        val sync = mockk<SyncChapterProgressWithTrack> { coEvery { await(any(), any(), any()) } returns null }
        val refreshTracks = RefreshTracks(
            getTracks = mockk {
                coEvery { await(1L) } returns listOf(link)
                coEvery { awaitLink(1L, 1L) } returns link
            },
            trackerManager = mockk { every { get(1L) } returns tracker },
            insertTrack = mockk(relaxed = true),
            syncChapterProgressWithTrack = sync,
        )

        List(3) { refreshTracks.await(1L).size } shouldBe listOf(1, 0, 0)

        failure = IOException("offline")
        List(2) { refreshTracks.await(1L).size } shouldBe listOf(1, 1)
        coVerify(exactly = 0) { sync.await(any(), any(), any()) }

        // Back in the list, and gone again
        failure = null
        refreshTracks.await(1L).size shouldBe 0
        failure = NotInListException()
        refreshTracks.await(1L).size shouldBe 1
    }
}
