package eu.kanade.tachiyomi.data.comments

import eu.kanade.tachiyomi.data.scores.InMemoryPreferenceStore
import eu.kanade.tachiyomi.data.scores.ScoreIds
import eu.kanade.tachiyomi.data.scores.ScoreOverride
import eu.kanade.tachiyomi.data.scores.ScoreOverridesStore
import eu.kanade.tachiyomi.data.scores.ScoreQueryResolver
import eu.kanade.tachiyomi.data.scores.ScoresLookup
import eu.kanade.tachiyomi.data.scores.ScoresPreferences
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

class CommentsRequestBuilderTest {
    private val store = InMemoryPreferenceStore()
    private val overrides = ScoreOverridesStore(ScoresPreferences(store))
    private val resolver = ScoreQueryResolver(overrides, { emptyList() }, { null })
    private val builder = CommentsRequestBuilder(resolver, CommentsPickedStore(CommentsPreferences(store))) { null }
    private val title = testManga(url = "/title/1")

    private suspend fun requestFor(
        trackIds: ScoreIds = ScoreIds(),
        override: ScoreOverride? = null,
        absentSitesOff: List<String> = emptyList(),
    ) = builder.build(
        subject = CommentsSubject.Title(title),
        override = override,
        trackIds = trackIds,
        sites = emptyList(),
        target = "en",
        absentSitesOff = absentSitesOff,
    ).shouldNotBeNull().request

    @Test
    fun `asks for a title with two trackers with all that the scores ask with`() = runTest {
        val trackIds = ScoreIds(anilist = 7L, mal = 8L)
        val scores = ScoresLookup.buildMatchItem("0", resolver.resolve(title, trackIds))
        val request = requestFor(trackIds)

        request.mode shouldBe CommentQueryMode.LINKED
        request.title shouldBe scores.title
        request.author shouldBe scores.author
        request.author shouldBe "Lee Writer"
        request.ids shouldBe scores.ids
    }

    @Test
    fun `a manual link goes without the author, which could contradict it`() = runTest {
        overrides.link(title.source, title.url, 42L)
        val request = requestFor(override = ScoreOverride.Link(42L))

        request.id shouldBe 42L
        request.author.shouldBeNull()
    }

    @Test
    fun `sends no more switched off sites than the server takes`() = runTest {
        requestFor(absentSitesOff = List(60) { "old$it" }).off shouldHaveSize 50
    }
}
