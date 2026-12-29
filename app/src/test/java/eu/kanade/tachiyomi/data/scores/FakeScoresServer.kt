package eu.kanade.tachiyomi.data.scores

import eu.kanade.tachiyomi.data.track.TrackerManager
import exh.metadata.metadata.MangaDexSearchMetadata
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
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
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.track.model.Track
import java.io.File
import java.net.SocketTimeoutException

/** What a request asks: the items of a `/match`, or the entry with [id]. */
internal class ScoresQuestion(request: Request) {
    val host: String = request.url.host
    val id: Long? = request.url.pathSegments.last { it.isNotEmpty() }.toLongOrNull()
    val items: List<JsonObject> = request.body?.let { body ->
        val text = Buffer().also(body::writeTo).readUtf8()
        Json.parseToJsonElement(text).jsonObject["items"]!!.jsonArray.map { it.jsonObject }
    }.orEmpty()

    override fun toString() = if (id != null) "GET $id" else "MATCH ${items.map(::nameOf)}"
}

/** "link:5", "tracker:222" or "title:Some title". */
internal fun nameOf(item: JsonObject): String {
    val ids = item["ids"]?.jsonObject
    ids?.get("mangabaka")?.let { return "link:${it.jsonPrimitive.content}" }
    ids?.get("anilist")?.let { return "tracker:${it.jsonPrimitive.content}" }
    return "title:${item["title"]?.jsonPrimitive?.contentOrNull}"
}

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
    val preferences = ScoresPreferences(InMemoryPreferenceStore()).apply { setServer(ADDRESS, "key") }
    val overrides = ScoreOverridesStore(preferences)
    val cache = ScoresDiskCache(File(folder, "scores.json"), clock = scheduler::currentTime)
    private val tracks = HashMap<Long, MutableStateFlow<List<Track>>>()
    val repository: ScoresRepository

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
            clock = scheduler::currentTime,
            dispatcher = dispatcher,
        )
        scheduler.runCurrent()
    }

    private fun tracksOf(mangaId: Long) = tracks.getOrPut(mangaId) { MutableStateFlow(emptyList()) }

    /** What the tracking sheet does. Null removes the tracker. */
    fun track(manga: Manga, anilistId: Long?) {
        tracksOf(manga.id).value = listOfNotNull(anilistId?.let { anilistTrack(manga.id, it) })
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

        private fun anilistTrack(mangaId: Long, remoteId: Long) = Track(
            id = 1L,
            mangaId = mangaId,
            trackerId = TrackerManager.ANILIST,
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
