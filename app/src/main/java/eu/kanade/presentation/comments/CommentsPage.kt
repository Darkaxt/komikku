package eu.kanade.presentation.comments

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import eu.kanade.tachiyomi.data.comments.CommentSite
import eu.kanade.tachiyomi.data.comments.CommentsState
import kotlinx.coroutines.flow.first
import tachiyomi.i18n.kmk.KMR
import tachiyomi.presentation.core.components.ScrollbarLazyColumn
import tachiyomi.presentation.core.components.material.PullRefresh
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource

/** The same for the full page and the sheet: comments, choice of a chapter, choice of an episode. */
@Composable
internal fun CommentsPage(
    state: CommentsUiState,
    sites: List<CommentSite>,
    model: CommentsScreenModel,
    onOpenUrl: (String) -> Unit,
    contentPadding: PaddingValues,
    pullToRefresh: Boolean,
    modifier: Modifier = Modifier,
) {
    // Kept here, so that the place in the comments is still there after choosing a chapter or an episode was left
    val listState = key(state.subject.placeKey(), state.selected) {
        rememberSaveable(saver = LazyListState.Saver) { LazyListState(0, 0) }
    }
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        val width = Modifier.widthIn(max = 840.dp).fillMaxSize()
        when (state.view) {
            CommentsView.COMMENTS -> PullRefresh(
                refreshing = state.refreshing,
                enabled = pullToRefresh,
                onRefresh = model::refresh,
                modifier = width,
                indicatorPadding = contentPadding,
            ) {
                CommentsListContent(
                    state = state,
                    chapterSites = sites.any { it.perChapter && it.enabled },
                    model = model,
                    listState = listState,
                    onOpenUrl = onOpenUrl,
                    contentPadding = contentPadding,
                )
            }
            CommentsView.CHAPTERS -> ChapterList(state, model::showChapter, contentPadding, width)
            CommentsView.EPISODES -> EpisodeList(model, contentPadding, width)
        }
    }
}

@Composable
private fun CommentsListContent(
    state: CommentsUiState,
    chapterSites: Boolean,
    model: CommentsScreenModel,
    listState: LazyListState,
    onOpenUrl: (String) -> Unit,
    contentPadding: PaddingValues,
) {
    val group = state.group
    val list = group?.let(state::listOf)
    val rows = remember(group?.ref, list) {
        if (group == null || list == null) emptyList() else rowsOf(group.ref, list)
    }

    ScrollbarLazyColumn(
        modifier = Modifier.fillMaxSize(),
        state = listState,
        contentPadding = contentPadding.plusSides(MaterialTheme.padding.medium),
    ) {
        item(key = HEAD, contentType = HEAD) {
            SteadyContent(headOf(state, chapterSites), listState, HEAD) { CommentsHead(it, model, onOpenUrl) }
        }
        if (group == null) {
            val phase = state.comments.phase
            if (phase == CommentsState.Phase.LOADING || phase == CommentsState.Phase.PARTIAL) {
                item(key = END) { Waiting() }
            }
            return@ScrollbarLazyColumn
        }
        items(rows, key = { it.key }, contentType = { it::class }) { row ->
            when (row) {
                is CommentRow.Item -> {
                    if (row.depth == 0) HorizontalDivider()
                    CommentItem(group.ref, row, state, model, listState, onOpenUrl)
                }
                is CommentRow.RepliesEnd -> RepliesEnd(row, model)
            }
        }
        if (list != null && (list.loading || list.failed || list.next != null)) {
            item(key = END) {
                if (list.failed) {
                    Message(stringResource(KMR.strings.comments_more_failed)) {
                        TryAgain { model.loadMore(again = true) }
                    }
                } else {
                    Waiting()
                }
            }
        }
    }

    if (list?.next != null && !list.loading && !list.failed) {
        val count by rememberUpdatedState(rows.size)
        LaunchedEffect(group.ref, list.next) {
            snapshotFlow { listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0 }
                .first { it >= count - LOAD_AHEAD }
            model.loadMore()
        }
    }
}

@Composable
private fun RepliesEnd(row: CommentRow.RepliesEnd, model: CommentsScreenModel) {
    Box(Modifier.padding(start = 16.dp * row.depth.coerceAtMost(2))) {
        when {
            row.loading -> Waiting()
            row.failed -> Message(stringResource(KMR.strings.comments_more_failed)) {
                TryAgain { model.loadMoreReplies(row.parent) }
            }
            else -> TextButton(onClick = { model.loadMoreReplies(row.parent) }) {
                Text(stringResource(KMR.strings.comments_more_replies))
            }
        }
    }
}

@Composable
internal fun Waiting(modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().heightIn(min = 64.dp), contentAlignment = Alignment.Center) {
        CircularProgressIndicator()
    }
}

@Composable
internal fun rememberSites(model: CommentsScreenModel): List<CommentSite> {
    val sites by model.sites.collectAsState()
    return sites
}

/** This padding with [side] more at both sides. */
@Composable
internal fun PaddingValues.plusSides(side: Dp): PaddingValues {
    val direction = LocalLayoutDirection.current
    return PaddingValues(
        start = calculateStartPadding(direction) + side,
        top = calculateTopPadding() + MaterialTheme.padding.small,
        end = calculateEndPadding(direction) + side,
        bottom = calculateBottomPadding() + MaterialTheme.padding.medium,
    )
}

private const val HEAD = "head"
private const val END = "end"
private const val LOAD_AHEAD = 3
