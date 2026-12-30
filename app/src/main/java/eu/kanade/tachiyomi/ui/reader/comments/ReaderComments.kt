package eu.kanade.tachiyomi.ui.reader.comments

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import eu.kanade.tachiyomi.data.comments.CommentsPlace
import eu.kanade.tachiyomi.data.comments.CommentsRepository
import eu.kanade.tachiyomi.data.comments.CommentsSubject
import eu.kanade.tachiyomi.data.database.models.toDomainChapter
import eu.kanade.tachiyomi.ui.reader.model.ChapterTransition
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.viewer.Viewer
import eu.kanade.tachiyomi.ui.reader.viewer.pager.PagerViewer
import eu.kanade.tachiyomi.ui.reader.viewer.webtoon.WebtoonViewer
import exh.source.isEhBasedManga
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.model.Manga
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.concurrent.ConcurrentHashMap

/**
 * Finds out for the reader what the comments of a chapter belong to.
 *
 * @param titleOf the title with this id, in a merged title one of those it is made of
 */
class ReaderComments(
    scope: CoroutineScope,
    private val titleOf: (mangaId: Long) -> Manga?,
    private val getChaptersByMangaId: GetChaptersByMangaId = Injekt.get(),
    private val getManga: GetManga = Injekt.get(),
    repository: CommentsRepository = Injekt.get(),
) {
    val isShown: StateFlow<Boolean> = repository.isShown(CommentsPlace.READER)
        .stateIn(scope, SharingStarted.Eagerly, false)

    /** One for each title, shared by all its chapters: a title can have thousands. */
    private class TitleChapters(val title: Manga, val chapters: List<Chapter>)

    private val titles = ConcurrentHashMap<Long, TitleChapters>()
    private val reading = Mutex()

    /** False for a gallery, which never gets comments. In a merged title that differs from chapter to chapter. */
    fun isOfferedFor(chapter: ReaderChapter?): Boolean =
        chapter?.chapter?.manga_id?.let(titleOf)?.isEhBasedManga() == false

    /** Known without waiting, so that the button is there at once when the reader builds a page again. */
    fun remembered(chapter: ReaderChapter): CommentsSubject.Chapter? {
        val known = chapter.chapter.manga_id?.let { titles[it] } ?: return null
        // The reader's own copy has a rounded number, and in merged titles another position
        val stored = known.chapters.find { it.id == chapter.chapter.id } ?: return null
        return CommentsSubject.Chapter(known.title, stored, known.chapters)
    }

    suspend fun subjectOf(chapter: ReaderChapter): CommentsSubject.Chapter? {
        remembered(chapter)?.let { return it }
        val readerChapter = chapter.chapter.toDomainChapter() ?: return null
        val title = titleOf(readerChapter.mangaId)?.takeUnless { it.isEhBasedManga() } ?: return null
        return reading.withLock {
            // Several pages are prepared at the same time. A chapter that is not in the list came after it was read
            remembered(chapter) ?: run {
                val chapters = withIOContext { getChaptersByMangaId.await(title.id) }
                titles[title.id] = TitleChapters(title, chapters)
                remembered(chapter) ?: CommentsSubject.Chapter(title, readerChapter, chapters)
            }
        }
    }

    /** Now, and again under each name that a sync gives the title while it is read. */
    fun subjectsOf(chapter: ReaderChapter): Flow<CommentsSubject.Chapter?> = flow {
        val subject = subjectOf(chapter)
        emit(subject)
        if (subject == null) return@flow
        val renamed = getManga.subscribe(subject.manga.id)
            .distinctUntilChangedBy { listOf(it.ogTitle, it.ogAuthor, it.title, it.author) }
            .map { title ->
                titles.computeIfPresent(title.id) { _, known -> TitleChapters(title, known.chapters) }
                subject.copy(manga = title)
            }
            // The title was deleted meanwhile
            .catch { }
        emitAll(renamed)
    }
}

/** The chapter whose page is in view. The reader's state follows only once that chapter is loaded. */
fun Viewer.chapterInView(): ReaderChapter? {
    val item = when (this) {
        is PagerViewer -> currentPage
        is WebtoonViewer -> currentPage
        else -> null
    }
    return when (item) {
        is ReaderPage -> item.chapter
        is ChapterTransition -> item.from
        else -> null
    }
}

@Composable
fun commentsShownAsState(
    place: CommentsPlace,
    repository: CommentsRepository = remember { Injekt.get<CommentsRepository>() },
): State<Boolean> = remember(repository, place) { repository.isShown(place) }.collectAsState(initial = false)
