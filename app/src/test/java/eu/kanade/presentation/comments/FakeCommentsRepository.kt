package eu.kanade.presentation.comments

import eu.kanade.tachiyomi.data.comments.Comment
import eu.kanade.tachiyomi.data.comments.CommentBlock
import eu.kanade.tachiyomi.data.comments.CommentGroup
import eu.kanade.tachiyomi.data.comments.CommentOrder
import eu.kanade.tachiyomi.data.comments.CommentPage
import eu.kanade.tachiyomi.data.comments.CommentSite
import eu.kanade.tachiyomi.data.comments.CommentSiteState
import eu.kanade.tachiyomi.data.comments.CommentSpan
import eu.kanade.tachiyomi.data.comments.CommentsPlace
import eu.kanade.tachiyomi.data.comments.CommentsRepository
import eu.kanade.tachiyomi.data.comments.CommentsState
import eu.kanade.tachiyomi.data.comments.CommentsSubject
import eu.kanade.tachiyomi.data.comments.Episode
import eu.kanade.tachiyomi.data.comments.EpisodeWindow
import eu.kanade.tachiyomi.data.comments.PickFrom
import eu.kanade.tachiyomi.data.comments.Translation
import eu.kanade.tachiyomi.data.comments.TranslationLanguages
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onStart
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga

/** Answers from memory and remembers what it was asked. */
internal class FakeCommentsRepository(first: CommentsState = CommentsState()) : CommentsRepository {
    override val sites = MutableStateFlow(
        listOf(site("toons", "Toons", perChapter = true), site("reviews", "Reader Reviews", perChapter = false)),
    )
    override val languages = MutableStateFlow(TranslationLanguages(listOf("en", "ko", "ja"), listOf("en", "fr")))

    val comments = MutableStateFlow(first)
    val shown = MutableStateFlow(true)
    val observed = mutableListOf<CommentsSubject>()
    val pages = mutableListOf<String>()
    val episodeQuestions = mutableListOf<String>()
    val revealed = mutableListOf<Int>()
    val translated = mutableListOf<String?>()
    val picks = mutableListOf<String>()
    var refreshes = 0
    var onRefresh: suspend () -> Boolean = { true }
    var observeFailure: Throwable? = null

    /** Instead of [comments], for tests with several titles. */
    var commentsOf: ((CommentsSubject) -> CommentsState)? = null
    var translationFailure: Throwable? = null
    var onPage: suspend (order: CommentOrder, cursor: String?, parent: String?) -> CommentPage =
        { _, _, _ -> CommentPage.Failed(false) }
    var onEpisodes: suspend (near: Double?, start: Int?, release: String?) -> EpisodeWindow? = { _, _, _ -> null }
    private val translations = mutableMapOf<String, MutableStateFlow<Translation>>()

    fun translationOf(id: String) = translations.getOrPut(id) { MutableStateFlow(Translation.None) }

    override suspend fun refreshSites() = Unit

    override fun isShown(place: CommentsPlace): Flow<Boolean> = shown

    /** Remembered at the call: collecting starts later on another thread, too late to tell that nothing was asked. */
    override fun observe(subject: CommentsSubject): Flow<CommentsState> {
        observed += subject
        return (commentsOf?.let { flowOf(it(subject)) } ?: comments).onStart { observeFailure?.let { throw it } }
    }

    override suspend fun refresh(subject: CommentsSubject): Boolean {
        refreshes++
        return onRefresh()
    }

    override suspend fun page(
        subject: CommentsSubject,
        group: CommentGroup,
        order: CommentOrder,
        cursor: String?,
        parent: String?,
    ): CommentPage {
        pages += "${group.ref} ${order.id} $cursor $parent"
        return onPage(order, cursor, parent)
    }

    override suspend fun episodes(from: PickFrom, near: Double?, start: Int?, release: String?): EpisodeWindow? {
        episodeQuestions += "$near $start $release"
        return onEpisodes(near, start, release)
    }

    override suspend fun pick(subject: CommentsSubject.Chapter, from: PickFrom, episode: Episode) {
        picks += "${from.site} ${subject.chapter.id} ${episode.id}"
    }

    override suspend fun removePick(subject: CommentsSubject.Chapter, from: PickFrom) {
        picks += "${from.site} ${subject.chapter.id} removed"
    }

    override fun translation(ref: String, comment: Comment): Flow<Translation> =
        translationOf(comment.id).onStart { translationFailure?.let { throw it } }

    override fun translate(ref: String, comment: Comment, from: String?) {
        translated += from
    }

    override fun reveal(ref: String, comment: Comment, number: Int) {
        revealed += number
    }
}

internal val pickFrom = PickFrom("toons", "95", "en")

internal fun site(id: String, name: String, perChapter: Boolean) = CommentSite(
    id = id,
    name = name,
    perTitle = !perChapter,
    perChapter = perChapter,
    official = perChapter,
    orders = listOf(CommentOrder.BEST, CommentOrder.NEWEST),
    enabled = true,
)

internal fun manga(id: Long = 1L, title: String = "Secret Tower") =
    Manga.create().copy(id = id, source = 1, url = "/title/$id", ogTitle = title)

internal fun chapter(id: Long, number: Double = id.toDouble(), mangaId: Long = 1L) =
    Chapter.create()
        .copy(id = id, mangaId = mangaId, url = "/chapter/$id", name = "Chapter $id", chapterNumber = number)

internal fun words(text: String) = CommentSpan.Text(text)

internal fun block(vararg spans: CommentSpan, quote: Boolean = false) = CommentBlock(quote, spans.toList())

internal fun comment(
    id: String,
    vararg blocks: CommentBlock = arrayOf(block(words("Text of $id"))),
    spoiler: Boolean = false,
    replies: Int = 0,
    language: String? = "en",
) = Comment(
    id = id,
    rev = "r",
    author = "Writer $id",
    text = blocks.toList(),
    url = "https://reader.test/comment/$id",
    createdAt = 1_797_408_000_000L,
    language = language,
    likes = 1234,
    score = null,
    recommendation = null,
    spoiler = spoiler,
    replies = replies,
)

internal fun group(
    ref: String,
    items: List<Comment>,
    name: String = "Reader Reviews",
    next: String? = null,
    ofChapter: Boolean = false,
    picked: PickFrom? = null,
    stale: Boolean = false,
) = CommentGroup(
    ref = ref,
    site = ref.substringBefore(':'),
    name = name,
    ofChapter = ofChapter,
    label = if (ofChapter) "Prologue" else "",
    count = 40,
    url = "https://reader.test/$ref",
    orders = listOf(CommentOrder.BEST, CommentOrder.NEWEST),
    order = CommentOrder.BEST,
    items = items,
    next = next,
    stale = stale,
    picked = picked,
)

internal fun done(vararg groups: CommentGroup, sites: List<CommentSiteState> = emptyList()) =
    CommentsState(groups.toList(), sites, CommentsState.Phase.DONE)

internal fun siteState(result: CommentSiteState.Result, pick: PickFrom? = null, picked: PickFrom? = null) =
    CommentSiteState("toons", "Toons", result, pick, picked)

internal fun titleStart(chapters: List<ChapterChoice> = (1L..30L).map { ChapterChoice(manga(), chapter(it)) }) =
    CommentsSubject.Title(manga()).let { CommentsStart(it, it, chapters) }

internal fun chapterSubject(id: Long = 7L) =
    CommentsSubject.Chapter(manga(), chapter(id), (1L..30L).map { chapter(it) })

internal fun chapterStart(id: Long = 7L) = CommentsStart(
    chapterSubject(id),
    CommentsSubject.Title(manga()),
    (1L..30L).map { ChapterChoice(manga(), chapter(it)) },
)
