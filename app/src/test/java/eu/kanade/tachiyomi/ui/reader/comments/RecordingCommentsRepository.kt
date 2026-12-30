package eu.kanade.tachiyomi.ui.reader.comments

import eu.kanade.tachiyomi.data.comments.Comment
import eu.kanade.tachiyomi.data.comments.CommentGroup
import eu.kanade.tachiyomi.data.comments.CommentOrder
import eu.kanade.tachiyomi.data.comments.CommentPage
import eu.kanade.tachiyomi.data.comments.CommentSite
import eu.kanade.tachiyomi.data.comments.CommentsPlace
import eu.kanade.tachiyomi.data.comments.CommentsRepository
import eu.kanade.tachiyomi.data.comments.CommentsState
import eu.kanade.tachiyomi.data.comments.CommentsSubject
import eu.kanade.tachiyomi.data.comments.Episode
import eu.kanade.tachiyomi.data.comments.EpisodeWindow
import eu.kanade.tachiyomi.data.comments.PickFrom
import eu.kanade.tachiyomi.data.comments.Translation
import eu.kanade.tachiyomi.data.comments.TranslationLanguages
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import java.util.concurrent.atomic.AtomicInteger

/** Remembers which questions came and how many are still open. Without an [answer] they stay without one. */
class RecordingCommentsRepository : CommentsRepository {
    val shown = CommentsPlace.entries.associateWith { MutableStateFlow(true) }

    /** Filled at the call, on the main thread. */
    val questions = mutableListOf<CommentsSubject>()
    var answer = CommentsState()
    private val collectors = AtomicInteger()

    /** Changes on another thread a little later: wait for it. */
    val open get() = collectors.get()

    override fun observe(subject: CommentsSubject): Flow<CommentsState> {
        questions += subject
        return flow {
            collectors.incrementAndGet()
            try {
                emit(answer)
                awaitCancellation()
            } finally {
                collectors.decrementAndGet()
            }
        }
    }

    override fun isShown(place: CommentsPlace): Flow<Boolean> = shown.getValue(place)

    override val sites = MutableStateFlow(emptyList<CommentSite>())
    override val languages = MutableStateFlow(TranslationLanguages(emptyList(), emptyList()))
    override suspend fun refreshSites() = Unit
    override suspend fun refresh(subject: CommentsSubject): Boolean = false
    override suspend fun page(
        subject: CommentsSubject,
        group: CommentGroup,
        order: CommentOrder,
        cursor: String?,
        parent: String?,
    ): CommentPage = CommentPage.Failed(offline = false)

    override suspend fun episodes(from: PickFrom, near: Double?, start: Int?, release: String?): EpisodeWindow? = null
    override suspend fun pick(subject: CommentsSubject.Chapter, from: PickFrom, episode: Episode) = Unit
    override suspend fun removePick(subject: CommentsSubject.Chapter, from: PickFrom) = Unit
    override fun translation(ref: String, comment: Comment): Flow<Translation> = flowOf(Translation.None)
    override fun translate(ref: String, comment: Comment, from: String?) = Unit
    override fun reveal(ref: String, comment: Comment, number: Int) = Unit
}
