package eu.kanade.presentation.comments

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import eu.kanade.tachiyomi.data.comments.CommentGroup
import eu.kanade.tachiyomi.data.comments.CommentsPlace
import eu.kanade.tachiyomi.data.comments.CommentsRepository
import eu.kanade.tachiyomi.data.comments.CommentsState
import eu.kanade.tachiyomi.data.comments.CommentsSubject
import eu.kanade.tachiyomi.data.comments.Translation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flowOn
import tachiyomi.domain.manga.model.Manga
import tachiyomi.i18n.kmk.KMR
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

private const val PREVIEW_LINES = 4

/**
 * The best comment of the first site. Takes no space without comments. Scrolled out and back in, or after turning the
 * device, it holds its last height until the comments are there again.
 */
@Composable
fun TitleCommentsPreview(
    manga: Manga,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
    repository: CommentsRepository = remember { Injekt.get() },
) {
    val isShown by remember(repository) { repository.isShown(CommentsPlace.TITLE_PAGE) }
        .collectAsStateWithLifecycle(initialValue = null)
    var heldHeight by rememberSaveable(manga.id) { mutableIntStateOf(0) }
    // Not by the whole title: it changes with every chapter that is read or loaded
    val subject = remember(manga.id, manga.source, manga.url, manga.ogTitle, manga.ogAuthor) {
        CommentsSubject.Title(manga)
    }
    val comments = if (isShown == true) commentsOf(repository, subject) else null
    var ref by remember(subject) { mutableStateOf<String?>(null) }
    // A site that answers late doesn't replace the comment being read
    val group = comments?.groups?.filter { it.items.isNotEmpty() }
        ?.run { firstOrNull { it.ref == ref } ?: firstOrNull() }
    LaunchedEffect(group?.ref) { if (group != null) ref = group.ref }

    val waiting = isShown == null || (
        isShown == true && (
            comments == null ||
                comments.phase == CommentsState.Phase.LOADING ||
                comments.phase == CommentsState.Phase.PARTIAL
            )
        )
    when {
        group != null -> Preview(
            group = group,
            repository = repository,
            onOpen = onOpen,
            heldHeight = heldHeight,
            modifier = modifier.onSizeChanged { heldHeight = it.height },
        )
        waiting -> if (heldHeight > 0) {
            Spacer(modifier.height(with(LocalDensity.current) { heldHeight.toDp() }))
        }
        else -> LaunchedEffect(Unit) { heldHeight = 0 }
    }
}

@Composable
private fun Preview(
    group: CommentGroup,
    repository: CommentsRepository,
    onOpen: () -> Unit,
    heldHeight: Int,
    modifier: Modifier,
) {
    val comment = group.items.first()
    val translation = if (comment.spoiler) {
        Translation.None
    } else {
        remember(group.ref, comment.id, comment.rev) {
            repository.translation(group.ref, comment).quietly(Translation.None)
        }.collectAsStateWithLifecycle(initialValue = null).value
    }
    // Until it is known whether a translation comes, as that decides the height
    if (translation == null) {
        Spacer(modifier.height(with(LocalDensity.current) { heldHeight.toDp() }))
        return
    }
    // The translation may need other lines than the original: all four are kept free for it
    var keepsLines by remember(group.ref, comment.id, comment.rev) { mutableStateOf(false) }
    if (translation == Translation.Running) keepsLines = true

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClick = onOpen)
            .heightIn(min = 48.dp)
            .padding(horizontal = MaterialTheme.padding.medium, vertical = MaterialTheme.padding.small),
        verticalArrangement = Arrangement.spacedBy(MaterialTheme.padding.extraSmall),
    ) {
        Text(stringResource(KMR.strings.comments_title), style = MaterialTheme.typography.titleMedium)
        Text(
            text = group.name + group.count?.let { " · ${formatCount(it)}" }.orEmpty(),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        val hidden = stringResource(KMR.strings.comments_hidden_short)
        val picture = stringResource(KMR.strings.comments_picture_short)
        Text(
            text = if (comment.spoiler) {
                stringResource(KMR.strings.comments_hidden)
            } else {
                previewOf(shownText(comment, translation), hidden, picture)
            },
            style = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Content),
            minLines = if (keepsLines) PREVIEW_LINES else 1,
            maxLines = PREVIEW_LINES,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/** At the end of a chapter. Asks nothing before [inView]: the reader prepares the page ahead. */
@Composable
fun ChapterCommentsButton(
    subject: CommentsSubject.Chapter,
    inView: Boolean,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
    repository: CommentsRepository = remember { Injekt.get() },
) {
    val isShown by remember(repository) { repository.isShown(CommentsPlace.READER) }
        .collectAsStateWithLifecycle(initialValue = false)
    if (!isShown) return

    var count by remember(subject.chapter.id) { mutableStateOf<Int?>(null) }
    if (inView) {
        // By the chapter: what else changes in it while reading asks for no other comments
        val asked = remember(subject.chapter.id) { subject }
        val comments = commentsOf(repository, asked)
        LaunchedEffect(comments) {
            if (comments != null && comments.phase != CommentsState.Phase.LOADING) {
                count = comments.groups.firstOrNull()?.count
            }
        }
    }
    OutlinedButton(onClick = onOpen, modifier = modifier.heightIn(min = 48.dp)) {
        Text(
            text = count?.let { stringResource(KMR.strings.comments_with_count, formatCount(it)) }
                ?: stringResource(KMR.strings.comments_title),
            maxLines = 1,
        )
    }
}

@Composable
private fun commentsOf(repository: CommentsRepository, subject: CommentsSubject): CommentsState? {
    var comments by remember(subject) { mutableStateOf<CommentsState?>(null) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(subject, lifecycle) {
        val failed = CommentsState(phase = CommentsState.Phase.UNREACHABLE)
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            repository.observe(subject).quietly(failed).collect { comments = it }
        }
    }
    return comments
}

/** Off the main thread, and without a crash in the title page or the reader when the comments fail. */
private fun <T> Flow<T>.quietly(failed: T): Flow<T> = catch { emit(failed) }.flowOn(Dispatchers.IO)
