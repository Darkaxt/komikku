package eu.kanade.presentation.comments

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.components.relativeDateText
import eu.kanade.tachiyomi.data.comments.CommentsSubject
import eu.kanade.tachiyomi.data.comments.Episode
import eu.kanade.tachiyomi.data.comments.Release
import tachiyomi.i18n.kmk.KMR
import tachiyomi.presentation.core.components.ScrollbarLazyColumn
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource

/** All chapters of the title. On a merged title each with the title it comes from. */
@Composable
internal fun ChapterList(
    state: CommentsUiState,
    onChoose: (ChapterChoice) -> Unit,
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier,
) {
    val current = (state.subject as? CommentsSubject.Chapter)?.chapter?.id
    val merged = remember(state.chapters) { state.chapters.distinctBy { it.manga.id }.size > 1 }
    val listState = rememberLazyListState(
        initialFirstVisibleItemIndex = state.chapters.indexOfFirst { it.chapter.id == current }.coerceAtLeast(0),
    )
    ScrollbarLazyColumn(modifier, listState, contentPadding.plusSides(MaterialTheme.padding.medium)) {
        items(state.chapters, key = { it.chapter.id }) { choice ->
            ChoiceRow(
                title = choice.chapter.name,
                details = listOfNotNull(
                    choice.manga.title.takeIf { merged },
                    choice.chapter.scanlator?.takeIf { it.isNotBlank() },
                ),
                current = choice.chapter.id == current,
                onClick = { onChoose(choice) },
            )
        }
    }
}

/** Where the site has several releases of a chapter, first these, then the episodes of the chosen one. */
@Composable
internal fun EpisodeList(model: CommentsScreenModel, contentPadding: PaddingValues, modifier: Modifier = Modifier) {
    val picker by model.picker.state.collectAsState()
    val state = picker ?: return
    if (state.choosesRelease) {
        ReleaseList(state.releases, model.picker::chooseRelease, contentPadding, modifier)
    } else if (state.episodes.isEmpty()) {
        Column(modifier.padding(contentPadding.plusSides(MaterialTheme.padding.medium))) {
            when {
                state.loading != null -> Waiting()
                state.failed != null -> Message(stringResource(KMR.strings.comments_site_unreachable, state.siteName)) {
                    TryAgain { model.picker.loadMore(EpisodePart.FIRST, again = true) }
                }
                else -> Message(stringResource(KMR.strings.comments_no_episodes, state.siteName))
            }
        }
    } else {
        key(state.release) { Episodes(state, model, contentPadding, modifier) }
    }
}

@Composable
private fun ReleaseList(
    releases: List<Release>,
    onChoose: (Release) -> Unit,
    contentPadding: PaddingValues,
    modifier: Modifier,
) {
    var query by rememberSaveable { mutableStateOf("") }
    val found = remember(releases, query) { releases.filter { it.name.contains(query.trim(), ignoreCase = true) } }
    ScrollbarLazyColumn(modifier, contentPadding = contentPadding.plusSides(MaterialTheme.padding.medium)) {
        item(key = "search") {
            Text(stringResource(KMR.strings.comments_choose_release), style = MaterialTheme.typography.bodyMedium)
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                label = { Text(stringResource(KMR.strings.comments_search_release)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(vertical = MaterialTheme.padding.small),
            )
        }
        items(found, key = { "release/${it.name}" }) { release ->
            ChoiceRow(
                title = release.name,
                details = listOf(stringResource(KMR.strings.comments_release_chapters, formatCount(release.count))),
                current = false,
                onClick = { onChoose(release) },
            )
        }
        if (found.isEmpty()) {
            item(key = "nothing") { Message(stringResource(KMR.strings.comments_no_release_found)) }
        }
    }
}

@Composable
private fun Episodes(
    state: EpisodePickerState,
    model: CommentsScreenModel,
    contentPadding: PaddingValues,
    modifier: Modifier,
) {
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = (state.nearest - 1).coerceAtLeast(0))
    ScrollbarLazyColumn(modifier, listState, contentPadding.plusSides(MaterialTheme.padding.medium)) {
        // Without a line for "loading" at the top: it would move the episodes when it comes and goes
        if (state.failed == EpisodePart.EARLIER) {
            item(key = "earlier") { MoreFailed { model.picker.loadMore(EpisodePart.EARLIER, again = true) } }
        }
        // By the place in the site's list, as numbers and names repeat
        itemsIndexed(state.episodes, key = { index, _ -> state.start + index }) { _, episode ->
            ChoiceRow(
                title = episodeName(episode),
                details = listOfNotNull(episode.releasedAt?.let { relativeDateText(it) }),
                current = false,
                onClick = { model.pick(episode) },
            )
        }
        if (state.failed == EpisodePart.LATER) {
            item(key = "later") { MoreFailed { model.picker.loadMore(EpisodePart.LATER, again = true) } }
        } else if (state.hasLater) {
            item(key = "later") { Waiting() }
        }
    }
    LaunchedEffect(state.start, state.episodes.size, state.loading, state.failed) {
        if (state.loading != null || state.failed != null) return@LaunchedEffect
        snapshotFlow { listState.layoutInfo.visibleItemsInfo }.collect { visible ->
            val first = visible.firstOrNull()?.index ?: return@collect
            if (visible.last().index >= state.episodes.size - LOAD_AHEAD) {
                model.picker.loadMore(EpisodePart.LATER)
            }
            if (first < LOAD_AHEAD) model.picker.loadMore(EpisodePart.EARLIER)
        }
    }
}

@Composable
private fun MoreFailed(onTryAgain: () -> Unit) =
    Message(stringResource(KMR.strings.comments_more_episodes_failed)) { TryAgain(onTryAgain) }

/** The number only where the name doesn't have it. */
internal fun episodeName(episode: Episode): String {
    val number = episode.number?.let { if (it % 1.0 == 0.0) it.toLong().toString() else it.toString() }
    return when {
        number == null -> episode.name
        episode.name.isBlank() -> number
        Regex("(?<![\\d.])0*${Regex.escape(number)}(?![\\d]|\\.\\d)").containsMatchIn(episode.name) -> episode.name
        else -> "$number · ${episode.name}"
    }
}

@Composable
private fun ChoiceRow(title: String, details: List<String>, current: Boolean, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .semantics { if (current) selected = true }
            .clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = 56.dp)
            .padding(vertical = MaterialTheme.padding.small),
        verticalArrangement = Arrangement.Center,
    ) {
        Text(title, style = MaterialTheme.typography.bodyLarge)
        val shown = if (current) details + stringResource(KMR.strings.comments_shown_now) else details
        if (shown.isNotEmpty()) {
            Text(
                text = shown.joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private const val LOAD_AHEAD = 5
