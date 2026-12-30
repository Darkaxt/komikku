package eu.kanade.tachiyomi.data.comments

import eu.kanade.tachiyomi.data.scores.InMemoryPreferenceStore
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore

/** A translation that changes its mode on the way, and answers with only a part of what was asked. */
@OptIn(ExperimentalCoroutinesApi::class)
class CommentsTranslationModesTest {
    private val comment = sampleComment()
    private val offered = Translation.Offered(chooseLanguage = false)
    private val pending = """{"items":[{"id":"c1","state":"pending","retry_after":3}]}"""
    private val translated =
        """{"items":[{"id":"c1","state":"ok","from":"ko","text":[{"kind":"text","spans":[{"text":"trVisible "},{"hidden":1,"spans":[]},{"hidden":2,"spans":[]}]}]}]}"""

    private fun passages(state: String, vararg numbers: Int): String {
        val list = numbers.joinToString(",") { """{"n":$it,"text":[{"kind":"text","spans":[{"text":"tr$it"}]}]}""" }
        return """{"items":[{"id":"c1","state":"$state","from":"ko","passages":[$list]}]}"""
    }

    private fun Translation.passage(number: Int): String? = (this as Translation.Done).text
        .flatMap { it.spans }
        .filterIsInstance<CommentSpan.Hidden>().single { it.number == number }
        .spans.filterIsInstance<CommentSpan.Text>().firstOrNull()?.text

    @Test
    fun `work begun automatically is offered on tap and resumed by the tap`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var answer = pending
        val (prefs, repo, bodies) = translationRepo(dispatcher) { 200 to answer }
        val before = launch(dispatcher) { repo.translation("ref1", comment).collect {} }
        advanceTimeBy(100L)
        runCurrent()
        bodies shouldHaveSize 1
        before.cancel()

        prefs.translateMode.set(CommentsTranslateMode.ON_TAP.id)
        val states = mutableListOf<Translation>()
        val job = launch(dispatcher) { repo.translation("ref1", comment).collect { states += it } }
        advanceUntilIdle()
        states.last() shouldBe offered
        bodies shouldHaveSize 1

        answer = translated
        repo.translate("ref1", comment)
        advanceUntilIdle()
        (states.last() is Translation.Done) shouldBe true
        bodies shouldHaveSize 2
        job.cancel()
    }

    @Test
    fun `what is remembered is offered on tap, shown at once by it, and shown without it automatically`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (prefs, repo, bodies) = translationRepo(dispatcher) { 200 to translated }
        val states = mutableListOf<Translation>()
        val job = launch(dispatcher) { repo.translation("ref1", comment).collect { states += it } }
        advanceUntilIdle()
        (states.last() is Translation.Done) shouldBe true

        prefs.translateMode.set(CommentsTranslateMode.ON_TAP.id)
        advanceUntilIdle()
        states.last() shouldBe offered
        prefs.translateMode.set(CommentsTranslateMode.AUTO.id)
        advanceUntilIdle()
        (states.last() is Translation.Done) shouldBe true
        prefs.translateMode.set(CommentsTranslateMode.ON_TAP.id)
        advanceUntilIdle()
        states.last() shouldBe offered

        repo.translate("ref1", comment)
        advanceUntilIdle()
        (states.last() is Translation.Done) shouldBe true
        bodies shouldHaveSize 1
        job.cancel()
    }

    @Test
    fun `nothing is asked again on tap, and automatic goes on by itself`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var answer = pending
        val (prefs, repo, bodies) = translationRepo(dispatcher) { 200 to answer }
        val states = mutableListOf<Translation>()
        val job = launch(dispatcher) { repo.translation("ref1", comment).collect { states += it } }
        advanceTimeBy(100L)
        runCurrent()
        states.last() shouldBe Translation.Running

        prefs.translateMode.set(CommentsTranslateMode.ON_TAP.id)
        advanceUntilIdle()
        states.last() shouldBe offered
        bodies shouldHaveSize 1

        answer = translated
        prefs.translateMode.set(CommentsTranslateMode.AUTO.id)
        advanceUntilIdle()
        (states.last() is Translation.Done) shouldBe true
        bodies shouldHaveSize 2
        job.cancel()
    }

    @Test
    fun `an answer that comes after the mode changed is shown as the new mode wants it`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val changes = listOf(
            CommentsTranslateMode.AUTO to CommentsTranslateMode.ON_TAP,
            CommentsTranslateMode.ON_TAP to CommentsTranslateMode.AUTO,
            CommentsTranslateMode.AUTO to CommentsTranslateMode.NEVER,
        )
        for ((before, after) in changes) {
            val gate = CompletableDeferred<Unit>()
            val (prefs, repo, bodies) = translationRepo(dispatcher, before) {
                gate.await()
                200 to translated
            }
            val states = mutableListOf<Translation>()
            val job = launch(dispatcher) { repo.translation("ref1", comment).collect { states += it } }
            if (before == CommentsTranslateMode.ON_TAP) repo.translate("ref1", comment)
            advanceUntilIdle()
            states.last() shouldBe Translation.Running

            prefs.translateMode.set(after.id)
            advanceUntilIdle()
            gate.complete(Unit)
            advanceUntilIdle()
            when (after) {
                CommentsTranslateMode.AUTO -> (states.last() is Translation.Done) shouldBe true
                CommentsTranslateMode.ON_TAP -> states.last() shouldBe offered
                CommentsTranslateMode.NEVER -> states.last() shouldBe Translation.None
            }
            bodies shouldHaveSize 1
            job.cancel()
        }
    }

    @Test
    fun `no translation is asked for while comments are off`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (prefs, repo, bodies) = translationRepo(dispatcher) { 200 to translated }
        prefs.enabled.set(false)
        val states = mutableListOf<Translation>()
        val job = launch(dispatcher) { repo.translation("ref1", comment).collect { states += it } }
        repo.translate("ref1", comment)
        advanceUntilIdle()
        states.last() shouldBe Translation.None
        bodies shouldHaveSize 0
        job.cancel()
    }

    @Test
    fun `a tapped translation is not sent once its site is switched off`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (prefs, repo, bodies) = translationRepo(dispatcher, CommentsTranslateMode.ON_TAP) { 200 to translated }
        val toons = "toons:en:95:e1"
        val seen = launch(dispatcher) { repo.translation(toons, comment).collect {} }
        advanceUntilIdle()
        // Its group leaves the page with the switch, before the job of the tap runs
        seen.cancel()
        runCurrent()
        repo.translate(toons, comment)
        repo.reveal(toons, comment, 1)
        repo.translate("reviews:en:7", comment)
        prefs.sitesConfig.set("toons:0,reviews:1")
        advanceUntilIdle()
        bodies.single().contains("reviews:en:7") shouldBe true

        prefs.sitesConfig.set("toons:1,reviews:1")
        val states = mutableListOf<Translation>()
        val job = launch(dispatcher) { repo.translation(toons, comment).collect { states += it } }
        advanceUntilIdle()
        states.last() shouldBe offered
        bodies shouldHaveSize 1

        repo.translate(toons, comment)
        advanceUntilIdle()
        (states.last() is Translation.Done) shouldBe true
        job.cancel()
    }

    /** Tells of a change of the switches only after a second. */
    private class LateStore(private val store: PreferenceStore = InMemoryPreferenceStore()) : PreferenceStore by store {
        override fun getString(key: String, defaultValue: String): Preference<String> {
            val preference = store.getString(key, defaultValue)
            if (key != "comments_sites_config") return preference
            return object : Preference<String> by preference {
                override fun changes() = preference.changes().onEach { delay(1_000L) }
            }
        }
    }

    @Test
    fun `the stored switch of a listed site counts before the list of sites has followed it`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val gate = CompletableDeferred<Unit>()
        val (prefs, repo, bodies) = translationRepo(dispatcher, CommentsTranslateMode.ON_TAP, store = LateStore()) {
            gate.await()
            200 to translated
        }
        prefs.setRememberedSites(
            listOf("comics" to true, "toons" to true, "reviews" to false).map { (site, isOn) ->
                CommentSiteInfo(site, site, listOf("title"), true, listOf("best"), defaultOn = isOn)
            },
        )
        prefs.sitesConfig.set("comics:1,toons:1")
        advanceUntilIdle()
        repo.sites.value.map { it.id to it.enabled } shouldBe
            listOf("comics" to true, "toons" to true, "reviews" to false)

        repo.translate("comics:en:1", comment)
        advanceUntilIdle()
        bodies shouldHaveSize 1
        // These wait behind it. For the last one the user chose nothing
        repo.translate("toons:en:95:e1", comment)
        repo.translate("reviews:en:7", comment)
        advanceUntilIdle()

        prefs.sitesConfig.set("comics:1,toons:0")
        gate.complete(Unit)
        runCurrent()
        repo.sites.value.single { it.id == "toons" }.enabled shouldBe true
        advanceUntilIdle()
        bodies.single().contains("comics:en:1") shouldBe true
    }

    @Test
    fun `a passage that came counts though another one failed, and only that one is asked again`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var revealed = passages("failed", 1)
        val (_, repo, bodies) = translationRepo(dispatcher, CommentsTranslateMode.ON_TAP) { body ->
            200 to if (body.contains("reveal")) revealed else translated
        }
        val states = mutableListOf<Translation>()
        val job = launch(dispatcher) { repo.translation("ref1", comment).collect { states += it } }
        repo.reveal("ref1", comment, 1)
        repo.reveal("ref1", comment, 2)
        advanceUntilIdle()
        repo.translate("ref1", comment)
        advanceUntilIdle()

        bodies.last().contains(""""reveal":[1,2]""") shouldBe true
        states.last().passage(1) shouldBe "tr1"
        states.last().passage(2) shouldBe null

        revealed = passages("ok", 2)
        repo.translate("ref1", comment)
        advanceUntilIdle()
        bodies.last().contains(""""reveal":[2]""") shouldBe true
        states.last().passage(1) shouldBe "tr1"
        states.last().passage(2) shouldBe "tr2"
        job.cancel()
    }

    @Test
    fun `an ok without a passage leaves its original and ends the question`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (_, repo, bodies) = translationRepo(dispatcher, CommentsTranslateMode.ON_TAP) { body ->
            200 to if (body.contains("reveal")) passages("ok", 1) else translated
        }
        repo.reveal("ref1", comment, 1)
        repo.reveal("ref1", comment, 2)
        advanceUntilIdle()
        repo.translate("ref1", comment)
        advanceUntilIdle()
        bodies shouldHaveSize 2

        // Coming back would resume whatever is still open
        val states = mutableListOf<Translation>()
        val job = launch(dispatcher) { repo.translation("ref1", comment).collect { states += it } }
        advanceUntilIdle()
        states.last().passage(1) shouldBe "tr1"
        states.last().passage(2) shouldBe null
        bodies shouldHaveSize 2
        job.cancel()
    }

    @Test
    fun `only the passage that is still pending is asked for again`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (_, repo, bodies) = translationRepo(dispatcher, CommentsTranslateMode.ON_TAP) { body ->
            when {
                body.contains(""""reveal":[1,2]""") -> 200 to passages("pending", 1)
                body.contains("reveal") -> 200 to passages("ok", 2)
                else -> 200 to translated
            }
        }
        val states = mutableListOf<Translation>()
        val job = launch(dispatcher) { repo.translation("ref1", comment).collect { states += it } }
        repo.reveal("ref1", comment, 1)
        repo.reveal("ref1", comment, 2)
        advanceUntilIdle()
        repo.translate("ref1", comment)
        advanceUntilIdle()
        bodies shouldHaveSize 3
        bodies.last().contains(""""reveal":[2]""") shouldBe true
        states.last().passage(1) shouldBe "tr1"
        states.last().passage(2) shouldBe "tr2"
        job.cancel()
    }

    @Test
    fun `text and passage that are pending together are both asked for again`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var isReady = false
        val (_, repo, _) = translationRepo(dispatcher) { body ->
            when {
                !isReady -> 200 to pending
                body.contains("reveal") -> 200 to passages("ok", 1)
                else -> 200 to translated
            }
        }
        val states = mutableListOf<Translation>()
        val job = launch(dispatcher) { repo.translation("ref1", comment).collect { states += it } }
        repo.reveal("ref1", comment, 1)
        advanceTimeBy(200L)
        runCurrent()
        states.last() shouldBe Translation.Running

        isReady = true
        advanceUntilIdle()
        states.last().passage(1) shouldBe "tr1"
        job.cancel()
    }
}
