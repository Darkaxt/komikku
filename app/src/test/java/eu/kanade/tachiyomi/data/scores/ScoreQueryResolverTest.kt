package eu.kanade.tachiyomi.data.scores

import eu.kanade.tachiyomi.data.track.TrackerManager
import exh.metadata.metadata.MangaDexSearchMetadata
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.track.model.Track

class ScoreQueryResolverTest {

    private fun testManga(
        id: Long = 10L,
        source: Long = 1L,
        url: String = "/manga/1",
        ogTitle: String = "Original Title",
        author: String? = "Author Name",
    ): Manga = Manga.create().copy(
        id = id,
        source = source,
        url = url,
        ogTitle = ogTitle,
        ogAuthor = author,
    )

    private fun testTrack(trackerId: Long, remoteId: Long): Track = Track(
        id = 1L,
        mangaId = 10L,
        trackerId = trackerId,
        remoteId = remoteId,
        libraryId = null,
        title = "",
        lastChapterRead = 0.0,
        totalChapters = 0L,
        status = 0L,
        score = 0.0,
        remoteUrl = "",
        startDate = 0L,
        finishDate = 0L,
        private = false,
    )

    @Test
    fun `user link overrides tracking and source ids`() = runTest {
        val prefs = ScoresPreferences(InMemoryPreferenceStore())
        val overrides = ScoreOverridesStore(prefs)
        overrides.link(1L, "/manga/1", 9999L)

        val resolver = ScoreQueryResolver(
            overrides = overrides,
            getTracks = { listOf(testTrack(TrackerManager.ANILIST, 123L)) },
            getMangaDexMetadata = {
                MangaDexSearchMetadata().apply { myAnimeListId = "456" }
            },
        )

        val query = resolver.resolve(testManga())
        query.suppressed shouldBe false
        query.ids shouldBe ScoreIds(mangabaka = 9999L)
    }

    @Test
    fun `user suppress marks query as suppressed`() = runTest {
        val prefs = ScoresPreferences(InMemoryPreferenceStore())
        val overrides = ScoreOverridesStore(prefs)
        overrides.suppress(1L, "/manga/1")

        val resolver = ScoreQueryResolver(
            overrides = overrides,
            getTracks = { emptyList() },
            getMangaDexMetadata = { null },
        )

        val query = resolver.resolve(testManga())
        query.suppressed shouldBe true
    }

    @Test
    fun `tracking ids take precedence over source metadata and rec url`() = runTest {
        val prefs = ScoresPreferences(InMemoryPreferenceStore())
        val overrides = ScoreOverridesStore(prefs)

        val resolver = ScoreQueryResolver(
            overrides = overrides,
            getTracks = {
                listOf(
                    testTrack(ScoreQueryResolver.TRACKER_MAL, 111L),
                    testTrack(TrackerManager.ANILIST, 222L),
                    testTrack(TrackerManager.KITSU, 0L), // invalid/missing id ignored
                )
            },
            getMangaDexMetadata = {
                MangaDexSearchMetadata().apply {
                    myAnimeListId = "999"
                    anilistId = "888"
                }
            },
        )

        val query = resolver.resolve(testManga())
        query.ids shouldBe ScoreIds(mal = 111L, anilist = 222L)
    }

    @Test
    fun `a Shikimori link has MyAnimeList's id, unless there is a link to MyAnimeList`() = runTest {
        val shikimori = testTrack(ScoreQueryResolver.TRACKER_SHIKIMORI, 333L)
        suspend fun idsWith(vararg tracks: Track) = ScoreQueryResolver(
            overrides = ScoreOverridesStore(ScoresPreferences(InMemoryPreferenceStore())),
            getTracks = { tracks.toList() },
            getMangaDexMetadata = { MangaDexSearchMetadata().apply { myAnimeListId = "999" } },
        ).resolve(testManga()).ids

        idsWith(shikimori) shouldBe ScoreIds(mal = 333L)
        idsWith(shikimori, testTrack(ScoreQueryResolver.TRACKER_MAL, 111L)) shouldBe ScoreIds(mal = 111L)
    }

    @Test
    fun `less popular AniList recommendation with famous namesake carries AniList id`() = runTest {
        val prefs = ScoresPreferences(InMemoryPreferenceStore())
        val overrides = ScoreOverridesStore(prefs)

        val resolver = ScoreQueryResolver(
            overrides = overrides,
            getTracks = { emptyList() },
            getMangaDexMetadata = { null },
        )

        val recManga = testManga(
            id = 0L,
            source = 123456L,
            url = "https://anilist.co/manga/987654/Obscure-Namesake",
            ogTitle = "Famous Title",
        )
        val query = resolver.resolve(recManga)
        query.ids shouldBe ScoreIds(anilist = 987654L)
    }

    @Test
    fun `extracts ids from MAL and MangaUpdates base36 urls and ignores legacy MU decimal id`() = runTest {
        ScoreQueryResolver.extractIdsFromUrl("https://myanimelist.net/manga/54321/Some_Title") shouldBe
            ScoreIds(mal = 54321L)
        ScoreQueryResolver.extractIdsFromUrl("https://www.mangaupdates.com/series/n50wl4o/some-name") shouldBe
            ScoreIds(mangaupdates = "n50wl4o".toLong(36))
        ScoreQueryResolver.extractIdsFromUrl("https://www.mangaupdates.com/series/12345/digits-only") shouldBe
            ScoreIds(mangaupdates = "12345".toLong(36))
        ScoreQueryResolver.extractIdsFromUrl("https://www.mangaupdates.com/series.html?id=76543") shouldBe
            ScoreIds(mangaupdates = null)

        val prefs = ScoresPreferences(InMemoryPreferenceStore())
        val resolver = ScoreQueryResolver(
            overrides = ScoreOverridesStore(prefs),
            getTracks = { emptyList() },
            getMangaDexMetadata = {
                MangaDexSearchMetadata().apply {
                    anilistId = "300"
                    kitsuId = "not-a-number"
                    myAnimeListId = "400"
                }
            },
        )
        val query = resolver.resolve(testManga())
        query.ids shouldBe ScoreIds(anilist = 300L, mal = 400L, kitsu = null)
    }

    @Test
    fun `decodes modern base36 MangaDex mu id and ignores legacy digits-only mu id`() = runTest {
        val prefs = ScoresPreferences(InMemoryPreferenceStore())
        val overrides = ScoreOverridesStore(prefs)

        val modernResolver = ScoreQueryResolver(
            overrides = overrides,
            getTracks = { emptyList() },
            getMangaDexMetadata = {
                MangaDexSearchMetadata().apply { mangaUpdatesId = "n50wl4o" }
            },
        )
        val modernQuery = modernResolver.resolve(testManga(ogTitle = "Same Name"))
        modernQuery.ids shouldBe ScoreIds(mangaupdates = "n50wl4o".toLong(36))

        val legacyResolver = ScoreQueryResolver(
            overrides = overrides,
            getTracks = { emptyList() },
            getMangaDexMetadata = {
                MangaDexSearchMetadata().apply { mangaUpdatesId = "12345" }
            },
        )
        val legacyQuery = legacyResolver.resolve(testManga(ogTitle = "Same Name"))
        legacyQuery.ids shouldBe null
    }
}
