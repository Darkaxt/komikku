package eu.kanade.tachiyomi.data.scores

import eu.kanade.tachiyomi.network.await
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit

/**
 * Plain HTTP client for the user's Manga Scores server.
 * Uses its own [OkHttpClient] with no cookies, no redirects, short timeouts, and sends
 * the API key only via the `X-Api-Key` header to the configured server origin.
 */
class ScoresClient private constructor(
    private val serverProvider: () -> ScoreServer?,
    private val clientFactory: () -> OkHttpClient = ::defaultClient,
) {
    constructor(
        preferences: ScoresPreferences,
        clientFactory: () -> OkHttpClient = ::defaultClient,
    ) : this(
        serverProvider = { preferences.server() },
        clientFactory = clientFactory,
    )

    constructor(
        addressProvider: () -> String,
        apiKeyProvider: () -> String,
        clientFactory: () -> OkHttpClient = ::defaultClient,
    ) : this(
        serverProvider = {
            val base = normalizeAddress(addressProvider())
            val key = apiKeyProvider().trim()
            if (base != null && key.isNotEmpty()) ScoreServer(base, key) else null
        },
        clientFactory = clientFactory,
    )

    private val client: OkHttpClient by lazy(clientFactory)

    val isConfigured: Boolean
        get() = serverProvider() != null

    // Address and key always come from one [ScoreServer], which callers that depend on which one it is pass themselves

    suspend fun match(
        items: List<MatchRequestItem>,
        server: ScoreServer? = serverProvider(),
    ): Map<String, ScoreEntry> {
        if (items.isEmpty()) return emptyMap()
        require(items.size <= MAX_BATCH_SIZE) { "Batch size exceeds $MAX_BATCH_SIZE" }
        val (base, key) = credentialsOf(server)
        val expectedRefs = items.mapTo(HashSet(items.size)) { it.ref }
        val payload = buildJsonObject {
            put(
                "items",
                buildJsonArray {
                    for (item in items) {
                        add(
                            buildJsonObject {
                                put("ref", item.ref)
                                item.title?.takeIf { it.isNotBlank() }?.let { put("title", it) }
                                item.author?.takeIf { it.isNotBlank() }?.let { put("author", it) }
                                item.ids?.takeIf { !it.isEmpty() }?.let { ids ->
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
                            },
                        )
                    }
                },
            )
        }
        val request = Request.Builder()
            .url("$base/match")
            .header(HEADER_API_KEY, key)
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val root = executeJson(request)
        val arr = root["items"] as? JsonArray ?: throw ScoresException(UNEXPECTED_ANSWER)
        if (arr.size != expectedRefs.size) throw ScoresException(UNEXPECTED_ANSWER)
        val result = LinkedHashMap<String, ScoreEntry>(arr.size)
        for (element in arr) {
            val obj = element as? JsonObject ?: throw ScoresException(UNEXPECTED_ANSWER)
            val ref = obj.string("ref") ?: throw ScoresException(UNEXPECTED_ANSWER)
            if (ref !in expectedRefs || result.containsKey(ref)) {
                throw ScoresException(UNEXPECTED_ANSWER)
            }
            result[ref] = parseMatchItem(obj)
        }
        if (result.size != expectedRefs.size) throw ScoresException(UNEXPECTED_ANSWER)
        return result
    }

    suspend fun refresh(mangabakaId: Long, server: ScoreServer? = serverProvider()): ScoreEntry? {
        val (base, key) = credentialsOf(server)
        val request = Request.Builder()
            .url("$base/mangabaka/manga/$mangabakaId/?refresh=true")
            .header(HEADER_API_KEY, key)
            .get()
            .build()
        val root = executeJsonOrNullOn404(request) ?: return null
        return parseDetailEntry(root)
    }

    suspend fun search(
        query: String,
        limit: Int = 20,
        server: ScoreServer? = serverProvider(),
    ): List<ScoreSearchResult> {
        val (base, key) = credentialsOf(server)
        val baseUrl = base.toHttpUrlOrNull() ?: throw ScoresException(NOT_CONFIGURED)
        val url = baseUrl.newBuilder()
            .addPathSegment("search")
            .addPathSegment("manga")
            .addQueryParameter("query", query)
            .addQueryParameter("limit", limit.toString())
            .build()
        val request = Request.Builder()
            .url(url)
            .header(HEADER_API_KEY, key)
            .get()
            .build()
        val root = executeJson(request)
        val arr = root["search"] as? JsonArray ?: throw ScoresException(UNEXPECTED_ANSWER)
        val seenIds = HashSet<Long>(arr.size)
        return arr.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val id = obj.long("id") ?: return@mapNotNull null
            if (!seenIds.add(id)) return@mapNotNull null
            val title = obj.string("title") ?: return@mapNotNull null
            ScoreSearchResult(
                id = id,
                title = title,
                year = obj.int("year"),
                type = obj.string("type"),
                score = obj.finiteDouble("score"),
                ratings = parseRatings(obj["ratings"], strict = false),
                cover = obj.string("cover"),
            )
        }
    }

    suspend fun isValid(): Boolean {
        val server = serverProvider() ?: throw ScoresException(NOT_CONFIGURED)
        return isValid(server.address, server.apiKey)
    }

    suspend fun isValid(
        address: String,
        apiKey: String,
    ): Boolean {
        val base = normalizeAddress(address) ?: throw ScoresException(NOT_CONFIGURED)
        val key = apiKey.trim()
        if (key.isEmpty()) throw ScoresException(NOT_CONFIGURED)
        val request = Request.Builder()
            .url("$base/-/isValid")
            .header(HEADER_API_KEY, key)
            .get()
            .build()
        val (code, body) = executeRaw(request)
        if (code == 401 || code == 403) return false
        checkHttpCode(code)
        val obj = parseJsonObject(body)
        return (obj["valid"] as? JsonPrimitive)?.booleanOrNull == true
    }

    /**
     * Fetches a rated cover from the configured server. Refuses any URL whose origin
     * (scheme, host, port) does not match the configured server address so the API key
     * is never sent elsewhere.
     */
    suspend fun fetchRatedCover(
        ratedUrl: String,
        etag: String? = null,
        server: ScoreServer? = serverProvider(),
    ): Response {
        val (base, key) = credentialsOf(server)
        val baseHttp = base.toHttpUrlOrNull() ?: throw ScoresException(NOT_CONFIGURED)
        val targetHttp = ratedUrl.toHttpUrlOrNull() ?: throw ScoresException("invalid cover url", wasSent = false)
        if (!isUnderBaseUrl(baseHttp, targetHttp, ratedUrl)) {
            throw ScoresException("refused non-server cover url", wasSent = false)
        }
        val cleanEtag = etag?.takeIf { it.isNotBlank() }
        val requestBuilder = Request.Builder()
            .url(targetHttp)
            .header(HEADER_API_KEY, key)
            .get()
        if (cleanEtag != null) {
            requestBuilder.header("If-None-Match", cleanEtag)
        }
        val response = try {
            client.newCall(requestBuilder.build()).await()
        } catch (e: IOException) {
            throw mapIoException(e)
        }
        if (cleanEtag != null && response.code == 304) {
            return response
        }
        if (!response.isSuccessful) {
            val code = response.code
            response.close()
            checkHttpCode(code)
        }
        return response
    }

    private fun credentialsOf(server: ScoreServer?): Pair<String, String> {
        val base = server?.let { normalizeAddress(it.address) }
        val key = server?.apiKey?.trim().orEmpty()
        if (base == null || key.isEmpty()) throw ScoresException(NOT_CONFIGURED, wasSent = false)
        if (!isHeaderSafe(key)) {
            throw ScoresException("invalid api key", httpCode = 403, isAuthError = true)
        }
        return base to key
    }

    private suspend fun executeJson(request: Request): JsonObject {
        val (code, body) = executeRaw(request)
        checkHttpCode(code)
        return parseJsonObject(body)
    }

    private suspend fun executeJsonOrNullOn404(request: Request): JsonObject? {
        val (code, body) = executeRaw(request)
        if (code == 404) return null
        checkHttpCode(code)
        return parseJsonObject(body)
    }

    private suspend fun executeRaw(request: Request): Pair<Int, String> {
        return try {
            client.newCall(request).await().use { response ->
                response.code to response.body.string()
            }
        } catch (e: IOException) {
            throw mapIoException(e)
        }
    }

    private fun mapIoException(e: IOException): ScoresException {
        val isTimeout = e is SocketTimeoutException || e.message == "timeout"
        return ScoresException(if (isTimeout) "request timed out" else "server not reachable")
    }

    private fun checkHttpCode(code: Int) {
        when (code) {
            in 200..299 -> Unit
            401, 403 -> throw ScoresException("invalid api key", httpCode = code, isAuthError = true)
            429 -> throw ScoresException("rate limited", httpCode = 429, isRateLimited = true)
            else -> throw ScoresException("HTTP $code", httpCode = code)
        }
    }

    private fun parseJsonObject(body: String): JsonObject {
        return runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull()
            ?: throw ScoresException(UNEXPECTED_ANSWER)
    }

    private fun parseMatchItem(obj: JsonObject): ScoreEntry {
        val status = when (obj.string("status")) {
            "matched" -> ScoreStatus.MATCHED
            "unrated" -> ScoreStatus.UNRATED
            "none" -> ScoreStatus.NONE
            else -> throw ScoresException(UNEXPECTED_ANSWER)
        }
        if (status == ScoreStatus.NONE) {
            return ScoreEntry(status = ScoreStatus.NONE)
        }
        val id = obj.long("id")?.takeIf { it > 0L } ?: throw ScoresException(UNEXPECTED_ANSWER)
        val ratings = parseRatings(obj["ratings"], strict = true)
        if (status == ScoreStatus.MATCHED && ratings.isEmpty()) throw ScoresException(UNEXPECTED_ANSWER)
        return ScoreEntry(
            status = status,
            id = id,
            title = obj.string("title"),
            year = obj.int("year"),
            type = obj.string("type"),
            score = obj.finiteDouble("score"),
            scoreAverage = obj.finiteDouble("score_average"),
            ratings = ratings,
            cover = obj.string("cover"),
            ids = parseIds(obj["ids"], id),
        )
    }

    private fun parseDetailEntry(obj: JsonObject): ScoreEntry {
        val id = obj.long("id")?.takeIf { it > 0L } ?: throw ScoresException(UNEXPECTED_ANSWER)
        val ratings = parseRatings(obj["ratings"], strict = true)
        val status = if (ratings.isNotEmpty()) ScoreStatus.MATCHED else ScoreStatus.UNRATED
        return ScoreEntry(
            status = status,
            id = id,
            title = obj.string("title"),
            year = obj.int("year"),
            type = obj.string("type"),
            score = obj.finiteDouble("score"),
            scoreAverage = obj.finiteDouble("score_average"),
            ratings = ratings,
            cover = obj.string("cover"),
            ids = parseIds(obj["ids"], id),
        )
    }

    private fun parseIds(element: JsonElement?, mangabakaId: Long): ScoreIds? {
        val obj = element as? JsonObject ?: return null
        return ScoreIds(
            mangabaka = mangabakaId,
            anilist = obj.long("anilist"),
            mal = obj.long("mal"),
            mangaupdates = obj.long("mangaupdates"),
            kitsu = obj.long("kitsu"),
        )
    }

    /** @param strict false where the ratings only accompany a result, which is still good without them */
    private fun parseRatings(
        element: JsonElement?,
        strict: Boolean,
    ): List<ScoreRating> {
        val arr = element as? JsonArray
            ?: if (strict) throw ScoresException(UNEXPECTED_ANSWER) else return emptyList()
        val ratings = arr.mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            val source = obj.string("source") ?: return@mapNotNull null
            val value = obj.finiteDouble("value") ?: return@mapNotNull null
            val score = obj.int("score") ?: return@mapNotNull null
            ScoreRating(
                source = source.lowercase(),
                value = value,
                score = score,
                url = obj.string("url"),
            )
        }
        if (strict && ratings.isEmpty() && arr.isNotEmpty()) throw ScoresException(UNEXPECTED_ANSWER)
        return ratings
    }

    private fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.int(key: String) = (get(key) as? JsonPrimitive)?.intOrNull
    private fun JsonObject.long(key: String) = (get(key) as? JsonPrimitive)?.longOrNull
    private fun JsonObject.finiteDouble(key: String) =
        (get(key) as? JsonPrimitive)?.doubleOrNull?.takeIf { it.isFinite() }

    companion object {
        const val HEADER_API_KEY = "X-Api-Key"
        const val MAX_BATCH_SIZE = 200

        private const val CONNECT_TIMEOUT_SECONDS = 5L
        private const val READ_TIMEOUT_SECONDS = 8L
        private const val CALL_TIMEOUT_SECONDS = 10L
        private const val NOT_CONFIGURED = "scores server not configured"
        private const val UNEXPECTED_ANSWER = "unexpected answer"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .cookieJar(CookieJar.NO_COOKIES)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

        fun normalizeAddress(input: String): String? {
            val address = input.trim().trimEnd('/')
            val url = address.toHttpUrlOrNull() ?: return null
            if (url.scheme != "http" && url.scheme != "https") return null
            return address.takeIf { url.query == null && url.fragment == null }
        }

        fun sameOrigin(a: HttpUrl, b: HttpUrl): Boolean =
            a.scheme.equals(b.scheme, ignoreCase = true) &&
                a.host.equals(b.host, ignoreCase = true) &&
                a.port == b.port

        fun isHeaderSafe(value: String): Boolean =
            value.isNotEmpty() && value.all { it == '\t' || it in '\u0020'..'\u007E' }

        fun isUnderBaseUrl(base: HttpUrl, target: HttpUrl, rawTarget: String): Boolean {
            if (!sameOrigin(base, target)) return false
            // Refuse percent-encoded slashes or dot segments in the raw path
            val rawPath = rawTarget.substringBefore('?').substringBefore('#').lowercase()
            if ("%2f" in rawPath || "%2e" in rawPath || "%5c" in rawPath || "\\\\" in rawPath) {
                return false
            }
            val baseSegments = base.pathSegments.filter { it.isNotEmpty() }
            val targetSegments = target.pathSegments
            if (targetSegments.size < baseSegments.size) return false
            for (i in baseSegments.indices) {
                if (targetSegments[i] != baseSegments[i]) return false
            }
            return true
        }
    }
}
