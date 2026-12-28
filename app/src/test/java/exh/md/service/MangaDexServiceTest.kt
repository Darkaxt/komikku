package exh.md.service

import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Test

class MangaDexServiceTest {

    private val sent = mutableListOf<Request>()
    private val client = OkHttpClient.Builder()
        .addInterceptor { chain ->
            sent += chain.request()
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body("""{"limit":20,"offset":0,"total":0,"data":[]}""".toResponseBody())
                .build()
        }
        .build()
    private val service = MangaDexService(client, Headers.Builder().build())

    @Test
    fun `a search asks for the title within the content ratings`() {
        runBlocking { service.searchManga(" Blue & Red ", listOf("safe", "suggestive")) }.data.shouldBeEmpty()

        val url = sent.single().url
        url.encodedPath shouldBe "/manga"
        url.queryParameter("title") shouldBe "Blue & Red"
        url.queryParameterValues("contentRating[]").shouldContainExactly("safe", "suggestive")
    }
}
