package eu.kanade.tachiyomi.network.interceptor

import eu.kanade.tachiyomi.network.ByparrClient
import eu.kanade.tachiyomi.network.asImageRequest
import eu.kanade.tachiyomi.network.await
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.FormBody
import okhttp3.Headers.Companion.headersOf
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.BufferedSink
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class ByparrInterceptorTest {

    private val executor = Executors.newCachedThreadPool()
    private var challenged = true
    private var now = 0L
    private var solverRuns = 0
    private val asked = CopyOnWriteArrayList<JsonObject>()
    private var byparrAnswer: () -> MockResponse = { reply(200, solution()) }

    private var sitePosts = 0
    private val received = CopyOnWriteArrayList<RecordedRequest>()
    private val site = server { request ->
        when {
            request.url.encodedPath == "/token" -> reply(200, "token")
            request.body?.utf8() == "op=session" -> reply(200, "session")
            request.url.encodedPath == "/submit" -> {
                sitePosts++
                reply(302, "", "Location", "/done")
            }
            challenged -> reply(403, "challenge", "cf-mitigated", "challenge", "Server", "cloudflare")
            else -> reply(200, "direct")
        }.also { received += request }
    }
    private var readyAnswer = """{"status":"ok","version":"1","browser":{"active":false}}"""
    private val service = server { request ->
        if (request.url.encodedPath == "/ready") return@server reply(200, readyAnswer)
        val body = request.body?.utf8().orEmpty()
        if (body.isNotEmpty()) asked += Json.parseToJsonElement(body).jsonObject
        byparrAnswer()
    }
    private var address = "http://127.0.0.1:${service.port}"

    // Like CloudflareInterceptor: sends the request again when its WebView passes the challenge, fails when it can't
    private var solverWorks = false
    private val solver = Interceptor { chain ->
        val response = chain.proceed(chain.request())
        if (!response.isCloudflareChallenge()) return@Interceptor response
        if (chain.request().tag(ByparrAttempt::class)?.returnsChallenge(response) == true) return@Interceptor response
        solverRuns++
        response.close()
        if (solverWorks) {
            challenged = false
            return@Interceptor chain.proceed(chain.request())
        }
        throw IOException("Failed to bypass Cloudflare", CloudflareBypassException(response.challengedRequest()))
    }

    @AfterEach
    fun tearDown() {
        site.close()
        service.close()
        executor.shutdownNow()
    }

    @Test
    fun `a page the solver can't get comes from Byparr`() {
        val response = client().get("/manga?q=1")

        response.code shouldBe 200
        response.body.string() shouldBe "<html>page é</html>"
        response.request.url.toString() shouldBe "https://site.example/final"
        response.header("X-Site") shouldBe "yes"
        response.header("Set-Cookie") shouldBe null
        response.header("Content-Encoding") shouldBe null
        asked.single().text("cmd") shouldBe "request.get"
        asked.single().text("url") shouldBe siteUrl("/manga?q=1")
    }

    @Test
    fun `without an address or a challenge Byparr is not asked`() {
        val client = client()
        challenged = false
        client.get("/").body.string() shouldBe "direct"

        challenged = true
        address = ""
        shouldThrow<IOException> { client.get("/") }.message shouldBe "Failed to bypass Cloudflare"
        asked.size shouldBe 0
    }

    @Test
    fun `a tracker with a source's client never asks Byparr and keeps the source's login`() {
        val login = Interceptor { it.proceed(it.request().newBuilder().header("X-Login", "source").build()) }
        val tracker = client().newBuilder().addInterceptor(login).build().withoutByparr()

        shouldThrow<IOException> { tracker.get("/api/v1/series/1") }.message shouldBe "Failed to bypass Cloudflare"
        asked.size shouldBe 0
        received.single().headers["X-Login"] shouldBe "source"
    }

    @Test
    fun `what a tracker asks through an extension never goes to Byparr, on any thread`() {
        // An extension builds its own client from the source's
        val extension = client().newBuilder().addInterceptor { it.proceed(it.request()) }.build()
        val request = Request.Builder().url(siteUrl("/manga?title=a")).build()

        runBlocking {
            withoutByparr {
                shouldThrow<IOException> { extension.newCall(request).await() }
                withContext(Dispatchers.IO) {
                    val details = async { runCatching { extension.newCall(request).await() } }
                    details.await().isFailure shouldBe true
                }
            }
            asked.size shouldBe 0

            // Browsing the same source still can
            extension.newCall(request).await().close()
            withContext(Dispatchers.IO) { extension.newCall(request).await().close() }
        }
        asked.size shouldBe 2
    }

    @Test
    fun `after a failure the solver is skipped for 30 minutes`() {
        val client = client()
        repeat(3) { client.get("/").close() }
        solverRuns shouldBe 1

        now += TimeUnit.MINUTES.toNanos(31)
        client.get("/").close()
        solverRuns shouldBe 2

        challenged = false
        client.get("/").body.string() shouldBe "direct"
        asked.size shouldBe 4
    }

    @Test
    fun `the solver is skipped longer each time it fails again`() {
        val client = client()
        fun runsAfter(minutes: Long): Int {
            now += TimeUnit.MINUTES.toNanos(minutes)
            client.get("/").close()
            return solverRuns
        }
        runsAfter(0) shouldBe 1
        runsAfter(31) shouldBe 2
        runsAfter(31) shouldBe 2
        runsAfter(30) shouldBe 3

        // Never longer than a day
        repeat(10) { runsAfter(TimeUnit.DAYS.toMinutes(1)) }
        solverRuns shouldBe 13

        // When Byparr fails, the solver gets its turn after 30 minutes at most
        now += TimeUnit.MINUTES.toNanos(31)
        byparrAnswer = { reply(404, "") }
        shouldThrow<IOException> { client.get("/") }
        solverRuns shouldBe 13
        shouldThrow<IOException> { client.get("/") }
        solverRuns shouldBe 14

        // Once the site opened by itself, the first pause is short again
        byparrAnswer = { reply(200, solution()) }
        now += TimeUnit.DAYS.toNanos(2)
        challenged = false
        client.get("/").close()
        challenged = true
        runsAfter(0) shouldBe 15
        runsAfter(31) shouldBe 16
    }

    @Test
    fun `application interceptors added later see Byparr's answer in order`() {
        val order = mutableListOf<String>()
        fun step(name: String) = Interceptor { chain ->
            val response = chain.proceed(chain.request().newBuilder().header("X-$name", "1").build())
            order += "$name ${response.code}"
            response.newBuilder().body((response.body.string() + "+$name").toResponseBody()).build()
        }
        val client = client().newBuilder()
            .addInterceptor(step("first"))
            .addInterceptor(step("second"))
            .addNetworkInterceptor(step("network"))
            .build()

        client.get("/").body.string() shouldBe "<html>page é</html>+second+first"

        // The site's challenge went through all three first
        order shouldContainExactly listOf("network 403", "second 403", "first 403", "second 200", "first 200")
        asked.single().getValue("headers").jsonObject.keys shouldBe setOf("X-first", "X-second")
    }

    @Test
    fun `a form is sent with its type and without the app's session`() {
        val request = Request.Builder().url(siteUrl("/ajax"))
            .post(FormBody.Builder().add("action", "chapters").add("id", "7 é").build())
            .header("Cookie", "session=secret")
            .header("User-Agent", "app")
            .header("Sec-Fetch-Mode", "cors")
            .header("X-Requested-With", "XMLHttpRequest")
            .build()
        client().newCall(request).execute().close()

        val sent = asked.single()
        sent.text("cmd") shouldBe "request.post"
        sent.text("postData") shouldBe "action=chapters&id=7+%C3%A9"
        sent.text("preflightUrl") shouldBe siteUrl("/ajax")
        sent.containsKey("replayPostOnChallenge") shouldBe false
        sent.getValue("headers").jsonObject.keys shouldBe setOf("X-Requested-With", "Content-Type")
    }

    @Test
    fun `images, one-time bodies and logins stay with the solver`() {
        val oneShot = object : RequestBody() {
            override fun contentType(): MediaType? = null
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) {
                sink.writeUtf8("once")
            }
        }
        val client = client()
        listOf(
            Request.Builder().url(siteUrl("/page/01.WEBP")).build(),
            Request.Builder().url(siteUrl("/image")).header("Accept", "image/avif,image/webp,*/*").build(),
            Request.Builder().url(siteUrl("/image")).build().asImageRequest(),
            Request.Builder().url(siteUrl("/image")).post(FormBody.Builder().build()).build().asImageRequest(),
            Request.Builder().url(siteUrl("/upload")).post(oneShot).build(),
            Request.Builder().url(siteUrl("/me")).header("Authorization", "Bearer secret").build(),
        ).forEach { request ->
            shouldThrow<IOException> { client.newCall(request).execute() }.message shouldBe "Failed to bypass Cloudflare"
        }
        asked.size shouldBe 0
    }

    @Test
    fun `a form the site already took is not sent again`() {
        val client = client()
        fun submit() {
            val form = FormBody.Builder().add("x", "1").build()
            val request = Request.Builder().url(siteUrl("/submit")).post(form).build()
            client.newCall(request).execute().use { it.code shouldBe 403 }
        }
        // Neither when the solver could pass the challenge, nor when it's skipped
        solverWorks = true
        submit()
        sitePosts shouldBe 1

        solverWorks = false
        client.get("/").close()
        submit()
        sitePosts shouldBe 2
        asked.size shouldBe 1
    }

    @Test
    fun `only the request that was challenged goes to Byparr`() {
        val token = Interceptor { chain ->
            chain.proceed(Request.Builder().url(siteUrl("/token")).header("X-Key", "secret").build()).close()
            chain.proceed(chain.request())
        }
        val client = client().newBuilder().addInterceptor(token).build()
        shouldThrow<IOException> { client.get("/chapter") }.message shouldBe
            "Failed to bypass Cloudflare (Byparr: this kind of request is not supported)"
        asked.size shouldBe 0
    }

    @Test
    fun `another form to the same address does not go to Byparr`() {
        fun form(operation: String) = Request.Builder().url(siteUrl("/api"))
            .post(FormBody.Builder().add("op", operation).build())
        val session = Interceptor { chain ->
            chain.proceed(form("session").header("X-Key", "secret").build()).close()
            chain.proceed(chain.request())
        }
        val client = client().newBuilder().addInterceptor(session).build()
        shouldThrow<IOException> { client.newCall(form("chapter").build()).execute() }.message shouldContain
            "this kind of request is not supported"
        asked.size shouldBe 0
    }

    @Test
    fun `what a network interceptor signs in or replaces does not go to Byparr`() {
        val form = FormBody.Builder().add("op", "chapter").build()
        // The replaced body is as long as the first, which the request already announced
        val changes = listOf<Request.Builder.() -> Request.Builder>(
            { header("Authorization", "Bearer secret") },
            { post(FormBody.Builder().add("op", "encoded").build()) },
            { url(siteUrl("/api?signature=1")) },
        )
        val base = client()
        base.get("/").close()
        asked.size shouldBe 1

        // From here on the solver is skipped for this host, but only for what can go to Byparr
        changes.forEach { change ->
            val client = base.newBuilder()
                .addNetworkInterceptor { chain -> chain.proceed(chain.request().newBuilder().change().build()) }
                .build()
            val request = Request.Builder().url(siteUrl("/api")).post(form).build()
            shouldThrow<IOException> { client.newCall(request).execute() }.message shouldBe
                "Failed to bypass Cloudflare"
        }
        received.count { it.headers["Authorization"] == "Bearer secret" } shouldBe 1
        received.count { it.body?.utf8() == "op=encoded" } shouldBe 1
        received.count { it.url.query == "signature=1" } shouldBe 1
        solverRuns shouldBe 4
        asked.size shouldBe 1
    }

    @Test
    fun `the request goes to Byparr once and as it was challenged`() {
        var tries = 0
        val repeating = Interceptor { chain ->
            tries++
            val form = FormBody.Builder().add("op", "chapter").build()
            val request = chain.request().newBuilder().header("X-Try", "$tries").post(form).build()
            chain.proceed(request).close()
            chain.proceed(request)
        }
        val client = client().newBuilder().addInterceptor(repeating).build()
        shouldThrow<IOException> { client.get("/api") }.message shouldContain "this kind of request is not supported"
        tries shouldBe 2
        asked.single().getValue("headers").jsonObject.text("X-Try") shouldBe "1"
    }

    @Test
    fun `a body of unknown length is sent to the site once and never collected`() {
        challenged = false
        var writes = 0
        val streamed = object : RequestBody() {
            override fun contentType(): MediaType? = null
            override fun writeTo(sink: BufferedSink) {
                writes++
                sink.writeUtf8("part")
            }
        }
        val request = Request.Builder().url(siteUrl("/upload")).post(streamed).build()
        client().newCall(request).execute().close()
        writes shouldBe 1
    }

    @Test
    fun `the check only accepts a working Byparr`() {
        val byparr = ByparrClient { address }
        byparr.checkReady()

        listOf("{}", """{"status":"error","browser":{}}""", "<html></html>").forEach { answer ->
            readyAnswer = answer
            shouldThrow<IOException> { byparr.checkReady() }.message shouldBe "unexpected answer"
        }
    }

    @Test
    fun `the check does not wait for pages`() {
        val busy = CountDownLatch(5)
        val release = CountDownLatch(1)
        byparrAnswer = {
            busy.countDown()
            release.await(30, TimeUnit.SECONDS)
            reply(200, solution())
        }
        val byparr = ByparrClient { address }
        val pages = (1..6).map {
            executor.submit { byparr.fetch(Request.Builder().url(siteUrl("/$it")).build()) { false }.close() }
        }
        busy.await(10, TimeUnit.SECONDS) shouldBe true

        executor.submit { byparr.checkReady() }.get(10, TimeUnit.SECONDS)

        release.countDown()
        pages.forEach { it.get(20, TimeUnit.SECONDS) }
    }

    @Test
    fun `JSON that the browser wrapped in a page is unwrapped`() {
        val wrapped = """<html><head></head><body>{"title":"A &amp; B","n":[1]}</body></html>"""
        byparrAnswer = { reply(200, solution(content = wrapped)) }
        client().get("/ajax").body.string() shouldBe """{"title":"A & B","n":[1]}"""

        val page = "<html><head></head><body>[note] <b>a page</b></body></html>"
        byparrAnswer = { reply(200, solution(content = page)) }
        client().get("/page").body.string() shouldBe page
    }

    @Test
    fun `many requests at once open the solver once and all get their page`() {
        val client = client()
        client.get("/").close()
        val pages = (1..8).map { executor.submit<String> { client.get("/$it").body.string() } }
        pages.forEach { it.get(20, TimeUnit.SECONDS) shouldBe "<html>page é</html>" }
        solverRuns shouldBe 1
        asked.size shouldBe 9
    }

    @Test
    fun `JSON stays JSON and the site's own error is passed on`() {
        byparrAnswer = { reply(200, solution(status = 404, type = "application/json", content = """{"a":1}""")) }
        val response = client().get("/api")
        response.code shouldBe 404
        response.body.contentType().toString() shouldBe "application/json; charset=utf-8"
        response.body.string() shouldBe """{"a":1}"""
    }

    @Test
    fun `the error names Byparr's reason but not its address`() {
        val port = service.port.toString()
        val client = client()
        fun reason(): String {
            val error = shouldThrow<IOException> { client.get("/") }
            error.stackTraceToString() shouldNotContain port
            error.message shouldContain "Failed to bypass Cloudflare (Byparr: "
            return error.message!!.substringAfter("Byparr: ").removeSuffix(")")
        }
        byparrAnswer = { reply(408, """{"detail":"Timed out at $address"}""") }
        reason() shouldBe "the challenge was not passed in time"
        byparrAnswer = { reply(404, """{"message":"No route to $address"}""") }
        reason() shouldBe "HTTP 404"
        byparrAnswer = { reply(200, """{"status":"error","message":"Failed at $address"}""") }
        reason() shouldBe "unexpected answer"

        service.close()
        reason() shouldBe "service not reachable"
    }

    @Test
    fun `canceling the request stops waiting for Byparr`() {
        val reached = CountDownLatch(1)
        val release = CountDownLatch(1)
        byparrAnswer = {
            reached.countDown()
            release.await(20, TimeUnit.SECONDS)
            reply(200, solution())
        }
        val call = client().newCall(Request.Builder().url(siteUrl("/")).build())
        thread {
            reached.await(10, TimeUnit.SECONDS)
            call.cancel()
        }
        val start = System.nanoTime()
        shouldThrow<IOException> { call.execute() }
        release.countDown()
        (TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start) < 10) shouldBe true
    }

    @Test
    fun `addresses are accepted with or without a path`() {
        mapOf(
            "http://host:8191" to "http://host:8191",
            " https://host.example/ " to "https://host.example",
            "https://host.example/v1/" to "https://host.example",
            "https://host.example/byparr/v1" to "https://host.example/byparr",
            "host:8191" to null,
            "ftp://host" to null,
            "" to null,
        ).forEach { (input, expected) -> ByparrClient.normalizeAddress(input) shouldBe expected }
    }

    private fun client(): OkHttpClient {
        val byparr = ByparrInterceptor(ByparrClient { address }, solver, { "Failed to bypass Cloudflare" }, { now })
        return OkHttpClient.Builder().addInterceptor(byparr).addInterceptor(solver).eventListener(WithoutByparr).build()
    }

    private fun OkHttpClient.get(path: String): Response =
        newCall(Request.Builder().url(siteUrl(path)).build()).execute()

    private fun siteUrl(path: String) = "http://127.0.0.1:${site.port}$path"

    private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content

    private fun solution(
        status: Int = 200,
        type: String = "text/html; charset=gbk",
        content: String = "<html>page é</html>",
    ) = buildJsonObject {
        put("status", "ok")
        put("message", "Success")
        putJsonObject("solution") {
            put("url", "https://site.example/final")
            put("status", status)
            put("contentType", type)
            put("response", content)
            putJsonObject("headers") {
                put("x-site", "yes")
                put("set-cookie", "a=b")
                put("content-encoding", "br")
            }
        }
    }.toString()

    private fun server(handler: (RecordedRequest) -> MockResponse) = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = handler(request)
        }
        start()
    }

    private fun reply(code: Int, body: String, vararg headers: String) = MockResponse(code, headersOf(*headers), body)
}
