package eu.kanade.tachiyomi.data.comments

import eu.kanade.tachiyomi.data.scores.InMemoryPreferenceStore
import eu.kanade.tachiyomi.data.scores.ScoreIds
import eu.kanade.tachiyomi.data.scores.ScoreOverridesStore
import eu.kanade.tachiyomi.data.scores.ScoreQueryResolver
import eu.kanade.tachiyomi.data.scores.ScoresClient
import eu.kanade.tachiyomi.data.scores.ScoresPreferences
import exh.metadata.metadata.MangaDexSearchMetadata
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestDispatcher
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.track.model.Track
import java.io.File
import java.util.Locale

/** The first word shown, which tells the answers of a test apart. */
internal val CommentsState.firstText: String?
    get() = (groups.firstOrNull()?.items?.first()?.text?.first()?.spans?.first() as? CommentSpan.Text)?.text

internal fun testManga(
    id: Long = 1L,
    url: String = "/en/fantasy/tower/list?title_no=95",
    title: String = "Secret Tower",
): Manga = Manga.create().copy(id = id, source = 10L, url = url, ogTitle = title, ogAuthor = "Lee Writer")

internal fun malTrack(remoteId: Long) = testTrack(ScoreQueryResolver.TRACKER_MAL, remoteId)

internal fun testTrack(trackerId: Long, remoteId: Long) = Track(
    id = trackerId,
    mangaId = 1L,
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

internal fun groupJson(
    ref: String = "toons:en:95:e1",
    text: String = "Hello",
    freshUntil: Double = 9_999_999_999.0,
    siteState: String = "ok",
): String = """
    {
      "groups": [
        {
          "ref": "$ref",
          "site": "toons",
          "name": "Toons",
          "scope": "chapter",
          "label": "Ep 1",
          "url": "https://toons.test/95/e1",
          "orders": ["best"],
          "order": "best",
          "items": [
            {
              "id": "1",
              "rev": "r1",
              "author": "reader1",
              "text": [{"kind": "text", "spans": [{"text": "$text"}]}],
              "url": "https://toons.test/c/1",
              "created": 1800000000.0,
              "language": "en",
              "spoiler": false,
              "replies": 0
            }
          ],
          "fresh_until": $freshUntil,
          "stale": false
        }
      ],
      "sites": [{"site": "toons", "state": "$siteState"}]
    }
""".trimIndent()

internal const val TOONS =
    """{"site":"toons","name":"Toons","scopes":["title","chapter"],"official":true,"orders":["best"],"default_on":true}"""

/** With one site and one language, for tests that are about the questions for comments. */
internal fun commentsEnv(
    dispatcher: TestDispatcher,
    tracksFlow: MutableStateFlow<List<Track>> = MutableStateFlow(emptyList()),
    comments: suspend (body: String) -> Pair<Int, String>,
): CommentsTestEnv = buildEnv(dispatcher, tracksFlow = tracksFlow, sourceBaseUrl = { null }) { _, path, body ->
    when (path) {
        "/comments/sites" -> 200 to "[$TOONS]"
        "/comments/languages" -> 200 to """{"from":["en"],"to":["en"]}"""
        "/comments" -> comments(body)
        else -> 404 to "{}"
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal fun buildEnv(
    dispatcher: TestDispatcher,
    networkOnline: MutableStateFlow<Boolean> = MutableStateFlow(true),
    tracksFlow: MutableStateFlow<List<Track>> = MutableStateFlow(emptyList()),
    sourceBaseUrl: (Long) -> String? = { "https://www.webtoons.com" },
    appLocale: () -> Locale = { Locale.ENGLISH },
    mangaDex: MangaDexSearchMetadata? = null,
    handler: suspend (String, String, String) -> Pair<Int, String>,
): CommentsTestEnv {
    val clock = dispatcher.scheduler::currentTime
    val store = InMemoryPreferenceStore()
    val scoresPrefs = ScoresPreferences(store)
    scoresPrefs.setServer("https://scores.example.test", "test-key")
    val commentsPrefs = CommentsPreferences(store)
    val overrides = ScoreOverridesStore(scoresPrefs)
    val pickedStore = CommentsPickedStore(commentsPrefs)
    val server = FakeCommentsServer(dispatcher) { handler(it.host, it.path, it.body) }
    val client = CommentsClient(scoresPrefs, clientFactory = { server.client }, clock = clock)
    val dir = File.createTempFile("comments-dir", "").apply {
        delete()
        mkdirs()
        deleteOnExit()
    }
    val cacheFile = File(dir, "comments_cache.json")
    val diskCache = CommentsDiskCache(commentsFile = cacheFile, persistDelayMillis = 0L, clock = clock)
    val resolver = ScoreQueryResolver(
        overrides = overrides,
        getTracks = { tracksFlow.value },
        getMangaDexMetadata = { mangaDex },
        trackChanges = { tracksFlow },
    )
    val repo = CommentsRepositoryImpl(
        scoresPreferences = scoresPrefs,
        preferences = commentsPrefs,
        client = client,
        diskCache = diskCache,
        queryResolver = resolver,
        overrides = overrides,
        pickedStore = pickedStore,
        scoresClient = ScoresClient(scoresPrefs, clientFactory = { server.client }),
        sourceBaseUrl = sourceBaseUrl,
        networkOnline = networkOnline,
        pendingRetryMillis = 100L,
        initialBackoffMillis = 5000L,
        clock = clock,
        appLocale = appLocale,
        dispatcher = dispatcher,
    )
    return CommentsTestEnv(scoresPrefs, commentsPrefs, overrides, pickedStore, diskCache, repo, server.questions, cacheFile)
}

internal class CommentsTestEnv(
    val scoresPrefs: ScoresPreferences,
    val commentsPrefs: CommentsPreferences,
    val overrides: ScoreOverridesStore,
    val pickedStore: CommentsPickedStore,
    val diskCache: CommentsDiskCache,
    val repo: CommentsRepositoryImpl,
    val requests: List<CommentsQuestion>,
    val cacheFile: File,
) {
    /** Those for comments. */
    val questions get() = requests.filter { it.path == "/comments" }

    /** A site's list as it is offered to [subject] now. */
    fun offer(subject: CommentsSubject, trackIds: ScoreIds = ScoreIds()): PickFrom {
        val title = subject.manga
        val match = PickMatch.of(overrides.get(title.source, title.url), trackIds)
        val server = scoresPrefs.server()!!.address
        return PickFrom("toons", "95", "en", CommentsPickOffer(server, title.source, title.id, title.url, match).encode())
    }
}
