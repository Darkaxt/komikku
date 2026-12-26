package eu.kanade.tachiyomi.network.interceptor

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import eu.kanade.tachiyomi.network.ByparrClient
import eu.kanade.tachiyomi.network.asImageRequest
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.FormBody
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
import java.net.InetAddress
import java.net.InetSocketAddress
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
    private var byparrAnswer: (HttpExchange) -> Unit = { it.answer(200, solution()) }

    private var sitePosts = 0
    private val site = server { exchange ->
        if (exchange.requestURI.path == "/submit") {
            sitePosts++
            exchange.responseHeaders["Location"] = "/done"
            exchange.answer(302, "")
            return@server
        }
        if (challenged) {
            exchange.responseHeaders["cf-mitigated"] = "challenge"
            exchange.responseHeaders["Server"] = "cloudflare"
            exchange.answer(403, "challenge")
        } else {
            exchange.answer(200, "direct")
        }
    }
    private val service = server { exchange ->
        val body = exchange.requestBody.readBytes().decodeToString()
        if (body.isNotEmpty()) asked += Json.parseToJsonElement(body).jsonObject
        byparrAnswer(exchange)
    }
    private var address = "http://127.0.0.1:${service.address.port}"

    // Fails like CloudflareInterceptor does when its WebView can't pass the challenge
    private val solver = Interceptor { chain ->
        val response = chain.proceed(chain.request())
        if (!response.isCloudflareChallenge()) return@Interceptor response
        if (chain.request().tag(SkipChallengeSolver::class) != null) return@Interceptor response
        solverRuns++
        response.close()
        val failure = CloudflareBypassException(afterRedirect = response.priorResponse != null)
        throw IOException("Failed to bypass Cloudflare", failure)
    }

    @AfterEach
    fun tearDown() {
        site.stop(0)
        service.stop(0)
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
        sent.text("postData") shouldBe "action=chapters&id=7%20%C3%A9"
        sent.text("replayPostOnChallenge") shouldBe "true"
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
        // The second time the solver is skipped and the challenge itself comes back
        client.get("/").close()
        listOf("a", "b").forEach {
            val request = Request.Builder().url(siteUrl("/submit")).post(FormBody.Builder().add("x", it).build())
            client.newCall(request.build()).execute().use { response -> response.code shouldBe 403 }
        }
        now += TimeUnit.MINUTES.toNanos(31)
        shouldThrow<IOException> {
            val form = FormBody.Builder().add("x", "c").build()
            client.newCall(Request.Builder().url(siteUrl("/submit")).post(form).build()).execute()
        }
        sitePosts shouldBe 3
        asked.size shouldBe 1
    }

    @Test
    fun `JSON that the browser wrapped in a page is unwrapped`() {
        val wrapped = """<html><head></head><body>{"title":"A &amp; B","n":[1]}</body></html>"""
        byparrAnswer = { it.answer(200, solution(content = wrapped)) }
        client().get("/ajax").body.string() shouldBe """{"title":"A & B","n":[1]}"""

        val page = "<html><head></head><body>[note] <b>a page</b></body></html>"
        byparrAnswer = { it.answer(200, solution(content = page)) }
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
        byparrAnswer = { it.answer(200, solution(status = 404, type = "application/json", content = """{"a":1}""")) }
        val response = client().get("/api")
        response.code shouldBe 404
        response.body.contentType().toString() shouldBe "application/json; charset=utf-8"
        response.body.string() shouldBe """{"a":1}"""
    }

    @Test
    fun `the error names Byparr's reason but not its address`() {
        byparrAnswer = { it.answer(408, """{"detail":"Timed out while solving"}""") }
        val client = client()
        shouldThrow<IOException> { client.get("/") }.message shouldBe
            "Failed to bypass Cloudflare (Byparr: Timed out while solving)"

        service.stop(0)
        val error = shouldThrow<IOException> { client.get("/") }
        error.message shouldContain "service not reachable"
        error.stackTraceToString() shouldNotContain service.address.port.toString()
    }

    @Test
    fun `canceling the request stops waiting for Byparr`() {
        val reached = CountDownLatch(1)
        val release = CountDownLatch(1)
        byparrAnswer = {
            reached.countDown()
            release.await(20, TimeUnit.SECONDS)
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
        return OkHttpClient.Builder().addInterceptor(byparr).addInterceptor(solver).build()
    }

    private fun OkHttpClient.get(path: String): Response =
        newCall(Request.Builder().url(siteUrl(path)).build()).execute()

    private fun siteUrl(path: String) = "http://127.0.0.1:${site.address.port}$path"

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

    private fun server(handler: (HttpExchange) -> Unit): HttpServer {
        return HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            executor = this@ByparrInterceptorTest.executor
            createContext("/") { exchange -> exchange.use(handler) }
            start()
        }
    }

    private fun HttpExchange.answer(code: Int, body: String) {
        val bytes = body.toByteArray()
        sendResponseHeaders(code, bytes.size.toLong())
        responseBody.write(bytes)
    }
}
