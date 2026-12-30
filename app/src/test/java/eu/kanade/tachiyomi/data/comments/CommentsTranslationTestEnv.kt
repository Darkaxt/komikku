package eu.kanade.tachiyomi.data.comments

import eu.kanade.tachiyomi.data.scores.InMemoryPreferenceStore
import eu.kanade.tachiyomi.data.scores.ScoreOverridesStore
import eu.kanade.tachiyomi.data.scores.ScoreQueryResolver
import eu.kanade.tachiyomi.data.scores.ScoresClient
import eu.kanade.tachiyomi.data.scores.ScoresPreferences
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestDispatcher
import tachiyomi.core.common.preference.PreferenceStore
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
internal fun translationRepo(
    dispatcher: TestDispatcher,
    mode: CommentsTranslateMode = CommentsTranslateMode.AUTO,
    networkOnline: MutableStateFlow<Boolean> = MutableStateFlow(true),
    store: PreferenceStore = InMemoryPreferenceStore(),
    handler: suspend (String) -> Pair<Int, String>,
): Triple<CommentsPreferences, CommentsRepositoryImpl, List<String>> {
    val scoresPrefs = ScoresPreferences(store)
    scoresPrefs.setServer("https://scores.example.test", "key")
    val commentsPrefs = CommentsPreferences(store)
    commentsPrefs.translateMode.set(mode.id)
    val bodies = mutableListOf<String>()
    val server = FakeCommentsServer(dispatcher) {
        if (it.path == "/comments/translate") bodies += it.body
        handler(it.body)
    }

    val dir = File.createTempFile("comments-tr-test", "").apply {
        delete()
        mkdirs()
        deleteOnExit()
    }
    val overrides = ScoreOverridesStore(scoresPrefs)
    val repo = CommentsRepositoryImpl(
        scoresPreferences = scoresPrefs,
        preferences = commentsPrefs,
        client = CommentsClient(scoresPrefs, clientFactory = { server.client }),
        diskCache = CommentsDiskCache(File(dir, "comments_cache.json"), persistDelayMillis = 0L),
        queryResolver = ScoreQueryResolver(overrides, { emptyList() }, { null }),
        overrides = overrides,
        pickedStore = CommentsPickedStore(commentsPrefs),
        scoresClient = ScoresClient(scoresPrefs, clientFactory = { server.client }),
        networkOnline = networkOnline,
        initialBackoffMillis = 5000L,
        clock = dispatcher.scheduler::currentTime,
        dispatcher = dispatcher,
    )
    return Triple(commentsPrefs, repo, bodies)
}

internal fun sampleComment(multiBlockHidden: Boolean = false): Comment {
    val blocks = if (multiBlockHidden) {
        listOf(
            CommentBlock(false, listOf(CommentSpan.Text("Intro "), CommentSpan.Hidden(1, listOf(CommentSpan.Text("h1a"))))),
            CommentBlock(false, listOf(CommentSpan.Hidden(1, listOf(CommentSpan.Text("h1b"))))),
        )
    } else {
        listOf(
            CommentBlock(
                false,
                listOf(
                    CommentSpan.Text("Visible "),
                    CommentSpan.Hidden(1, listOf(CommentSpan.Text("orig1"))),
                    CommentSpan.Hidden(2, listOf(CommentSpan.Text("orig2"))),
                ),
            ),
        )
    }
    return Comment(
        id = "c1", rev = "rev1", author = "reader", text = blocks, url = "",
        createdAt = 1_800_000_000_000L, language = "ko", likes = 1,
        score = null, recommendation = null, spoiler = false, replies = 0,
    )
}
