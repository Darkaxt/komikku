package eu.kanade.presentation.comments

import cafe.adriel.voyager.core.model.StateScreenModel
import cafe.adriel.voyager.core.model.screenModelScope
import eu.kanade.tachiyomi.data.comments.Comment
import eu.kanade.tachiyomi.data.comments.CommentGroup
import eu.kanade.tachiyomi.data.comments.CommentOrder
import eu.kanade.tachiyomi.data.comments.CommentPage
import eu.kanade.tachiyomi.data.comments.CommentSite
import eu.kanade.tachiyomi.data.comments.CommentsPreferences
import eu.kanade.tachiyomi.data.comments.CommentsRepository
import eu.kanade.tachiyomi.data.comments.CommentsState
import eu.kanade.tachiyomi.data.comments.CommentsSubject
import eu.kanade.tachiyomi.data.comments.Episode
import eu.kanade.tachiyomi.data.comments.PickFrom
import eu.kanade.tachiyomi.data.comments.Translation
import eu.kanade.tachiyomi.data.comments.TranslationLanguages
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * What the comments page and the sheet show. Lives as long as the page, also while the device is turned.
 * Its own work runs on the main thread, the repository's on [ioDispatcher]. A cancelled question changes nothing.
 */
internal class CommentsScreenModel(
    private val load: suspend () -> CommentsStart?,
    private val repository: CommentsRepository = Injekt.get(),
    preferences: CommentsPreferences = Injekt.get(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : StateScreenModel<CommentsUiState>(CommentsUiState()) {

    val picker = EpisodePicker(screenModelScope, repository, ioDispatcher)
    val sites: StateFlow<List<CommentSite>> = repository.sites
    val languages: StateFlow<TranslationLanguages> = repository.languages

    private var watching: Job? = null
    private var refreshing: Job? = null
    private var preferredSite: String? = null

    /** Open questions for more comments, by [CommentGroup.ref] and then by the comment whose replies they are. */
    private val questions = mutableMapOf<Pair<String, String?>, Job>()

    /** So that a comment scrolled back into view starts with its translation. */
    private val translations = mutableMapOf<String, Translation>()

    /** [commentKey] of a comment the user wants translated, for one whose translation had ended with an error. */
    private val translateAgain = MutableSharedFlow<String>(extraBufferCapacity = 16)

    init {
        screenModelScope.launch {
            val start = attempt { load() }
            if (start == null) {
                mutableState.update { it.copy(comments = CommentsState(phase = CommentsState.Phase.UNAVAILABLE)) }
            } else {
                mutableState.update { it.copy(title = start.title, chapters = start.chapters) }
                watch(start.subject)
            }
        }
        screenModelScope.launch {
            combine(preferences.translateMode.changes(), preferences.targetLanguage.changes(), ::Pair)
                .drop(1)
                .collect { translations.clear() }
        }
    }

    private fun watch(subject: CommentsSubject) {
        refreshing?.cancel()
        forget { true }
        mutableState.update {
            it.copy(
                subject = subject,
                comments = CommentsState(),
                selected = null,
                lists = emptyMap(),
                refreshing = false,
                view = CommentsView.COMMENTS,
            )
        }
        collect(subject)
    }

    private fun collect(subject: CommentsSubject) {
        watching?.cancel()
        watching = screenModelScope.launch {
            repository.observe(subject)
                .flowOn(ioDispatcher)
                .catch { emit(state.value.comments.copy(phase = CommentsState.Phase.UNREACHABLE)) }
                .collect(::onComments)
        }
    }

    private fun onComments(comments: CommentsState) {
        val refs = comments.groups.mapTo(HashSet()) { it.ref }
        forget { it !in refs }
        mutableState.update { old ->
            // A site that answers late doesn't take away the comments being read
            val selected = old.selected?.takeIf { it in refs }
                ?: comments.groups.firstOrNull { it.site == preferredSite }?.ref
                ?: comments.groups.firstOrNull()?.ref
            old.copy(comments = comments, selected = selected, lists = old.lists.filterKeys { it in refs })
        }
        closeUnofferedEpisodes(comments)
    }

    /** An open list whose site, match or server is not the one of now would go on asking for what was before. */
    private fun closeUnofferedEpisodes(comments: CommentsState) {
        val from = picker.state.value?.from ?: return
        val noAnswer = comments.phase == CommentsState.Phase.UNREACHABLE ||
            comments.phase == CommentsState.Phase.OFFLINE
        if (noAnswer && comments.sites.isEmpty()) return
        if (!comments.offers(from)) closeEpisodes()
    }

    private fun forget(gone: (ref: String) -> Boolean) {
        questions.keys.filter { gone(it.first) }.forEach { questions.remove(it)?.cancel() }
        val shown = state.value.comments.groups.map { it.ref }
        shown.filter(gone).forEach { ref -> translations.keys.removeAll { it.startsWith("$ref\n") } }
    }

    fun selectGroup(group: CommentGroup) {
        preferredSite = group.site
        mutableState.update { it.copy(selected = group.ref) }
    }

    fun refresh() {
        val subject = state.value.subject ?: return
        if (state.value.refreshing) return
        mutableState.update { it.copy(refreshing = true) }
        // After an error nobody would hear the answer
        if (watching?.isActive != true) collect(subject)
        refreshing = screenModelScope.launch {
            val answered = attempt { repository.refresh(subject) } == true
            if (answered) forget { true }
            mutableState.update {
                it.copy(refreshing = false, lists = if (answered) emptyMap() else it.lists)
            }
        }
    }

    // region More comments

    fun selectOrder(order: CommentOrder) {
        val group = state.value.group ?: return
        if (state.value.listOf(group).order == order) return
        questions.keys.filter { it.first == group.ref }.forEach { questions.remove(it)?.cancel() }
        if (order == group.order) {
            mutableState.update { it.copy(lists = it.lists - group.ref) }
        } else {
            setList(group, CommentList(order = order, items = emptyList(), next = null))
            askFirst(group)
        }
    }

    /** At the end of the list by itself, after a failure only when the user wants it. */
    fun loadMore(again: Boolean = false) {
        val group = state.value.group ?: return
        val list = state.value.listOf(group)
        if (list.loading || (list.failed && !again)) return
        if (list.failed && list.next == null) return askFirst(group)
        val next = list.next ?: return
        setList(group, list.copy(loading = true, failed = false))
        ask(group, parent = null, list.order, next) { page ->
            val now = state.value.listOf(group)
            when (page) {
                is CommentPage.Loaded -> setList(
                    group,
                    now.copy(items = now.items.plusNew(page.items), next = page.next, loading = false),
                )
                CommentPage.StartAgain -> startAgain(group)
                is CommentPage.Failed -> setList(group, now.copy(loading = false, failed = true))
            }
        }
    }

    /**
     * The place is gone, so it is never asked for again. Once by itself: a site that forgets every place would
     * otherwise be asked without end.
     */
    private fun startAgain(group: CommentGroup) {
        val list = state.value.listOf(group)
        if (list.startedAgain) {
            setList(group, list.copy(next = null, loading = false, failed = true))
        } else {
            setList(group, list.copy(next = null, startedAgain = true))
            askFirst(group)
        }
    }

    private fun askFirst(group: CommentGroup) {
        val order = state.value.listOf(group).order
        setList(group, state.value.listOf(group).copy(loading = true, failed = false))
        ask(group, parent = null, order, cursor = null) { page ->
            val now = state.value.listOf(group)
            setList(
                group,
                if (page is CommentPage.Loaded) {
                    now.copy(
                        items = emptyList<Comment>().plusNew(page.items),
                        next = page.next,
                        loading = false,
                        replies = emptyMap(),
                    )
                } else {
                    now.copy(loading = false, failed = true)
                },
            )
        }
    }

    fun toggleReplies(parent: Comment) {
        val group = state.value.group ?: return
        val replies = state.value.listOf(group).replies[parent.id]
        when {
            replies == null -> askReplies(group, parent.id, ReplyList())
            else -> setReplies(group, parent.id, replies.copy(open = !replies.open))
        }
    }

    fun loadMoreReplies(parent: Comment) {
        val group = state.value.group ?: return
        val replies = state.value.listOf(group).replies[parent.id] ?: return
        if (!replies.loading) askReplies(group, parent.id, replies)
    }

    private fun askReplies(group: CommentGroup, parent: String, before: ReplyList) {
        setReplies(group, parent, before.copy(loading = true, failed = false))
        ask(group, parent, state.value.listOf(group).order, before.next) { page ->
            val now = state.value.listOf(group).replies[parent] ?: return@ask
            when (page) {
                is CommentPage.Loaded -> setReplies(
                    group,
                    parent,
                    now.copy(
                        items = (if (before.next == null) emptyList<Comment>() else now.items).plusNew(page.items),
                        next = page.next,
                        loading = false,
                    ),
                )
                CommentPage.StartAgain -> {
                    val anew = now.copy(next = null, loading = false, failed = true, startedAgain = true)
                    setReplies(group, parent, anew)
                    if (before.next == null) {
                        // The comment itself is gone from the site's list
                        if (!state.value.listOf(group).startedAgain) startAgain(group)
                    } else if (!now.startedAgain) {
                        askReplies(group, parent, anew)
                    }
                }
                is CommentPage.Failed -> setReplies(group, parent, now.copy(loading = false, failed = true))
            }
        }
    }

    private fun ask(
        group: CommentGroup,
        parent: String?,
        order: CommentOrder,
        cursor: String?,
        onAnswer: (CommentPage) -> Unit,
    ) {
        val subject = state.value.subject ?: return
        val key = group.ref to parent
        questions.remove(key)?.cancel()
        questions[key] = screenModelScope.launch {
            onAnswer(attempt { repository.page(subject, group, order, cursor, parent) } ?: CommentPage.Failed(false))
        }
    }

    private fun setList(group: CommentGroup, list: CommentList) =
        mutableState.update { it.copy(lists = it.lists + (group.ref to list)) }

    private fun setReplies(group: CommentGroup, parent: String, replies: ReplyList) {
        val list = state.value.listOf(group)
        setList(group, list.copy(replies = list.replies + (parent to replies)))
    }

    // endregion
    // region One comment

    fun translation(ref: String, comment: Comment): Flow<Translation> = repository.translation(ref, comment)
        .retryWhen { _, _ ->
            emit(Translation.Failed)
            translateAgain.first { it == commentKey(ref, comment) }
            true
        }
        .flowOn(ioDispatcher)
        .onEach { translations[commentKey(ref, comment)] = it }

    fun lastTranslation(ref: String, comment: Comment): Translation? = translations[commentKey(ref, comment)]

    fun translate(ref: String, comment: Comment, from: String? = null) {
        repository.translate(ref, comment, from)
        translateAgain.tryEmit(commentKey(ref, comment))
    }

    fun uncover(ref: String, comment: Comment, number: Int) {
        val key = commentKey(ref, comment)
        mutableState.update { it.copy(uncovered = it.uncovered + (key to it.uncovered[key].orEmpty() + number)) }
        repository.reveal(ref, comment, number)
    }

    fun toggleUnfolded(ref: String, comment: Comment) =
        mutableState.update { it.copy(unfolded = it.unfolded.toggle(commentKey(ref, comment))) }

    fun toggleOriginal(ref: String, comment: Comment) =
        mutableState.update { it.copy(originals = it.originals.toggle(commentKey(ref, comment))) }

    // endregion
    // region Chapter and episode

    fun openChapters() = mutableState.update { it.copy(view = CommentsView.CHAPTERS) }

    fun showChapter(choice: ChapterChoice) {
        val siblings = state.value.chapters.map { it.chapter }.filter { it.mangaId == choice.chapter.mangaId }
        watch(CommentsSubject.Chapter(choice.manga, choice.chapter, siblings))
    }

    fun showTitle() {
        state.value.title?.let(::watch)
    }

    fun openEpisodes(from: PickFrom, siteName: String) {
        val subject = state.value.subject as? CommentsSubject.Chapter ?: return
        picker.open(from, siteName, subject.chapter.chapterNumber.takeIf { subject.chapter.isRecognizedNumber })
        mutableState.update { it.copy(view = CommentsView.EPISODES) }
    }

    fun pick(episode: Episode) {
        val subject = state.value.subject as? CommentsSubject.Chapter ?: return
        val from = picker.state.value?.from ?: return
        closeEpisodes()
        keep { repository.pick(subject, from, episode) }
    }

    fun removePick(from: PickFrom) {
        val subject = state.value.subject as? CommentsSubject.Chapter ?: return
        keep { repository.removePick(subject, from) }
    }

    /** The user's choice is stored also when he closes the page right after the tap. */
    private fun keep(store: suspend () -> Unit) {
        screenModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            withContext(NonCancellable) { attempt { store() } }
        }
    }

    private fun closeEpisodes() {
        picker.close()
        mutableState.update { it.copy(view = CommentsView.COMMENTS) }
    }

    /** One step back within the page. */
    fun back() {
        if (state.value.view == CommentsView.EPISODES && picker.backToReleases()) return
        closeEpisodes()
    }

    // endregion

    private suspend fun <T> attempt(block: suspend () -> T): T? = try {
        withContext(ioDispatcher) { block() }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
}

internal fun commentKey(ref: String, comment: Comment) = "$ref\n${comment.id}\n${comment.rev}"

private fun List<Comment>.plusNew(more: List<Comment>) = (this + more).distinctBy { it.id }

private fun Set<String>.toggle(key: String) = if (key in this) this - key else this + key
