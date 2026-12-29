package eu.kanade.tachiyomi.data.comments

import eu.kanade.tachiyomi.data.scores.InMemoryPreferenceStore
import eu.kanade.tachiyomi.data.scores.ScoresPreferences
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.File

class CommentsDecoderAndClientTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `decodes every example file in test resources`() {
        val dir = File("src/test/resources/comments")
        val files = dir.listFiles { f -> f.extension == "json" }?.sortedBy { it.name } ?: emptyList()
        files.size shouldBe 32

        for (file in files) {
            val root = json.parseToJsonElement(file.readText()).jsonObject
            val req = root["request"]!!.jsonObject
            val path = req["path"]!!.jsonPrimitive.content
            val status = root["status"]!!.jsonPrimitive.int
            val answer = root["answer"]!!

            if (status != 200) continue
            when (path) {
                "/comments/sites" -> {
                    val sites = CommentsDecoder.decodeSites(answer)
                    sites shouldHaveSize 2
                }
                "/comments/languages" -> {
                    val langs = CommentsDecoder.decodeLanguages(answer)
                    langs.from.isNotEmpty() shouldBe true
                    langs.to.isNotEmpty() shouldBe true
                }
                "/comments" -> {
                    val res = CommentsDecoder.decodeComments(answer, nowMillis = 1_800_000_000_000L)
                    res.sites.isNotEmpty() shouldBe true
                }
                "/comments/page" -> {
                    val page = CommentsDecoder.decodePage(answer)
                    page.items.isNotEmpty() shouldBe true
                }
                "/comments/episodes" -> {
                    val window = CommentsDecoder.decodeEpisodes(answer)
                    window.episodes.isNotEmpty() shouldBe true
                }
                "/comments/translate" -> {
                    val items = CommentsDecoder.decodeTranslate(answer)
                    items.isNotEmpty() shouldBe true
                }
            }
        }
    }

    @Test
    fun `drops broken comments, ignores unknown fields, and allows http and https links only`() {
        val raw = """
            {
              "groups": [
                {
                  "ref": "reviews::7",
                  "site": "reviews",
                  "name": "Reader Reviews",
                  "scope": "title",
                  "label": "Reviews",
                  "url": "javascript:alert(1)",
                  "orders": ["best", "unknown_order"],
                  "order": "best",
                  "extra_field": 123,
                  "items": [
                    {"id": "broken_no_text", "rev": "r1", "author": "a"},
                    {
                      "id": "good",
                      "rev": "r2",
                      "author": "reader",
                      "text": [
                        {
                          "kind": "text",
                          "spans": [
                            {"text": "safe", "link": "https://example.test/page"},
                            {"text": "bad", "link": "javascript:void(0)"},
                            {"text": "ftp", "link": "ftp://example.test/file"}
                          ]
                        }
                      ],
                      "url": "https://example.test/c/1",
                      "created": 1800000000.0,
                      "spoiler": false,
                      "replies": 0
                    }
                  ],
                  "fresh_until": 1800086400.0,
                  "stale": false
                }
              ],
              "sites": [{"site": "reviews", "state": "ok", "unknown": true}]
            }
        """.trimIndent()
        val res = CommentsDecoder.decodeComments(json.parseToJsonElement(raw), nowMillis = 1_800_000_000_000L)
        res.groups shouldHaveSize 1
        val group = res.groups.first()
        group.url shouldBe ""
        group.orders shouldBe listOf(CommentOrder.BEST)
        group.items shouldHaveSize 1
        val spans = group.items.first().text.first().spans
        (spans[0] as CommentSpan.Text).link shouldBe "https://example.test/page"
        (spans[1] as CommentSpan.Text).link.shouldBeNull()
        (spans[2] as CommentSpan.Text).link.shouldBeNull()
    }

    @Test
    fun `handles 404 unsupported, 409 start again, and 502 503 retry_after`() = runTest {
        val store = InMemoryPreferenceStore()
        val scoresPrefs = ScoresPreferences(store)
        scoresPrefs.setServer("https://scores.example.test", "test-key")

        var nextCode = 404
        var nextBody = """{"error":"Not found"}"""
        val http = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(nextCode)
                    .message("status")
                    .body(nextBody.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val client = CommentsClient(scoresPrefs, clientFactory = { http })

        assertThrows<CommentsNotSupportedException> {
            client.getSites()
        }

        nextCode = 409
        nextBody = """{"error":"Cursor gone"}"""
        client.fetchPage("reviews::7", CommentOrder.BEST, cursor = "spent") shouldBe CommentPage.StartAgain

        nextCode = 502
        nextBody = """{"error":"Site failed","retry_after":90}"""
        val err502 = assertThrows<CommentsException> {
            client.fetchPage("reviews::7", CommentOrder.BEST)
        }
        err502.httpCode shouldBe 502
        err502.retryAfter shouldBe 90

        nextCode = 503
        nextBody = """{"error":"Not ready yet","retry_after":3}"""
        val err503 = assertThrows<CommentsException> {
            client.fetchEpisodes(PickFrom("toons", "95", "en"), near = 2.0)
        }
        err503.httpCode shouldBe 503
        err503.retryAfter shouldBe 3
    }
}
