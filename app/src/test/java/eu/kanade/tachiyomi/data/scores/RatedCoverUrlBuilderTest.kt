package eu.kanade.tachiyomi.data.scores

import eu.kanade.tachiyomi.network.interceptor.ByparrInterceptor
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.source.online.LoginSource
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Test

class RatedCoverUrlBuilderTest {

    private fun cleanHttpSource(
        baseUrl: String = "https://cdn.example.org",
        headers: Headers = Headers.headersOf("User-Agent", "TestAgent"),
        cookieJar: CookieJar = CookieJar.NO_COOKIES,
        client: OkHttpClient = OkHttpClient.Builder().cookieJar(cookieJar).build(),
    ): HttpSource = mockk {
        every { this@mockk.baseUrl } returns baseUrl
        every { this@mockk.headers } returns headers
        every { this@mockk.client } returns client
    }

    @Test
    fun `builds rated cover url with 2 chips below 130dp and 3 chips from 130dp`() {
        val prefs = ScoresPreferences(InMemoryPreferenceStore()).apply {
            setServer("https://scores.example.com/", "k")
        }
        val entry = ScoreEntry(
            status = ScoreStatus.MATCHED,
            id = 2060L,
            ratings = listOf(ScoreRating("myanimelist", 8.5, 85)),
            cover = "v123",
        )

        val narrow = RatedCoverUrlBuilder.build(
            entry = entry,
            aspect = 0.667f,
            widthPx = 300,
            widthDp = 96f,
            chipPosition = ChipPosition.LEFT_CENTER,
            preferences = prefs,
        )
        narrow.shouldNotBeNull()
        narrow shouldContain "/-/mangabaka/rating-order/2060.jpg?"
        narrow shouldContain "maxRatings=2"
        narrow shouldContain "ratingBarPos=left-center"
        narrow shouldContain "fontScale=1.5"
        narrow shouldContain "v=v123"
        narrow shouldNotContain "img="

        val wide = RatedCoverUrlBuilder.build(
            entry = entry,
            aspect = 0.667f,
            widthPx = 500,
            widthDp = 130f,
            chipPosition = ChipPosition.BOTTOM,
            preferences = prefs,
        )
        wide.shouldNotBeNull()
        wide shouldContain "maxRatings=3"
        wide shouldContain "ratingBarPos=bottom"
        wide shouldContain "fontScale=1.1"

        val large = RatedCoverUrlBuilder.build(
            entry = entry,
            aspect = 0.667f,
            widthPx = 500,
            widthDp = 215f,
            chipPosition = ChipPosition.BOTTOM,
            preferences = prefs,
        )
        large.shouldNotBeNull()
        large shouldNotContain "fontScale"
    }

    @Test
    fun `text is larger on small covers, in the steps the server takes`() {
        val scales = listOf(40, 88, 96, 110, 120, 128, 130, 150, 215).associateWith {
            RatedCoverUrlBuilder.fontScale(it.toFloat())
        }
        scales shouldBe mapOf(
            40 to "1.5",
            88 to "1.5",
            96 to "1.5",
            110 to "1.3",
            120 to "1.2",
            128 to "1.2",
            130 to "1.1",
            150 to null,
            215 to null,
        )
        val steps = setOf(null, "1.1", "1.2", "1.3", "1.4", "1.5")
        (1..1000).all { RatedCoverUrlBuilder.fontScale(it.toFloat()) in steps } shouldBe true
        RatedCoverUrlBuilder.fontScale(0f) shouldBe null
        RatedCoverUrlBuilder.fontScale(Float.NaN) shouldBe null
    }

    @Test
    fun `refuses private hosts, credentials, custom headers, cookies, login and byparr for img`() {
        val cleanSource = cleanHttpSource()

        // Public clean source is eligible
        RatedCoverUrlBuilder.isSourceCoverEligible("https://covers.example.org/1.jpg", cleanSource) shouldBe true

        // Private / local hosts refused
        val privateUrls = listOf(
            "http://localhost/1.jpg",
            "http://127.0.0.1/1.jpg",
            "http://10.0.0.5/1.jpg",
            "http://192.168.1.10/1.jpg",
            "http://172.16.0.1/1.jpg",
            "http://100.64.0.1/1.jpg",
            "http://[::1]/1.jpg",
            "http://[fc00::1]/1.jpg",
            "http://nas/1.jpg",
            "http://nas./1.jpg",
            "http://komga.local/1.jpg",
            "https://mybox.tailnet.ts.net/1.jpg",
        )
        for (url in privateUrls) {
            RatedCoverUrlBuilder.isSourceCoverEligible(url, cleanSource) shouldBe false
        }

        // Credentials / key in URL refused
        RatedCoverUrlBuilder.isSourceCoverEligible("https://user:pass@covers.example.org/1.jpg", cleanSource) shouldBe false
        RatedCoverUrlBuilder.isSourceCoverEligible("https://covers.example.org/1.jpg?token=abc", cleanSource) shouldBe false
        RatedCoverUrlBuilder.isSourceCoverEligible("https://covers.example.org/1.jpg?apikey=abc", cleanSource) shouldBe false

        // Custom headers (Referer, Authorization) refused
        val refererSource = cleanHttpSource(headers = Headers.headersOf("Referer", "https://site.example.org/"))
        RatedCoverUrlBuilder.isSourceCoverEligible("https://covers.example.org/1.jpg", refererSource) shouldBe false

        // Cookies present refused
        val cookieJar = object : CookieJar {
            override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {}
            override fun loadForRequest(url: HttpUrl): List<Cookie> = listOf(
                Cookie.Builder().name("sid").value("1").domain("covers.example.org").build(),
            )
        }
        val cookieSource = cleanHttpSource(cookieJar = cookieJar)
        RatedCoverUrlBuilder.isSourceCoverEligible("https://covers.example.org/1.jpg", cookieSource) shouldBe false

        // LoginSource refused
        val loginSource = mockk<LoginSource>()
        RatedCoverUrlBuilder.isSourceCoverEligible("https://covers.example.org/1.jpg", loginSource) shouldBe false

        // Non-HttpSource / null refused
        val nonHttp = mockk<Source>()
        RatedCoverUrlBuilder.isSourceCoverEligible("https://covers.example.org/1.jpg", nonHttp) shouldBe false
        RatedCoverUrlBuilder.isSourceCoverEligible("https://covers.example.org/1.jpg", null) shouldBe false

        // Byparr active for host refused
        val byparrInterceptor = mockk<ByparrInterceptor> {
            every { usesByparr(any()) } returns false
            every { usesByparr("covers.example.org") } returns true
        }
        val byparrClient = OkHttpClient.Builder().addInterceptor(byparrInterceptor).build()
        val byparrSource = cleanHttpSource(client = byparrClient)
        RatedCoverUrlBuilder.isSourceCoverEligible("https://covers.example.org/1.jpg", byparrSource) shouldBe false
    }

    @Test
    fun `a source that fails to answer gets the standard picture`() {
        val prefs = ScoresPreferences(InMemoryPreferenceStore()).apply {
            setServer("https://scores.example.com/", "k")
            coverPicture.set(CoverPicture.SOURCE.id)
        }
        fun url(source: HttpSource) = RatedCoverUrlBuilder.buildForId(
            mangabakaId = 2060L,
            preferences = prefs,
            sourceCoverUrl = "https://covers.example.org/1.jpg",
            source = source,
        )
        url(cleanHttpSource()).shouldNotBeNull() shouldContain "img="

        val failures = listOf(IllegalStateException("not logged in"), NoClassDefFoundError("Missing"))
        for (failure in failures) {
            val sources = listOf(
                cleanHttpSource().also { every { it.headers } throws failure },
                cleanHttpSource().also { every { it.baseUrl } throws failure },
                cleanHttpSource().also { every { it.client } throws failure },
            )
            for (source in sources) url(source).shouldNotBeNull() shouldNotContain "img="
        }

        val cancelled = cleanHttpSource().also { every { it.headers } throws CancellationException() }
        shouldThrow<CancellationException> { url(cancelled) }
    }
}
