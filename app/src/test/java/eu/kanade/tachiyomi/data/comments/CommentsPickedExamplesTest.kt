package eu.kanade.tachiyomi.data.comments

import eu.kanade.tachiyomi.data.scores.InMemoryPreferenceStore
import eu.kanade.tachiyomi.data.scores.ScoreIds
import eu.kanade.tachiyomi.data.scores.ScoreOverridesStore
import eu.kanade.tachiyomi.data.scores.ScoreQueryResolver
import eu.kanade.tachiyomi.data.scores.ScoresPreferences
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.jupiter.api.Test
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga
import java.io.File

/** The server's examples of a chapter with picked episodes, from the user's choice to the marked groups. */
class CommentsPickedExamplesTest {

    private val toons = PickFrom("toons", "95", "en")
    private val comics = PickFrom("comics", "95", "en")
    private val chapter1 = chapter("Chapter 1", 1.0)
    private val chapter2 = chapter("Chapter 2", 2.0)
    private val extra = chapter("Extra", -1.0)

    @Test
    fun `the chapter after a picked one`() = runTest {
        ask("chapter_after_picking", chapter2, Pick(toons, chapter1, "e1")) shouldBe listOf(toons)
    }

    @Test
    fun `the very chapter that was picked, without a number`() = runTest {
        ask("chapter_picked_exactly", extra, Pick(toons, extra, "e2")) shouldBe listOf(toons)
    }

    @Test
    fun `picked on two sites, for another chapter and for this one`() = runTest {
        ask(
            "chapter_picked_on_two_sites",
            chapter2,
            Pick(toons, chapter1, "e1"),
            Pick(comics, chapter2, "e2"),
        ) shouldBe listOf(toons, comics)
    }

    private class Pick(val from: PickFrom, val chapter: Chapter, val episode: String)

    /** Compares the app's question with the example's and returns what the groups of its answer are marked with. */
    private suspend fun ask(example: String, chapter: Chapter, vararg picks: Pick): List<PickFrom?> {
        val file = Json.parseToJsonElement(File("src/test/resources/comments/$example.json").readText()).jsonObject
        val store = InMemoryPreferenceStore()
        val scoresPreferences = ScoresPreferences(store)
        scoresPreferences.setServer("https://scores.example.test", "test-key")
        val pickedStore = CommentsPickedStore(CommentsPreferences(store))
        val title = Manga.create()
            .copy(id = 1L, source = 10L, url = "/title/1", ogTitle = "Secret Tower", ogAuthor = "Lee Writer")
        picks.forEach {
            val episode = Episode(it.episode, null, "", null)
            pickedStore.pick(title.source, title.url, PickMatch.of(null, ScoreIds()), it.from, it.chapter, episode)
        }
        val overrides = ScoreOverridesStore(scoresPreferences)
        val request = CommentsRequestBuilder(
            queryResolver = ScoreQueryResolver(overrides, { emptyList() }, { null }),
            pickedStore = pickedStore,
            sourceBaseUrl = { null },
        ).build(
            subject = CommentsSubject.Chapter(title, chapter, listOf(chapter1, chapter2, extra)),
            override = null,
            trackIds = ScoreIds(),
            sites = emptyList(),
            target = "en",
        ).shouldNotBeNull().request

        var question = ""
        val http = OkHttpClient.Builder()
            .addInterceptor { chain ->
                question = Buffer().also { chain.request().body!!.writeTo(it) }.readUtf8()
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("ok")
                    .body(file.getValue("answer").toString().toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val answer = CommentsClient(scoresPreferences, clientFactory = { http }).fetchComments(request)

        val expected = file.getValue("request").jsonObject.getValue("body")
        comparable(Json.parseToJsonElement(question)) shouldBe comparable(expected)
        answer.groups.forEach { it.items.shouldNotBeEmpty() }
        val shown = CommentsState(answer.groups).withPicks(request.chapter.shouldNotBeNull().picked, match = "")
        return shown.groups.map { it.picked }
    }

    /** 2 and 2.0 are the same. For an exact pick the server reads neither `number` nor `unbroken`. */
    private fun comparable(element: JsonElement): JsonElement = when (element) {
        is JsonArray -> JsonArray(element.map(::comparable))
        is JsonObject -> {
            val isExact = element["exact"] == JsonPrimitive(true)
            val read = if (isExact) element - setOf("number", "unbroken") else element
            JsonObject(read.mapValues { comparable(it.value) })
        }
        is JsonPrimitive -> element.takeUnless { it.isString }?.doubleOrNull?.let { JsonPrimitive(it) } ?: element
    }

    private fun chapter(name: String, number: Double) =
        Chapter.create().copy(url = "/chapter/$name", name = name, chapterNumber = number)
}
