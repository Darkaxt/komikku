package eu.kanade.tachiyomi.network.interceptor

import eu.kanade.tachiyomi.network.ByparrClient
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Asks a real Byparr for a page of a site that challenges the app. Runs only when BYPARR_URL is set; BYPARR_TEST_URL
 * picks another page, for when this one is no longer challenged.
 */
@EnabledIfEnvironmentVariable(named = "BYPARR_URL", matches = "http.+")
class ByparrLiveTest {

    @Test
    fun `a challenged page comes back complete`() {
        val url = System.getenv("BYPARR_TEST_URL") ?: "https://www.natomanga.com/search/story/one"
        var challenges = 0
        val solver = Interceptor { chain ->
            val response = chain.proceed(chain.request())
            if (!response.isCloudflareChallenge()) return@Interceptor response
            challenges++
            response.close()
            throw IOException("Failed to bypass Cloudflare", CloudflareBypassException(response.challengedRequest()))
        }
        val byparr = ByparrClient { System.getenv("BYPARR_URL") }
        byparr.checkReady()
        val client = OkHttpClient.Builder()
            .callTimeout(120, TimeUnit.SECONDS)
            .addInterceptor(ByparrInterceptor(byparr, solver, { "Failed to bypass Cloudflare" }))
            .addInterceptor(solver)
            .build()

        client.newCall(Request.Builder().url(url).build()).execute().use { response ->
            challenges shouldBe 1
            response.code shouldBe 200
            val page = Jsoup.parse(response.body.string(), response.request.url.toString())
            page.select("a[href*=/manga/]").shouldNotBeEmpty()
        }
    }
}
