package eu.kanade.presentation.comments

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import eu.kanade.tachiyomi.data.comments.CommentGroup
import eu.kanade.tachiyomi.data.comments.CommentOrder
import eu.kanade.tachiyomi.data.comments.CommentsSubject
import eu.kanade.tachiyomi.data.comments.PickFrom
import eu.kanade.tachiyomi.util.system.LocaleHelper
import tachiyomi.i18n.kmk.KMR
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource

/** What stands above the comments. */
@Immutable
internal data class CommentsHeadState(
    val subject: CommentsSubject?,
    val canChooseChapter: Boolean,
    val groups: List<CommentGroup>,
    val group: CommentGroup?,
    val order: CommentOrder?,
    val notices: List<CommentsNotice>,
)

internal fun headOf(state: CommentsUiState, chapterSites: Boolean): CommentsHeadState {
    val group = state.group
    return CommentsHeadState(
        subject = state.subject,
        canChooseChapter = state.chapters.isNotEmpty() &&
            (chapterSites || state.subject is CommentsSubject.Chapter),
        // Their comments are not part of the head, and don't have to be compared
        groups = state.comments.groups.map { it.copy(items = it.items.take(1), next = null) },
        group = group?.copy(items = emptyList(), next = null),
        order = group?.let { state.listOf(it).order },
        notices = noticesOf(state.comments) +
            if (state.subject is CommentsSubject.Chapter) choicesWithoutGroup(state.comments) else emptyList(),
    )
}

@Composable
internal fun CommentsHead(head: CommentsHeadState, model: CommentsScreenModel, onOpenUrl: (String) -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small)) {
        SubjectLine(head, model)
        if (head.groups.isNotEmpty()) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small)) {
                head.groups.forEach { group ->
                    ChoiceChip(chipLabel(group, head.groups), group.ref == head.group?.ref) { model.selectGroup(group) }
                }
            }
        }
        head.group?.let { GroupHead(it, head, model, onOpenUrl) }
        head.notices.forEach { Notice(it, model) }
        val chapterWithout = head.subject is CommentsSubject.Chapter &&
            (head.notices.any { it is CommentsNotice.NoChapter } || CommentsNotice.NoComments in head.notices)
        if (chapterWithout) {
            OutlinedButton(onClick = model::showTitle) { Text(stringResource(KMR.strings.comments_whole_title)) }
        }
    }
}

@Composable
private fun SubjectLine(head: CommentsHeadState, model: CommentsScreenModel) {
    val chapter = (head.subject as? CommentsSubject.Chapter)?.chapter
    if (chapter != null) {
        Text(chapter.name, style = MaterialTheme.typography.titleMedium)
    }
    if (head.canChooseChapter) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small)) {
            OutlinedButton(onClick = model::openChapters) {
                Text(
                    stringResource(
                        if (chapter == null) {
                            KMR.strings.comments_choose_chapter
                        } else {
                            KMR.strings.comments_other_chapter
                        },
                    ),
                )
            }
        }
    }
}

@Composable
private fun GroupHead(
    group: CommentGroup,
    head: CommentsHeadState,
    model: CommentsScreenModel,
    onOpenUrl: (String) -> Unit,
) {
    if (group.ofChapter && group.label.isNotBlank()) {
        Text(
            text = stringResource(KMR.strings.comments_chapter_on_site, group.name, group.label),
            style = MaterialTheme.typography.bodyMedium,
        )
    }
    if (group.stale) {
        Message(stringResource(KMR.strings.comments_older, group.name)) {
            TryAgain(model::refresh)
        }
    }
    val picked = group.picked
    if (picked != null && head.subject is CommentsSubject.Chapter) {
        Picked(stringResource(KMR.strings.comments_picked_by_you), picked, group.name, model)
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small)) {
        if (group.orders.size > 1) {
            group.orders.forEach { order ->
                ChoiceChip(orderLabel(order), order == head.order) { model.selectOrder(order) }
            }
        }
        TextButton(onClick = { onOpenUrl(group.url) }) {
            Text(stringResource(KMR.strings.comments_open_on_site))
            Spacer(Modifier.width(ButtonDefaults.IconSpacing))
            Icon(Icons.AutoMirrored.Outlined.OpenInNew, contentDescription = null, Modifier.size(20.dp))
        }
    }
}

/** The user's own choice, which he can change or take back. */
@Composable
private fun Picked(text: String, from: PickFrom, siteName: String, model: CommentsScreenModel) = Message(text) {
    TextButton(onClick = { model.openEpisodes(from, siteName) }) {
        Text(stringResource(KMR.strings.comments_change_episode))
    }
    TextButton(onClick = { model.removePick(from) }) {
        Text(stringResource(KMR.strings.comments_remove_episode))
    }
}

@Composable
private fun Notice(notice: CommentsNotice, model: CommentsScreenModel) = when (notice) {
    CommentsNotice.Unavailable -> Message(stringResource(KMR.strings.comments_unavailable))
    CommentsNotice.NoComments -> Message(stringResource(KMR.strings.comments_none))
    CommentsNotice.Offline -> Message(stringResource(KMR.strings.comments_offline)) { TryAgain(model::refresh) }
    CommentsNotice.ServerUnreachable ->
        Message(stringResource(KMR.strings.comments_server_unreachable)) { TryAgain(model::refresh) }
    is CommentsNotice.SiteUnreachable ->
        Message(stringResource(KMR.strings.comments_site_unreachable, notice.name)) { TryAgain(model::refresh) }
    is CommentsNotice.NoAnswerYet ->
        Message(stringResource(KMR.strings.comments_site_slow, notice.name)) { TryAgain(model::refresh) }
    is CommentsNotice.NoChapter -> Message(stringResource(KMR.strings.comments_no_chapter, notice.name)) {
        if (notice.pick != null) {
            TextButton(onClick = { model.openEpisodes(notice.pick, notice.name) }) {
                Text(stringResource(KMR.strings.comments_choose_episode))
            }
        }
    }
    is CommentsNotice.Chosen ->
        Picked(stringResource(KMR.strings.comments_picked_by_you_on, notice.name), notice.from, notice.name, model)
}

@Composable
internal fun Message(text: String, actions: (@Composable () -> Unit)? = null) {
    Column(Modifier.fillMaxWidth()) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (actions != null) FlowRow { actions() }
    }
}

@Composable
internal fun TryAgain(onClick: () -> Unit) = TextButton(onClick = onClick) {
    Text(stringResource(KMR.strings.scores_try_again))
}

/** Selected ones have a tick, so that the colour is not all there is to see. */
@Composable
private fun ChoiceChip(label: String, selected: Boolean, onClick: () -> Unit) = FilterChip(
    selected = selected,
    onClick = onClick,
    label = { Text(label) },
    leadingIcon = if (selected) {
        { Icon(Icons.Outlined.Check, contentDescription = null, Modifier.size(18.dp)) }
    } else {
        null
    },
)

/** Two editions of a site are told apart by the language of their comments. */
internal fun chipLabel(group: CommentGroup, all: List<CommentGroup>): String {
    val language = group.items.firstOrNull()?.language
        ?.takeIf { all.count { other -> other.site == group.site } > 1 }
        ?.let { " (${LocaleHelper.getDisplayName(it)})" }
        .orEmpty()
    val count = group.count?.let { " ${formatCount(it)}" }.orEmpty()
    return group.name + language + count
}

@Composable
private fun orderLabel(order: CommentOrder): String = stringResource(
    when (order) {
        CommentOrder.BEST -> KMR.strings.comments_order_best
        CommentOrder.NEWEST -> KMR.strings.comments_order_newest
        CommentOrder.OLDEST -> KMR.strings.comments_order_oldest
    },
)
