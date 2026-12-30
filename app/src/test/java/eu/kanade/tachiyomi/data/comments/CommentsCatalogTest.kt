package eu.kanade.tachiyomi.data.comments

import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/** The server gets, loses and names sites while the app is open. */
@OptIn(ExperimentalCoroutinesApi::class)
class CommentsCatalogTest {
    private val reviews =
        """{"site":"reviews","name":"Reviews","scopes":["title"],"official":false,"orders":["best"],"default_on":false}"""

    private fun answerOf(vararg sites: String): String {
        val groups = sites.joinToString(",") {
            """{"ref":"$it:en:1","site":"$it","name":"$it","scope":"title","label":"","url":"","orders":["best"],"order":"best","fresh_until":9999999999.0,"items":[{"id":"1","rev":"r","author":"a","text":[{"kind":"text","spans":[{"text":"from $it"}]}],"url":"","spoiler":false,"replies":0}]}"""
        }
        return """{"groups":[$groups],"sites":[${sites.joinToString(",") { """{"site":"$it","state":"ok"}""" }}]}"""
    }

    /** Opens a title for a moment. Not until idle: a server that fails would be asked without end. */
    private fun TestScope.open(env: CommentsTestEnv, title: String): List<CommentsState> {
        val states = mutableListOf<CommentsState>()
        val job = launch(StandardTestDispatcher(testScheduler)) {
            env.repo.observe(CommentsSubject.Title(testManga(url = "/title/$title", title = title))).collect { states += it }
        }
        runCurrent()
        job.cancel()
        runCurrent()
        return states
    }

    private fun List<CommentsState>.everShown() = flatMap { state ->
        state.groups.map { it.site } + state.sites.map { it.site }
    }.toSet()

    private fun CommentsTestEnv.listsAsked() = requests.count { it.path == "/comments/sites" }

    @Test
    fun `a site that appears in a running session is not shown before its switch counts`() = runTest {
        var listed = "[$TOONS]"
        var named = arrayOf("toons")
        val env = buildEnv(StandardTestDispatcher(testScheduler)) { _, path, body ->
            when (path) {
                "/comments/sites" -> 200 to listed
                "/comments/languages" -> 200 to """{"from":["en"],"to":["en"]}"""
                else -> 200 to if (body.contains(""""off":["reviews"]""")) answerOf("toons") else answerOf(*named)
            }
        }
        open(env, "First").last().phase shouldBe CommentsState.Phase.DONE

        listed = "[$TOONS,$reviews]"
        named = arrayOf("reviews", "toons")
        val states = open(env, "Second")
        states.last().phase shouldBe CommentsState.Phase.DONE
        states.everShown() shouldBe setOf("toons")
        env.repo.sites.value.map { it.id to it.enabled } shouldBe listOf("toons" to true, "reviews" to false)
        env.questions.last().body.contains(""""off":["reviews"]""") shouldBe true
        env.cacheFile.readText().contains("from reviews") shouldBe false
        env.listsAsked() shouldBe 2

        // From now on it is known
        open(env, "Third").last().phase shouldBe CommentsState.Phase.DONE
        env.listsAsked() shouldBe 2
        env.questions shouldHaveSize 4
    }

    @Test
    fun `a switched off site stays off while the server doesn't list it`() = runTest {
        val env = buildEnv(StandardTestDispatcher(testScheduler)) { _, path, body ->
            when (path) {
                "/comments/sites" -> 200 to "[$TOONS]"
                "/comments/languages" -> 200 to """{"from":["en"],"to":["en"]}"""
                else -> 200 to if (body.contains(""""off":["reviews"]""")) answerOf("toons") else answerOf("toons", "reviews")
            }
        }
        env.commentsPrefs.sitesConfig.set("reviews:0,toons:1")
        open(env, "First").everShown() shouldBe setOf("toons")
        env.questions.single().body.contains(""""off":["reviews"]""") shouldBe true
        env.commentsPrefs.sitesConfig.get() shouldBe "reviews:0,toons:1"
    }

    @Test
    fun `a site the server never lists is left out and asked about once`() = runTest {
        val env = buildEnv(StandardTestDispatcher(testScheduler)) { _, path, _ ->
            when (path) {
                "/comments/sites" -> 200 to "[$TOONS]"
                "/comments/languages" -> 200 to """{"from":["en"],"to":["en"]}"""
                else -> 200 to answerOf("ghost", "toons")
            }
        }
        for (title in listOf("First", "Second")) {
            val states = open(env, title)
            states.last().phase shouldBe CommentsState.Phase.DONE
            states.everShown() shouldBe setOf("toons")
        }
        env.questions shouldHaveSize 2
        env.listsAsked() shouldBe 2
    }

    @Test
    fun `without the new list only the known sites are shown, and nothing is remembered`() = runTest {
        var isListed = true
        val env = buildEnv(StandardTestDispatcher(testScheduler)) { _, path, _ ->
            when (path) {
                "/comments/sites" -> if (isListed) 200 to "[$TOONS]" else 502 to "{}"
                "/comments/languages" -> 200 to """{"from":["en"],"to":["en"]}"""
                else -> 200 to if (isListed) answerOf("toons") else answerOf("reviews", "toons")
            }
        }
        open(env, "First").last().phase shouldBe CommentsState.Phase.DONE
        isListed = false
        val states = open(env, "Second")
        states.last().phase shouldBe CommentsState.Phase.UNREACHABLE
        states.everShown() shouldBe setOf("toons")
        env.questions shouldHaveSize 2
        env.cacheFile.readText().contains("Second") shouldBe false
    }
}
