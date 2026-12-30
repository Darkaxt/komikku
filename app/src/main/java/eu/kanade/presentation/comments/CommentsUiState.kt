package eu.kanade.presentation.comments

import androidx.compose.runtime.Immutable
import eu.kanade.tachiyomi.data.comments.Comment
import eu.kanade.tachiyomi.data.comments.CommentGroup
import eu.kanade.tachiyomi.data.comments.CommentOrder
import eu.kanade.tachiyomi.data.comments.CommentSiteState
import eu.kanade.tachiyomi.data.comments.CommentsState
import eu.kanade.tachiyomi.data.comments.CommentsSubject
import eu.kanade.tachiyomi.data.comments.PickFrom
import exh.source.MERGED_SOURCE_ID
import exh.source.isEhBasedManga
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.chapter.interactor.GetMergedChaptersByMangaId
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.interactor.GetMergedMangaById
import tachiyomi.domain.manga.model.Manga
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

internal enum class CommentsView { COMMENTS, CHAPTERS, EPISODES }

/** A chapter with the title it comes from, which is another one than the page's on a merged title. */
@Immutable
internal data class ChapterChoice(val manga: Manga, val chapter: Chapter)

/** What the page opens with. */
internal class CommentsStart(
    val subject: CommentsSubject,
    val title: CommentsSubject.Title,
    val chapters: List<ChapterChoice>,
)

/** The comments of one group as far as they were loaded. It stays as it is until the user loads the page again. */
@Immutable
internal data class CommentList(
    val order: CommentOrder,
    val items: List<Comment>,
    val next: String?,
    val loading: Boolean = false,
    val failed: Boolean = false,
    val startedAgain: Boolean = false,
    /** By the id of the comment they answer. */
    val replies: Map<String, ReplyList> = emptyMap(),
)

@Immutable
internal data class ReplyList(
    val open: Boolean = true,
    val items: List<Comment> = emptyList(),
    val next: String? = null,
    val loading: Boolean = false,
    val failed: Boolean = false,
    val startedAgain: Boolean = false,
)

@Immutable
internal data class CommentsUiState(
    val subject: CommentsSubject? = null,
    val title: CommentsSubject.Title? = null,
    val chapters: List<ChapterChoice> = emptyList(),
    val comments: CommentsState = CommentsState(),
    /** [CommentGroup.ref] */
    val selected: String? = null,
    val lists: Map<String, CommentList> = emptyMap(),
    val refreshing: Boolean = false,
    val view: CommentsView = CommentsView.COMMENTS,
    /** By [commentKey]: the passages the user uncovered. */
    val uncovered: Map<String, Set<Int>> = emptyMap(),
    val unfolded: Set<String> = emptySet(),
    val originals: Set<String> = emptySet(),
) {
    val group: CommentGroup? get() = comments.groups.firstOrNull { it.ref == selected }

    fun listOf(group: CommentGroup): CommentList =
        lists[group.ref] ?: CommentList(group.order, group.items.distinctBy { it.id }, group.next)
}

/** What the place in the list belongs to: the title, or one of its chapters. */
internal fun CommentsSubject?.placeKey(): Long? = (this as? CommentsSubject.Chapter)?.chapter?.id

/** A line above the comments, or instead of them. */
internal sealed interface CommentsNotice {
    data object Unavailable : CommentsNotice
    data object Offline : CommentsNotice
    data object ServerUnreachable : CommentsNotice
    data object NoComments : CommentsNotice
    data class SiteUnreachable(val name: String) : CommentsNotice
    data class NoAnswerYet(val name: String) : CommentsNotice
    data class NoChapter(val name: String, val pick: PickFrom?) : CommentsNotice

    /** The user's choice at a site that has no comments to show it with. */
    data class Chosen(val name: String, val from: PickFrom) : CommentsNotice
}

internal fun noticesOf(comments: CommentsState): List<CommentsNotice> = when (comments.phase) {
    CommentsState.Phase.LOADING -> emptyList()
    CommentsState.Phase.UNAVAILABLE -> listOf(CommentsNotice.Unavailable)
    CommentsState.Phase.OFFLINE -> listOf(CommentsNotice.Offline)
    CommentsState.Phase.UNREACHABLE -> listOf(CommentsNotice.ServerUnreachable)
    CommentsState.Phase.PARTIAL, CommentsState.Phase.DONE -> {
        val done = comments.phase == CommentsState.Phase.DONE
        val sites = comments.sites.mapNotNull { site ->
            when (site.result) {
                CommentSiteState.Result.OK, CommentSiteState.Result.EMPTY -> null
                CommentSiteState.Result.NO_CHAPTER -> CommentsNotice.NoChapter(
                    name = site.name,
                    // [CommentsNotice.Chosen] offers the same list
                    pick = site.pick.takeIf { it != site.picked },
                )
                CommentSiteState.Result.FAILED -> CommentsNotice.SiteUnreachable(site.name)
                CommentSiteState.Result.PENDING -> CommentsNotice.NoAnswerYet(site.name).takeIf { done }
            }
        }
        sites.ifEmpty { listOf(CommentsNotice.NoComments).filter { done && comments.groups.isEmpty() } }
    }
}

/** What the user chose himself stays in his hands, whatever the site answered, or if it didn't. */
internal fun choicesWithoutGroup(comments: CommentsState): List<CommentsNotice.Chosen> {
    val open = comments.phase == CommentsState.Phase.LOADING || comments.phase == CommentsState.Phase.PARTIAL
    val shown = comments.groups.filter { it.picked != null }.mapTo(HashSet()) { it.site }
    return comments.sites
        // A site still being asked may bring its comments in a moment, and the choice with them
        .filterNot { it.site in shown || (open && it.result == CommentSiteState.Result.PENDING) }
        .mapNotNull { site -> site.picked?.let { CommentsNotice.Chosen(site.name, it) } }
}

/** False once the site, the match or the comments are not what [from] was offered under. */
internal fun CommentsState.offers(from: PickFrom): Boolean =
    sites.any { it.pick == from || it.picked == from } || groups.any { it.picked == from }

/** One line of the list: a comment, or what stands below its replies. */
@Immutable
internal sealed interface CommentRow {
    val key: String
    val depth: Int

    data class Item(
        override val key: String,
        override val depth: Int,
        val comment: Comment,
        val repliesOpen: Boolean,
    ) : CommentRow

    data class RepliesEnd(
        override val key: String,
        override val depth: Int,
        val parent: Comment,
        val loading: Boolean,
        val failed: Boolean,
    ) : CommentRow
}

internal fun rowsOf(ref: String, list: CommentList): List<CommentRow> = buildList {
    fun walk(comments: List<Comment>, path: String, depth: Int, above: Set<String>) {
        comments.forEach { comment ->
            val key = "$path/${comment.id}"
            // A reply that names one of its own parents would never end
            val replies = list.replies[comment.id]?.takeIf { it.open && comment.id !in above }
            add(CommentRow.Item(key, depth, comment, repliesOpen = replies != null))
            if (replies != null) {
                walk(replies.items, key, depth + 1, above + comment.id)
                if (replies.loading || replies.failed || replies.next != null) {
                    add(CommentRow.RepliesEnd("$key/end", depth + 1, comment, replies.loading, replies.failed))
                }
            }
        }
    }
    walk(list.items, ref, 0, emptySet())
}

/**
 * Galleries get no comments, also not as a part of a merged title.
 *
 * @param parts what a merged title is made of, which can include the merged title itself
 */
internal fun canHaveComments(title: Manga, parts: Collection<Manga>): Boolean {
    if (title.source != MERGED_SOURCE_ID) return !title.isEhBasedManga()
    val sources = parts.filter { it.source != MERGED_SOURCE_ID }
    return sources.isEmpty() || sources.any { !it.isEhBasedManga() }
}

/** The page of a title: all its chapters can be chosen, on a merged title those of every title in it. */
internal suspend fun loadTitlePage(mangaId: Long): CommentsStart? {
    val manga = Injekt.get<GetManga>().await(mangaId) ?: return null
    val isMerged = manga.source == MERGED_SOURCE_ID
    val parts = if (isMerged) Injekt.get<GetMergedMangaById>().await(mangaId) else emptyList()
    if (!canHaveComments(manga, parts)) return null
    val title = CommentsSubject.Title(manga)
    val chapters = if (isMerged) {
        val sources = parts.filterNot { it.isEhBasedManga() }.associateBy { it.id }
        Injekt.get<GetMergedChaptersByMangaId>().await(mangaId, dedupe = false)
            .mapNotNull { chapter -> sources[chapter.mangaId]?.let { ChapterChoice(it, chapter) } }
            .groupBy { it.manga.id }.values.flatten()
    } else {
        Injekt.get<GetChaptersByMangaId>().await(mangaId).map { ChapterChoice(manga, it) }
    }
    return CommentsStart(title, title, chapters)
}

/** The sheet over the reader. Both ids are those of the title the chapter comes from. */
internal suspend fun loadChapterPage(mangaId: Long, chapterId: Long): CommentsStart? {
    val manga = Injekt.get<GetManga>().await(mangaId)?.takeUnless { it.isEhBasedManga() } ?: return null
    val chapters = Injekt.get<GetChaptersByMangaId>().await(mangaId)
    val chapter = chapters.firstOrNull { it.id == chapterId } ?: return null
    return CommentsStart(
        subject = CommentsSubject.Chapter(manga, chapter, chapters),
        title = CommentsSubject.Title(manga),
        chapters = chapters.map { ChapterChoice(manga, it) },
    )
}
