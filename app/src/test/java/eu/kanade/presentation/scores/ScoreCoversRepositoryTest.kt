package eu.kanade.presentation.scores

import android.app.Application
import eu.kanade.tachiyomi.data.scores.InMemoryPreferenceStore
import eu.kanade.tachiyomi.data.scores.ScoreOverridesStore
import eu.kanade.tachiyomi.data.scores.ScorePlacement
import eu.kanade.tachiyomi.data.scores.ScoreQueryResolver
import eu.kanade.tachiyomi.data.scores.ScoresClient
import eu.kanade.tachiyomi.data.scores.ScoresDiskCache
import eu.kanade.tachiyomi.data.scores.ScoresPreferences
import eu.kanade.tachiyomi.data.scores.ScoresRepository
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What the tiles are told when the real repository finds out that an entry is gone. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class ScoreCoversRepositoryTest {

    @get:Rule
    val setup: ExternalResource = ScoreTestSetup()

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `an entry the server no longer knows disappears from tiles and from what is remembered`() = runBlocking {
        val scores = """"id":7,"title":"Title 1","ratings":[{"source":"anilist","value":86,"score":86}],"cover":"a""""
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.url.encodedPath) {
                "/match" -> MockResponse.Builder()
                    .body("""{"items":[{"ref":"0","status":"matched",$scores}]}""")
                    .build()
                else -> MockResponse.Builder().code(404).body("{}").build()
            }
        }
        server.start()

        val preferences = ScoresPreferences(InMemoryPreferenceStore())
        preferences.setServer(server.url("/").toString(), "key")
        val overrides = ScoreOverridesStore(preferences)
        val repository = ScoresRepository(
            preferences = preferences,
            client = ScoresClient(preferences),
            diskCache = ScoresDiskCache(folder.root.resolve("scores.json")),
            queryResolver = ScoreQueryResolver(overrides, { emptyList() }, { null }),
            overrides = overrides,
            batchWindowMillis = 0,
        )
        val covers = ScoreCovers(
            preferences = preferences,
            observeScores = repository::observe,
            recallScores = repository::rememberedEntry,
            getSource = { null },
            hasCustomCover = { false },
            serverRevision = { repository.configurationFlow },
            dispatcher = Dispatchers.IO,
        )
        val manga = ScoreTestEnvironment.manga(1)
        val title = manga.scoredIn(ScorePlacement.BROWSE)!!
        repository.link(manga.source, manga.url, 7)

        val inGrid = Channel<Long?>(Channel.UNLIMITED)
        val grid = launch(Dispatchers.IO) { covers.observe(title, withPicture = true).collect { inGrid.send(it?.id) } }
        withTimeout(TIMEOUT) {
            while (inGrid.receive() != 7L) Unit
            covers.observe(title, withPicture = false).filterNotNull().first().id shouldBe 7L
        }
        covers.recall(title, withPicture = true).shouldNotBeNull()
        covers.recall(title, withPicture = false).shouldNotBeNull()

        // The title page asks for the linked entry, which was removed
        repository.refresh(manga)
        withTimeout(TIMEOUT) { inGrid.receive() } shouldBe null
        covers.recall(title, withPicture = true) shouldBe null
        covers.recall(title, withPicture = false) shouldBe null

        grid.cancel()
        server.close()
    }

    private companion object {
        /** Only ends a test that would never end. */
        const val TIMEOUT = 30_000L
    }
}
