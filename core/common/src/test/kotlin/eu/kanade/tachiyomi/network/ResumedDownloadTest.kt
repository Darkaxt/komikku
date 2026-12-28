package eu.kanade.tachiyomi.network

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ResumedDownloadTest {

    @TempDir
    lateinit var folder: File

    private val file by lazy { File(folder, "update.apk") }

    @Test
    fun `the rest of a file is added to it`() {
        file.writeText("abc")
        answer(206, "defgh", "bytes 3-7/8").continueFile(file, 3)
        file.readText() shouldBe "abcdefgh"
    }

    @Test
    fun `a whole file replaces what was there`() {
        file.writeText("abcdefghijk")
        answer(200, "12345678").continueFile(file, 11)
        file.readText() shouldBe "12345678"
    }

    @Test
    fun `another part than the requested one is not used`() {
        listOf("bytes 2-7/8", "bytes 3-4/*", "bytes 3-8/8", "bytes 3-2/8", "nonsense", null).forEach { range ->
            file.writeText("abc")
            shouldThrow<IOException> { answer(206, "cdefgh", range).continueFile(file, 3) }
            file.exists() shouldBe false
        }
    }

    @Test
    fun `a file that is too short stays to be continued and one that is too long is dropped`() {
        file.writeText("abc")
        shouldThrow<IOException> { answer(206, "de", "bytes 3-4/8").continueFile(file, 3) }
        file.readText() shouldBe "abcde"

        // Even when the length is the whole file's, the answer has more than it announced
        shouldThrow<IOException> { answer(206, "fgh", "bytes 5-6/8").continueFile(file, 5) }
        file.exists() shouldBe false
    }

    @Test
    fun `stopping a download ends its transfer before the next one starts`() = runBlocking<Unit> {
        MockWebServer().use { server ->
            // One byte a second, so the download is always waiting for the next one
            server.enqueue(MockResponse.Builder().body("x".repeat(600)).throttleBody(1, 1, TimeUnit.SECONDS).build())
            server.start()
            val started = CountDownLatch(1)
            var stopped = false
            val call = OkHttpClient().newCall(Request.Builder().url(server.url("/update.apk")).build())
            val download = launch(Dispatchers.IO) {
                call.useResponse { response ->
                    started.countDown()
                    try {
                        response.continueFile(file, 0)
                    } finally {
                        stopped = true
                    }
                }
            }

            started.await(10, TimeUnit.SECONDS) shouldBe true
            withTimeout(5_000) { download.cancelAndJoin() }
            stopped shouldBe true
            call.isCanceled() shouldBe true
        }
    }

    @Test
    fun `a broken connection is not taken for a stop`() {
        MockWebServer().use { server ->
            server.start()
            val url = server.url("/update.apk")
            server.close()
            val call = OkHttpClient().newCall(Request.Builder().url(url).build())
            shouldThrow<IOException> { runBlocking { call.useResponse { } } }
        }
    }

    private fun answer(code: Int, body: String, range: String? = null) = Response.Builder()
        .request(Request.Builder().url("https://example.com/update.apk").build())
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message("")
        .apply { if (range != null) header("Content-Range", range) }
        .body(body.toResponseBody())
        .build()
}
