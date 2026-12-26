package eu.kanade.tachiyomi.network

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.ByteString.Companion.encodeUtf8
import org.jsoup.Jsoup
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Fetches pages through a self-hosted Byparr service (https://github.com/Darkaxt/Byparr), which opens them in a real
 * browser. Its answers are the page itself: the clearance it gets is only valid for its own address.
 *
 * The API is FlareSolverr's; Suwayomi-Server's CloudflareInterceptor served as the example.
 */
class ByparrClient(
    private val addressProvider: () -> String,
) {

    // Not the app's client: no cookies, cache or Cloudflare handling, and Byparr's name is resolved by the system
    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            // What a source requests goes to the configured address and nowhere else
            .followRedirects(false)
            .build()
    }

    val isConfigured: Boolean
        get() = normalizeAddress(addressProvider()) != null

    /**
     * Whether [request] may go to Byparr: it returns text, so no images, takes a body only as text, and gets nothing
     * that carries a login. Only looks at the request, without reading its body.
     */
    fun supports(request: Request): Boolean {
        if (request.header("Authorization") != null || request.isForImage()) return false
        return when (request.method) {
            "GET" -> true
            "POST" -> request.body?.let { !it.isOneShot() && !it.isDuplex() && it.contentLength() in 0..MAX_BODY_BYTES }
                ?: false
            else -> false
        }
    }

    /**
     * Returns the site's answer to [request], or throws a [ByparrException].
     */
    fun fetch(request: Request, isCanceled: () -> Boolean): Response {
        if (!supports(request)) throw ByparrException(UNSUPPORTED)

        val postData = request.body?.asText()
        val sentAt = System.currentTimeMillis()
        val payload = buildJsonObject {
            put("cmd", "request.${request.method.lowercase()}")
            put("url", request.url.toString())
            put("maxTimeout", PAGE_TIMEOUT_SECONDS * 1000)
            put("headers", request.forwardedHeaders())
            if (postData != null) {
                put("postData", postData)
                // Passes the challenge with a GET, so that the POST itself is only ever sent once
                put("preflightUrl", request.url.toString())
            }
        }
        val call = client.newCall(
            Request.Builder()
                .url("${address()}/v1")
                .post(payload.toString().toRequestBody(jsonMime))
                .build(),
        )
        return answerOf { call.await(isCanceled) }.toResponse(request, sentAt)
    }

    /**
     * Whether both would send the site the same, headers aside. The body has to be one that [supports] accepts.
     */
    fun isSameOperation(request: Request, other: Request): Boolean {
        if (request.method != other.method || request.url != other.url) return false
        return request.body === other.body ||
            (supports(request) && supports(other) && request.body?.asText() == other.body?.asText())
    }

    /**
     * Throws a [ByparrException] when there's no working Byparr at the address. Doesn't make it open a page.
     */
    fun checkReady() {
        val quickClient = client.newBuilder().callTimeout(READY_TIMEOUT_SECONDS, TimeUnit.SECONDS).build()
        val call = quickClient.newCall(Request.Builder().url("${address()}/ready").build())
        // Not enqueued, because it would wait there for the pages being fetched
        val answer = answerOf { call.execute().use { it.code to it.body.string() } }
        if (answer.string("status") != "ok" || answer["browser"] !is JsonObject) {
            throw ByparrException(UNEXPECTED_ANSWER)
        }
    }

    private fun address() = normalizeAddress(addressProvider()) ?: throw ByparrException("no valid address set")

    /**
     * Whatever the service or a proxy before it says on failure may contain its address, so it isn't passed on.
     */
    private fun answerOf(call: () -> Pair<Int, String>): JsonObject {
        val (code, body) = try {
            call()
        } catch (e: CanceledException) {
            throw e
        } catch (e: IOException) {
            val isTimeout = e is SocketTimeoutException || e.message == "timeout"
            throw ByparrException(if (isTimeout) "no answer in time" else "service not reachable")
        }
        when (code) {
            in 200..299 -> Unit
            408 -> throw ByparrException("the challenge was not passed in time")
            409 -> throw ByparrException("the form was challenged again")
            502 -> throw ByparrException("the site could not be reached")
            503 -> throw ByparrException("too many requests are waiting")
            else -> throw ByparrException("HTTP $code")
        }
        return runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull()
            ?: throw ByparrException(UNEXPECTED_ANSWER)
    }

    private fun Call.await(isCanceled: () -> Boolean): Pair<Int, String> {
        val result = CompletableFuture<Pair<Int, String>>()
        enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    result.completeExceptionally(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        result.complete(response.use { it.code to it.body.string() })
                    } catch (e: IOException) {
                        result.completeExceptionally(e)
                    }
                }
            },
        )
        try {
            while (true) {
                if (isCanceled()) throw CanceledException()
                try {
                    return result.get(CANCEL_CHECK_MILLIS, TimeUnit.MILLISECONDS)
                } catch (_: TimeoutException) {
                    // Still waiting
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw CanceledException()
        } catch (e: ExecutionException) {
            throw e.cause as? IOException ?: e
        } finally {
            cancel()
        }
    }

    private class CanceledException : IOException("Canceled")

    private fun JsonObject.toResponse(request: Request, sentAt: Long): Response {
        val solution = get("solution") as? JsonObject
        val status = (solution?.get("status") as? JsonPrimitive)?.intOrNull
        val content = solution?.string("response")
        if (string("status") != "ok" || status == null || content == null) {
            throw ByparrException(UNEXPECTED_ANSWER)
        }

        val siteHeaders = solution["headers"] as? JsonObject
        val headers = Headers.Builder().apply {
            siteHeaders?.forEach { (name, value) ->
                if (name.lowercase() !in DROPPED_RESPONSE_HEADERS && value is JsonPrimitive) {
                    addUnsafeNonAscii(name, value.content.replace('\n', ' '))
                }
            }
        }

        // The content arrives as text whatever charset the site used
        val siteType = (solution.string("contentType") ?: siteHeaders?.string("content-type"))
            ?.toMediaTypeOrNull()
            ?.let { "${it.type}/${it.subtype}" }
            ?: "text/html"
        val json = if (siteType == "text/html") content.jsonInHtml() else null
        val contentType = if (json != null) "application/json" else siteType
        if (contentType.startsWith("image/")) throw ByparrException(UNSUPPORTED)
        val mediaType = "$contentType; charset=utf-8"
        headers["Content-Type"] = mediaType

        val finalUrl = solution.string("url")?.toHttpUrlOrNull() ?: request.url
        return Response.Builder()
            .request(request.newBuilder().url(finalUrl).build())
            .protocol(Protocol.HTTP_1_1)
            .code(status)
            .message("")
            .headers(headers.build())
            .body((json ?: content).toResponseBody(mediaType.toMediaTypeOrNull()))
            .sentRequestAtMillis(sentAt)
            .receivedResponseAtMillis(System.currentTimeMillis())
            .build()
    }

    private fun Request.forwardedHeaders() = buildJsonObject {
        headers.names()
            .filterNot { name ->
                name.lowercase().let { it in BROWSER_HEADERS || it.startsWith("sec-") || it.startsWith("proxy-") }
            }
            .forEach { put(it, headers.values(it).joinToString(", ")) }
        // OkHttp only adds the body's own type to the headers when it connects
        body?.contentType()?.let { put("Content-Type", it.toString()) }
    }

    /**
     * JSON that the site declared as HTML, which the browser then wrapped in a page. Null for a real page.
     */
    private fun String.jsonInHtml(): String? {
        val start = EMPTY_PAGE_START.find(this) ?: return null
        if (!startsWith("{", start.range.last + 1) && !startsWith("[", start.range.last + 1)) return null
        val body = Jsoup.parse(this).body()
        if (body.childrenSize() > 0) return null
        return body.wholeText().takeIf { text -> runCatching { Json.parseToJsonElement(text) }.isSuccess }
    }

    private fun Request.isForImage(): Boolean {
        if (tag(ImageRequest::class) != null) return true
        val extension = url.pathSegments.last().substringAfterLast('.', "").lowercase()
        return header("Accept").orEmpty().startsWith("image/") || extension in IMAGE_EXTENSIONS
    }

    private fun RequestBody.asText(): String {
        val bytes = Buffer().also { writeTo(it) }.readByteString()
        return bytes.utf8().takeIf { it.encodeUtf8() == bytes } ?: throw ByparrException(UNSUPPORTED)
    }

    private fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull

    companion object {
        private const val CONNECT_TIMEOUT_SECONDS = 10L
        private const val PAGE_TIMEOUT_SECONDS = 60L

        // Byparr opens one page at a time, so a request may first wait for others
        private const val CALL_TIMEOUT_SECONDS = 115L
        private const val READY_TIMEOUT_SECONDS = 15L
        private const val CANCEL_CHECK_MILLIS = 200L
        private const val MAX_BODY_BYTES = 1024L * 1024
        private const val UNEXPECTED_ANSWER = "unexpected answer"
        internal const val UNSUPPORTED = "this kind of request is not supported"

        private val EMPTY_PAGE_START = Regex("""^\s*<html[^>]*><head></head><body>\s*""")

        private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "gif", "avif", "jxl", "heif", "heic")

        // Byparr refuses the ones its browser sets itself. The others ask for an answer it can't give.
        private val BROWSER_HEADERS = setOf(
            "accept-encoding", "cache-control", "connection", "content-length", "content-type", "cookie", "host",
            "if-modified-since", "if-none-match", "pragma", "range", "transfer-encoding", "user-agent",
        )

        // The content is already decoded, and Byparr's session is of no use to the app
        private val DROPPED_RESPONSE_HEADERS = setOf(
            "content-encoding",
            "content-length",
            "content-type",
            "set-cookie",
            "transfer-encoding",
        )

        /**
         * The service's base address without a trailing slash or `/v1`, or null when [input] isn't an http(s) address.
         */
        fun normalizeAddress(input: String): String? {
            val address = input.trim().trimEnd('/').removeSuffix("/v1").trimEnd('/')
            val url = address.toHttpUrlOrNull() ?: return null
            return address.takeIf { url.query == null && url.fragment == null }
        }
    }
}

/**
 * Tag of a request that is known to be for an image.
 */
object ImageRequest

fun Request.asImageRequest(): Request = newBuilder().tag(ImageRequest::class, ImageRequest).build()

class ByparrException(message: String) : IOException(message)
