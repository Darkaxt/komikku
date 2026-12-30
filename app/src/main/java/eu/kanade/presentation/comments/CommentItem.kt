package eu.kanade.presentation.comments

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import eu.kanade.presentation.components.relativeDateText
import eu.kanade.tachiyomi.data.comments.Comment
import eu.kanade.tachiyomi.data.comments.CommentBlock
import eu.kanade.tachiyomi.data.comments.Translation
import tachiyomi.i18n.kmk.KMR
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource
import java.text.NumberFormat
import kotlin.math.roundToInt

/** What decides how high a comment is, apart from the passages the user uncovers. */
@Immutable
private data class CommentLook(val translation: Translation?, val original: Boolean, val unfolded: Boolean)

@Composable
internal fun CommentItem(
    groupRef: String,
    row: CommentRow.Item,
    state: CommentsUiState,
    model: CommentsScreenModel,
    listState: LazyListState,
    onOpenUrl: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val comment = row.comment
    val key = commentKey(groupRef, comment)
    val uncovered = state.uncovered[key].orEmpty()
    val covered = comment.spoiler && 0 !in uncovered
    val translation = translationInView(groupRef, row, model, listState, wanted = !covered)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 16.dp * row.depth.coerceAtMost(MAX_INDENT)),
    ) {
        SteadyContent(
            target = CommentLook(translation, original = key in state.originals, unfolded = key in state.unfolded),
            listState = listState,
            itemKey = row.key,
            keepsTop = { old, new -> new.unfolded && !old.unfolded },
        ) { look ->
            Column(Modifier.fillMaxWidth().padding(top = 12.dp)) {
                CommentHeader(comment)
                if (covered) {
                    CoveredText(onClick = { model.uncover(groupRef, comment, 0) }, Modifier.padding(top = 4.dp))
                } else {
                    FoldedContent(
                        unfolded = look.unfolded,
                        onToggle = { model.toggleUnfolded(groupRef, comment) },
                        modifier = Modifier.padding(top = 4.dp),
                    ) {
                        CommentText(
                            blocks = shownText(comment, look.translation.takeUnless { look.original }),
                            uncovered = uncovered,
                            originals = remember(comment) { hiddenPassages(comment.text) },
                            onUncover = { model.uncover(groupRef, comment, it) },
                            onOpenLink = onOpenUrl,
                            onOpenComment = { onOpenUrl(comment.url) },
                        )
                    }
                    TranslationLine(
                        translation = look.translation,
                        original = look.original,
                        languages = model.languages,
                        onToggleOriginal = { model.toggleOriginal(groupRef, comment) },
                        onTranslate = { from -> model.translate(groupRef, comment, from) },
                        onLoadAgain = model::refresh,
                    )
                }
                // A button brings its own space
                val endsWithButton = comment.replies > 0 || (!covered && hasLine(look.translation))
                if (!endsWithButton) Spacer(Modifier.height(12.dp))
            }
        }
        if (comment.replies > 0) {
            TextButton(onClick = { model.toggleReplies(comment) }) {
                Text(
                    if (row.repliesOpen) {
                        stringResource(KMR.strings.comments_hide_replies)
                    } else {
                        stringResource(KMR.strings.comments_show_replies, formatCount(comment.replies))
                    },
                )
            }
        }
    }
}

/** The original until there is a translation. */
internal fun shownText(comment: Comment, translation: Translation?): List<CommentBlock> =
    (translation as? Translation.Done)?.text?.takeIf { it.isNotEmpty() } ?: comment.text

/** Collected only while the comment can be seen: the list prepares the next ones ahead. */
@Composable
private fun translationInView(
    groupRef: String,
    row: CommentRow.Item,
    model: CommentsScreenModel,
    listState: LazyListState,
    wanted: Boolean,
): Translation? {
    val comment = row.comment
    var translation by remember(groupRef, comment.id, comment.rev) {
        mutableStateOf(model.lastTranslation(groupRef, comment))
    }
    val inView by remember(row.key, listState) {
        derivedStateOf { listState.layoutInfo.visibleItemsInfo.any { it.key == row.key } }
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(groupRef, comment.id, comment.rev, inView && wanted) {
        if (inView && wanted) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                model.translation(groupRef, comment).collect { translation = it }
            }
        }
    }
    return translation
}

@Composable
private fun CommentHeader(comment: Comment) {
    Text(
        text = comment.author.ifBlank { stringResource(KMR.strings.comments_no_name) },
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
    )
    val details = listOfNotNull(
        comment.createdAt?.let { relativeDateText(it) },
        comment.likes?.let { stringResource(KMR.strings.comments_likes, formatCount(it)) },
        comment.score?.takeIf { it.isFinite() }?.let { stringResource(KMR.strings.comments_score, it.roundToInt()) },
        when (comment.recommendation) {
            Comment.Recommendation.YES -> stringResource(KMR.strings.comments_recommended)
            Comment.Recommendation.MIXED -> stringResource(KMR.strings.comments_mixed)
            Comment.Recommendation.NO -> stringResource(KMR.strings.comments_not_recommended)
            null -> null
        },
    )
    if (details.isEmpty()) return
    FlowRow(horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.medium)) {
        details.forEach {
            Text(
                text = it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

internal fun formatCount(count: Int): String = NumberFormat.getIntegerInstance().format(count)

private const val MAX_INDENT = 2
