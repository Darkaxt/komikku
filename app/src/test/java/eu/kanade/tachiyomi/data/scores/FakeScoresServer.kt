package eu.kanade.tachiyomi.data.scores

import eu.kanade.tachiyomi.data.track.TrackerManager
import exh.metadata.metadata.MangaDexSearchMetadata
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.track.model.Track
import java.io.File
import java.net.SocketTimeoutException

/** What a request asks: the items of a `/match`, or the entry with [id]. */
internal class ScoresQuestion(request: Request) {
    val host: String = request.url.host
    val key: String? = request.header(ScoresClient.HEADER_API_KEY)
    val id: Long? = request.url.pathSegments.last { it.isNotEmpty() }.toLongOrNull()
    val items: List<JsonObject> = request.body?.let { body ->
        val text = Buffer().also(body::writeTo).readUtf8()
        Json.parseToJsonElement(text).jsonObject["items"]!!.jsonArray.map { it.jsonObject }
    }.orEmpty()

    override fun toString() = if (id != null) "GET $id" else "MATCH ${items.map(::nameOf)}"
}

/** "link:5", "tracker:222" for AniList, "mal:333", "tracker:222+mal:333" or "title:Some title". */
internal fun nameOf(item: JsonObject): String {
    val ids = item["ids"]?.jsonObject
    ids?.get("mangabaka")?.let { return "link:${it.jsonPrimitive.content}" }
    fun id(name: String) = ids?.get(name)?.jsonPrimitive?.content?.toLong()
    return trackedAs(id("anilist"), id("mal")) ?: "title:${item["title"]?.jsonPrimitive?.contentOrNull}"
}

internal fun trackedAs(anilistId: Long?, malId: Long?): String? =
    listOfNotNull(anilistId?.let { "tracker:$it" }, malId?.let { "mal:$it" }).joinToString("+").ifEmpty { null }

/** @param before what the answer waits for, in virtual time */
internal class ScoresReply(
    val body: String,
    val code: Int = 200,
    val timesOut: Boolean = false,
    val before: suspend () -> Unit = {},
) {
    companion object {
        fun entry(id: Long, title: String, score: Int = 80, ratings: String = rating(score)) =
            """"id":$id,"title":"$title","ratings":$ratings"""

        fun rating(score: Int) = """[{"source":"anilist","value":$score.0,"score":$score}]"""

        fun detail(entry: String) = ScoresReply("{$entry}")

        /** The same answer for every item. Null when there is no match. */
        fun match(question: ScoresQuestion, entryOf: (JsonObject) -> String?) = ScoresReply(
            question.items.joinToString(",", """{"items":[""", "]}") { item ->
                val ref = item["ref"]!!.jsonPrimitive.content
                val status = entryOf(item)?.let { """"matched",$it""" } ?: "\"none\""
                """{"ref":"$ref","status":$status}"""
            },
        )

        val timeout = ScoresReply("", timesOut = true)
        fun error(code: Int) = ScoresReply("{}", code = code)
    }
}

/** Answers in virtual time, without sockets or threads. [answer] runs when a request is sent. */
internal class FakeScoresServer {
    lateinit var scope: CoroutineScope
    lateinit var answer: (ScoresQuestion) -> ScoresReply
    val questions = mutableListOf<ScoresQuestion>()

    val client: OkHttpClient = object : OkHttpClient() {
        override fun newCall(request: Request): Call = VirtualCall(super.newCall(request))
    }

    private inner class VirtualCall(private val call: Call) : Call by call {
        private var job: Job? = null
        private var isStopped = false

        override fun enqueue(responseCallback: Callback) {
            val question = ScoresQuestion(request())
            questions += question
            val reply = answer(question)
            job = scope.launch {
                reply.before()
                if (reply.timesOut) {
                    delay(TIMEOUT_MILLIS)
                    responseCallback.onFailure(this@VirtualCall, SocketTimeoutException("timeout"))
                    return@launch
                }
                responseCallback.onResponse(
                    this@VirtualCall,
                    Response.Builder()
                        .request(request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(reply.code)
                        .message("")
                        .body(reply.body.toResponseBody())
                        .build(),
                )
            }
        }

        override fun cancel() {
            isStopped = true
            job?.cancel()
        }

        override fun isCanceled(): Boolean = isStopped
    }

    companion object {
        const val TIMEOUT_MILLIS = 8_000L
    }
}

/**
 * Runs [beforeRead] before anybody looks at a setting. Address, key and confirmation are read as one. As in the app,
 * observers hear of every write, also of one that changes nothing, and read the value when they get to it.
 */
internal class WatchedPreferenceStore : PreferenceStore {
    private val store = InMemoryPreferenceStore()
    var beforeRead: () -> Unit = {}

    private inner class Watched<T>(private val preference: Preference<T>) : Preference<T> by preference {
        override fun get(): T {
            if (key() !in READ_WITH_THE_ADDRESS) beforeRead()
            return preference.get()
        }

        private val writes = MutableSharedFlow<Unit>(0, 1, BufferOverflow.DROP_OLDEST)

        override fun set(value: T) {
            preference.set(value)
            writes.tryEmit(Unit)
        }

        override fun changes(): Flow<T> = writes.onStart { emit(Unit) }.map { preference.get() }.conflate()
    }

    override fun getString(key: String, defaultValue: String): Preference<String> =
        Watched(store.getString(key, defaultValue))

    override fun getLong(key: String, defaultValue: Long) = store.getLong(key, defaultValue)
    override fun getInt(key: String, defaultValue: Int) = store.getInt(key, defaultValue)
    override fun getFloat(key: String, defaultValue: Float) = store.getFloat(key, defaultValue)

    override fun getBoolean(key: String, defaultValue: Boolean): Preference<Boolean> =
        Watched(store.getBoolean(key, defaultValue))

    override fun getStringSet(key: String, defaultValue: Set<String>) = store.getStringSet(key, defaultValue)

    override fun <T> getObjectFromString(
        key: String,
        defaultValue: T,
        serializer: (T) -> String,
        deserializer: (String) -> T,
    ): Preference<T> = store.getObjectFromString(key, defaultValue, serializer, deserializer)

    override fun <T> getObjectFromInt(
        key: String,
        defaultValue: T,
        serializer: (T) -> Int,
        deserializer: (Int) -> T,
    ): Preference<T> = store.getObjectFromInt(key, defaultValue, serializer, deserializer)

    override fun getAll(): Map<String, *> = store.getAll()

    private companion object {
        val READ_WITH_THE_ADDRESS =
            listOf("scores_api_key", "scores_confirmed_server").map { Preference.privateKey(it) }
    }
}

/** A real repository with its own preferences and cache, on a virtual clock. */
@OptIn(ExperimentalCoroutinesApi::class)
internal class ScoresTestBed(
    val scheduler: TestCoroutineScheduler,
    folder: File,
    val server: FakeScoresServer = FakeScoresServer(),
    private val sourceIds: () -> Long? = { null },
) {
    val dispatcher: CoroutineDispatcher = StandardTestDispatcher(scheduler)
    val scope = CoroutineScope(dispatcher + SupervisorJob())
    private val settings = WatchedPreferenceStore()
    val preferences = ScoresPreferences(settings).apply { setServer(ADDRESS, "key") }
    val overrides = ScoreOverridesStore(preferences)
    val file = File(folder, "scores.json")
    val cache = ScoresDiskCache(file, clock = scheduler::currentTime)
    private val tracks = HashMap<Long, MutableStateFlow<List<Track>>>()
    val repository: ScoresRepository

    /** How often others were told to forget what they keep. */
    var timesInactive = 0
        private set

    init {
        server.scope = scope
        repository = ScoresRepository(
            preferences = preferences,
            client = ScoresClient(preferences, clientFactory = { server.client }),
            diskCache = cache,
            queryResolver = ScoreQueryResolver(
                overrides = overrides,
                getTracks = { tracksOf(it).value },
                getMangaDexMetadata = {
                    sourceIds()?.let { id -> MangaDexSearchMetadata().apply { anilistId = "$id" } }
                },
                trackChanges = { tracksOf(it) },
            ),
            overrides = overrides,
            onInactive = { timesInactive++ },
            clock = scheduler::currentTime,
            dispatcher = dispatcher,
        )
        scheduler.runCurrent()
    }

    private fun tracksOf(mangaId: Long) = tracks.getOrPut(mangaId) { MutableStateFlow(emptyList()) }

    /** What the tracking sheet does. Null removes the tracker. */
    fun track(manga: Manga, anilistId: Long?, malId: Long? = null) {
        tracksOf(manga.id).value = listOfNotNull(
            anilistId?.let { trackOf(manga.id, TrackerManager.ANILIST, it) },
            malId?.let { trackOf(manga.id, ScoreQueryResolver.TRACKER_MAL, it) },
        )
    }

    /** Does [action] once, in the middle of whoever looks at a setting after [reads] others have. */
    fun afterReads(reads: Int, action: () -> Unit) {
        var left = reads
        settings.beforeRead = { if (left-- == 0) action() }
    }

    fun ignoreReads() {
        settings.beforeRead = {}
    }

    /** For a look from outside, which is not to count as one of the reads. */
    fun <T> uncounted(look: () -> T): T {
        val beforeRead = settings.beforeRead
        settings.beforeRead = {}
        return look().also { settings.beforeRead = beforeRead }
    }

    /** Collects like a screen does, until its job ends. */
    inner class Screen(flow: Flow<ScoreEntry?>) {
        var shown: ScoreEntry? = null
            private set
        val history = mutableListOf<ScoreEntry?>()
        private val job = scope.launch {
            flow.collect {
                shown = it
                history += it
            }
        }

        fun close() = job.cancel()
    }

    fun open(manga: Manga) = Screen(repository.observe(manga))
    fun open(query: ScoreQuery) = Screen(repository.observe(query))

    fun advance(millis: Long) {
        scheduler.advanceTimeBy(millis)
        scheduler.runCurrent()
    }

    companion object {
        const val ADDRESS = "https://a.example.org"

        fun manga(id: Long, author: String? = null): Manga =
            Manga.create().copy(id = id, source = 1L, url = "/title/$id", ogTitle = "Title $id", ogAuthor = author)

        fun keyOf(manga: Manga) = ScoreKey(manga.source, manga.url)

        private fun trackOf(mangaId: Long, trackerId: Long, remoteId: Long) = Track(
            id = 1L,
            mangaId = mangaId,
            trackerId = trackerId,
            remoteId = remoteId,
            libraryId = null,
            title = "",
            lastChapterRead = 0.0,
            totalChapters = 0L,
            status = 0L,
            score = 0.0,
            remoteUrl = "",
            startDate = 0L,
            finishDate = 0L,
            private = false,
        )
    }
}
