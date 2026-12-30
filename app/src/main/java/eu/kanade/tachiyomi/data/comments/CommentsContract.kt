package eu.kanade.tachiyomi.data.comments

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.chapter.model.Chapter as DomainChapter

/*
 * What the data side of the comments offers to the screens. No behaviour here.
 * Requirements: docs/comments-spec.md, C1 to C8. The calls: K7 there, examples in app/src/test/resources/comments.
 */

/** Where comments can be shown. Each has its own switch below the main one. */
enum class CommentsPlace { TITLE_PAGE, READER }

/** Sites are not an enum: the server names them. */
@Immutable
data class CommentSite(
    val id: String,
    val name: String,
    val perTitle: Boolean,
    val perChapter: Boolean,
    val official: Boolean,
    val orders: List<CommentOrder>,
    val enabled: Boolean,
)

enum class CommentOrder(val id: String) { BEST("best"), NEWEST("newest"), OLDEST("oldest") }

/** What the comments belong to. */
sealed interface CommentsSubject {
    /** The title whose match applies: the merged one on a merged title's page. */
    val manga: Manga

    data class Title(override val manga: Manga) : CommentsSubject

    /**
     * @param manga the title the chapter really comes from, never the merged one
     * @param siblings all chapters of [manga] at its source, in any order: they decide whether a picked episode's
     * distance still holds
     */
    data class Chapter(
        override val manga: Manga,
        val chapter: DomainChapter,
        val siblings: List<DomainChapter>,
    ) : CommentsSubject
}

@Immutable
data class CommentsState(
    /** In the order to show them. Groups without comments are not in it. */
    val groups: List<CommentGroup> = emptyList(),
    val sites: List<CommentSiteState> = emptyList(),
    val phase: Phase = Phase.LOADING,
) {
    enum class Phase {
        /** Nothing remembered, an answer is on its way. */
        LOADING,

        /** Something can be shown, more may still come. */
        PARTIAL,
        DONE,

        /** No answer from the server; [groups] may hold what was remembered. */
        UNREACHABLE,
        OFFLINE,

        /** Off, no server, a server without these calls, or nothing to ask for. Show nothing. */
        UNAVAILABLE,
    }
}

@Immutable
data class CommentSiteState(
    val site: String,
    val name: String,
    val result: Result,
    val pick: PickFrom? = null,
    /** The user's choice this chapter was asked with, whatever came back: it can always be changed or removed. */
    val picked: PickFrom? = null,
) {
    enum class Result { OK, EMPTY, NO_CHAPTER, FAILED, PENDING }
}

/**
 * A site's list of episodes that the user can choose from.
 *
 * @param match the server and the match it was offered under, only to be compared. Once they changed, or the site or
 * the comments were switched off, nothing is asked or stored for it any more, and an open list of it is to be closed:
 * no site of the new [CommentsState] offers an equal one.
 */
@Immutable
data class PickFrom(val site: String, val series: String, val edition: String, val match: String = "")

@Immutable
data class CommentGroup(
    val ref: String,
    val site: String,
    val name: String,
    /** True when the site has these comments for one chapter only. [label] is that chapter's name on the site. */
    val ofChapter: Boolean,
    val label: String,
    val count: Int?,
    val url: String,
    val orders: List<CommentOrder>,
    val order: CommentOrder,
    val items: List<Comment>,
    val next: String?,
    /** The site failed, this is an older answer. */
    val stale: Boolean,
    /** Set when the episode was found through the user's own choice, which can be changed or removed. */
    val picked: PickFrom? = null,
)

@Immutable
data class Comment(
    val id: String,
    /** Changes with the text. A translation is of this one only. */
    val rev: String,
    val author: String,
    val text: List<CommentBlock>,
    val url: String,
    val createdAt: Long?,
    val language: String?,
    val likes: Int?,
    /** 0 to 100 */
    val score: Float?,
    val recommendation: Recommendation?,
    /** Hidden as a whole: passage 0. */
    val spoiler: Boolean,
    val replies: Int,
) {
    enum class Recommendation { YES, MIXED, NO }
}

@Immutable
data class CommentBlock(val quote: Boolean, val spans: List<CommentSpan>)

@Immutable
sealed interface CommentSpan {
    data class Text(
        val text: String,
        val bold: Boolean = false,
        val italic: Boolean = false,
        val link: String? = null,
    ) : CommentSpan

    /** A picture at the site: a mark that opens the comment there. */
    data object Picture : CommentSpan

    /** Covered until tapped. Numbered from 1 within the comment. Without [spans] in a translation: not translated yet. */
    data class Hidden(val number: Int, val spans: List<CommentSpan>) : CommentSpan
}

sealed interface CommentPage {
    data class Loaded(val items: List<Comment>, val next: String?) : CommentPage

    /** The site no longer knows the place: begin again with the first page. */
    data object StartAgain : CommentPage

    data class Failed(val offline: Boolean) : CommentPage
}

@Immutable
data class Episode(
    val id: String,
    val number: Double?,
    val name: String,
    val releasedAt: Long?,
    /** Language and group, at a site that has a chapter several times; otherwise empty. */
    val release: String = "",
)

/**
 * A part of a site's list: [start] is the position of the first of [episodes] among [total], of one release when one was
 * asked for. [releases]: those in the target language first, then by number of chapters; empty at most sites.
 */
@Immutable
data class EpisodeWindow(
    val episodes: List<Episode>,
    val start: Int,
    val total: Int,
    val releases: List<Release> = emptyList(),
)

@Immutable
data class Release(val name: String, val count: Int)

/** A comment's translation. The original is always at hand in [Comment]. */
@Immutable
sealed interface Translation {
    /** Nothing asked: translation is off, or the comment is already in the target language. */
    data object None : Translation

    /** The user decides ("on tap"), or the language is not certain ([chooseLanguage]). */
    data class Offered(val chooseLanguage: Boolean) : Translation
    data object Running : Translation

    /** @param text with each hidden passage as [CommentSpan.Hidden], empty until it was uncovered and translated */
    data class Done(val from: String, val text: List<CommentBlock>) : Translation
    data object Failed : Translation

    /** The writer changed or removed the comment since: load the list again before anything is uncovered. */
    data object Outdated : Translation

    /** The server can't translate this language. */
    data object Unsupported : Translation
}

@Immutable
data class TranslationLanguages(val from: List<String>, val to: List<String>)

interface CommentsRepository {
    /** The sites the server has, in the user's order with his switches; the remembered list before it answered. */
    val sites: StateFlow<List<CommentSite>>
    val languages: StateFlow<TranslationLanguages>

    /** Asks for the sites and languages: when the settings page opens, and by itself before comments are first asked. */
    suspend fun refreshSites()

    /** False while comments or this place are off, without a server, and for a server without the calls. */
    fun isShown(place: CommentsPlace): Flow<Boolean>

    /**
     * What is remembered at once, then the answer, then what late sites still bring. Asks only while collected and
     * only if what is remembered is no longer fresh. Follows corrections, sites, target language and server by itself.
     */
    fun observe(subject: CommentsSubject): Flow<CommentsState>

    /** For "Try again" and pulling down. Returns when the question has ended: true when the server answered. */
    suspend fun refresh(subject: CommentsSubject): Boolean

    /** The next page ([cursor]), the first page of another order (no [cursor]) or the replies to [parent]. */
    suspend fun page(
        subject: CommentsSubject,
        group: CommentGroup,
        order: CommentOrder,
        cursor: String? = null,
        parent: String? = null,
    ): CommentPage

    /**
     * Around the number [near], or from the position [start]. Null when the server or the site doesn't answer, and
     * when [from] no longer holds. [EpisodeWindow.releases] in the order to show them.
     */
    suspend fun episodes(
        from: PickFrom,
        near: Double? = null,
        start: Int? = null,
        release: String? = null,
    ): EpisodeWindow?

    /** Remembered for this title and site; the following chapters are then found by their distance. */
    suspend fun pick(subject: CommentsSubject.Chapter, from: PickFrom, episode: Episode)
    suspend fun removePick(subject: CommentsSubject.Chapter, from: PickFrom)

    /**
     * The translation of a comment, wanted while collected: collect it only while the comment is in view.
     * A few at a time go to the server; `pending` is asked again by itself.
     */
    fun translation(ref: String, comment: Comment): Flow<Translation>

    /** "Translate", with the language the user chose when it was not certain. */
    fun translate(ref: String, comment: Comment, from: String? = null)

    /** Uncovering passage [number] (0: the whole comment) translates that one only. */
    fun reveal(ref: String, comment: Comment, number: Int)
}
