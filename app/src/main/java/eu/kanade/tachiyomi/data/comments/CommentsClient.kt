package eu.kanade.tachiyomi.data.comments

import eu.kanade.tachiyomi.data.scores.ScoreServer
import eu.kanade.tachiyomi.data.scores.ScoresPreferences
import eu.kanade.tachiyomi.network.await
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import okhttp3.CookieJar
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit

/**
 * HTTP client for the K7 comments endpoints on the user's Manga Scores server.
 * Uses an 8-second timeout, no cookies, no redirects, and sends the API key via `X-Api-Key`.
 */
class CommentsClient private constructor(
    private val serverProvider: () -> ScoreServer?,
    private val clientFactory: () -> OkHttpClient = ::defaultClient,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    constructor(
        scoresPreferences: ScoresPreferences,
        clientFactory: () -> OkHttpClient = ::defaultClient,
        clock: () -> Long = System::currentTimeMillis,
    ) : this(
        serverProvider = { scoresPreferences.server() },
        clientFactory = clientFactory,
        clock = clock,
    )

    private val client: OkHttpClient by lazy(clientFactory)

    suspend fun getSites(server: ScoreServer? = serverProvider()): List<CommentSiteInfo> {
        val (base, key) = credentialsOf(server)
        val request = Request.Builder()
            .url("$base/comments/sites")
            .header(HEADER_API_KEY, key)
            .get()
            .build()
        val root = executeJson(request, treat404AsUnsupported = true)
        return CommentsDecoder.decodeSites(root)
    }

    suspend fun getLanguages(server: ScoreServer? = serverProvider()): TranslationLanguages {
        val (base, key) = credentialsOf(server)
        val request = Request.Builder()
            .url("$base/comments/languages")
            .header(HEADER_API_KEY, key)
            .get()
            .build()
        val root = executeJson(request, treat404AsUnsupported = true)
        return CommentsDecoder.decodeLanguages(root)
    }

    suspend fun fetchComments(
        req: CommentsRequest,
        server: ScoreServer? = serverProvider(),
    ): CommentsFetchResult {
        val (base, key) = credentialsOf(server)
        val body = buildJsonObject {
            put("mode", req.mode.id)
            req.id?.let { put("id", it) }
            put("title", req.title)
            req.author?.takeIf { it.isNotBlank() }?.let { put("author", it) }
            req.ids?.takeIf { !it.isEmpty() }?.let { ids ->
                put(
                    "ids",
                    buildJsonObject {
                        ids.mangabaka?.let { put("mangabaka", it) }
                        ids.anilist?.let { put("anilist", it) }
                        ids.mal?.let { put("mal", it) }
                        ids.mangaupdates?.let { put("mangaupdates", it) }
                        ids.kitsu?.let { put("kitsu", it) }
                    },
                )
            }
            req.source?.let { src ->
                put(
                    "source",
                    buildJsonObject {
                        put("site", src.site)
                        put("series", src.series)
                        if (src.edition.isNotEmpty()) put("edition", src.edition)
                        src.chapter?.let { put("chapter", it) }
                    },
                )
            }
            put("scope", req.scope)
            req.chapter?.let { ch ->
                put(
                    "chapter",
                    buildJsonObject {
                        put("name", ch.name)
                        ch.number?.let { put("number", it) }
                        if (ch.picked.isNotEmpty()) {
                            put(
                                "picked",
                                buildJsonArray {
                                    for (p in ch.picked) {
                                        add(
                                            buildJsonObject {
                                                put("site", p.site)
                                                put("series", p.series)
                                                put("edition", p.edition)
                                                put("episode", p.episode)
                                                p.number?.let { put("number", it) }
                                                put("exact", p.exact)
                                                put("unbroken", p.unbroken)
                                            },
                                        )
                                    }
                                },
                            )
                        }
                    },
                )
            }
            put("off", buildJsonArray { req.off.forEach { add(JsonPrimitive(it)) } })
            put("order", buildJsonArray { req.order.forEach { add(JsonPrimitive(it)) } })
            put("target", req.target)
        }
        val request = Request.Builder()
            .url("$base/comments")
            .header(HEADER_API_KEY, key)
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val root = executeJson(request, treat404AsUnsupported = true)
        return CommentsDecoder.decodeComments(root, clock())
    }

    suspend fun fetchPage(
        ref: String,
        order: CommentOrder,
        cursor: String? = null,
        parent: String? = null,
        server: ScoreServer? = serverProvider(),
    ): CommentPage {
        val (base, key) = credentialsOf(server)
        val body = buildJsonObject {
            put("ref", ref)
            put("order", order.id)
            if (cursor != null) put("cursor", cursor)
            if (parent != null) put("parent", parent)
        }
        val request = Request.Builder()
            .url("$base/comments/page")
            .header(HEADER_API_KEY, key)
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        return try {
            val root = executeJson(request, treat404AsUnsupported = false)
            CommentsDecoder.decodePage(root)
        } catch (e: CommentsException) {
            if (e.httpCode == 409) {
                CommentPage.StartAgain
            } else {
                throw e
            }
        }
    }

    suspend fun fetchEpisodes(
        from: PickFrom,
        near: Double? = null,
        start: Int? = null,
        release: String? = null,
        server: ScoreServer? = serverProvider(),
    ): EpisodeWindow {
        val (base, key) = credentialsOf(server)
        val body = buildJsonObject {
            put("site", from.site)
            put("series", from.series)
            put("edition", from.edition)
            near?.let { put("near", it) }
            start?.let { put("start", it) }
            release?.takeIf { it.isNotEmpty() }?.let { put("release", it) }
        }
        val request = Request.Builder()
            .url("$base/comments/episodes")
            .header(HEADER_API_KEY, key)
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val root = executeJson(request, treat404AsUnsupported = false)
        return CommentsDecoder.decodeEpisodes(root)
    }

    suspend fun translate(
        ref: String,
        items: List<TranslateRequestItem>,
        target: String,
        source: String? = null,
        server: ScoreServer? = serverProvider(),
    ): List<TranslateResultItem> {
        if (items.isEmpty()) return emptyList()
        val (base, key) = credentialsOf(server)
        val body = buildJsonObject {
            put("ref", ref)
            put(
                "items",
                buildJsonArray {
                    for (item in items) {
                        add(
                            buildJsonObject {
                                put("id", item.id)
                                put("rev", item.rev)
                                if (item.reveal.isNotEmpty()) {
                                    put(
                                        "reveal",
                                        buildJsonArray { item.reveal.forEach { add(JsonPrimitive(it)) } },
                                    )
                                }
                            },
                        )
                    }
                },
            )
            put("target", target)
            source?.takeIf { it.isNotBlank() }?.let { put("source", it) }
        }
        val request = Request.Builder()
            .url("$base/comments/translate")
            .header(HEADER_API_KEY, key)
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val root = executeJson(request, treat404AsUnsupported = false)
        return CommentsDecoder.decodeTranslate(root)
    }

    private fun credentialsOf(server: ScoreServer?): ScoreServer =
        server ?: throw CommentsException("Server not configured", wasSent = false)

    private suspend fun executeJson(
        request: Request,
        treat404AsUnsupported: Boolean,
    ): JsonElement {
        val response: Response = try {
            client.newCall(request).await()
        } catch (e: SocketTimeoutException) {
            throw CommentsException("Request timed out", cause = e)
        } catch (e: IOException) {
            throw CommentsException("Connection failed", cause = e)
        }
        return response.use { res ->
            val raw = readBodyBounded(res)
            val code = res.code
            if (code == 404 && treat404AsUnsupported) {
                throw CommentsNotSupportedException()
            }
            if (!res.isSuccessful) {
                val retryAfter = parseRetryAfter(raw)
                throw CommentsException(
                    message = "HTTP $code",
                    httpCode = code,
                    retryAfter = retryAfter,
                )
            }
            try {
                json.parseToJsonElement(raw)
            } catch (e: Exception) {
                throw CommentsException("Invalid JSON response", httpCode = code, cause = e)
            }
        }
    }

    private fun readBodyBounded(response: Response): String {
        val body = response.body ?: return ""
        val source = body.source()
        source.request(MAX_BODY_BYTES + 1)
        val buffer = source.buffer
        if (buffer.size > MAX_BODY_BYTES) {
            throw CommentsException("Response too large", httpCode = response.code)
        }
        return buffer.readUtf8()
    }

    private fun parseRetryAfter(raw: String): Int? = runCatching {
        val obj = json.parseToJsonElement(raw) as? JsonObject ?: return null
        (obj["retry_after"] as? JsonPrimitive)?.intOrNull
    }.getOrNull()

    companion object {
        const val HEADER_API_KEY = "X-Api-Key"
        const val TIMEOUT_SECONDS = 8L
        private const val MAX_BODY_BYTES = 2L * 1024L * 1024L
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val json = Json { ignoreUnknownKeys = true }

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .cookieJar(CookieJar.NO_COOKIES)
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .writeTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .callTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    }
}
