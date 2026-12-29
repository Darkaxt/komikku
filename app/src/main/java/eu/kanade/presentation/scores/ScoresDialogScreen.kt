package eu.kanade.presentation.scores

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cafe.adriel.voyager.core.model.rememberScreenModel
import cafe.adriel.voyager.core.screen.Screen
import coil3.compose.AsyncImage
import eu.kanade.tachiyomi.data.scores.RatedCoverModel
import eu.kanade.tachiyomi.data.scores.ScoreEntry
import eu.kanade.tachiyomi.data.scores.ScoreSearchResult
import eu.kanade.tachiyomi.data.scores.ScoreSite
import eu.kanade.tachiyomi.util.system.openInBrowser
import tachiyomi.i18n.MR
import tachiyomi.i18n.kmk.KMR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource
import java.util.Locale
import kotlin.math.roundToInt

data class ScoresDialogScreen(
    val mangaId: Long,
    val sourceId: Long,
    val mangaUrl: String,
    val mangaTitle: String,
) : Screen {
    @Composable
    override fun Content() {
        val context = LocalContext.current
        val screenModel = rememberScreenModel {
            ScoresDialogScreenModel(
                mangaId = mangaId,
                sourceId = sourceId,
                mangaUrl = mangaUrl,
                mangaTitle = mangaTitle,
            )
        }
        val state by screenModel.state.collectAsState()

        ScoresDialogContent(
            state = state,
            coverModelProvider = { id, coverVersion, widthDp ->
                screenModel.coverUrlFor(id, coverVersion, widthDp)?.let { RatedCoverModel(it) }
            },
            onOpenUrl = { url -> context.openInBrowser(url) },
            onTryAgain = screenModel::loadDetail,
            onChooseAnother = screenModel::openSearch,
            onNoScores = screenModel::suppressScores,
            onBackToAutomatic = screenModel::backToAutomatic,
            onSearchQueryChange = screenModel::updateSearchQuery,
            onSubmitSearch = screenModel::submitSearch,
            onSelectSearchResult = screenModel::linkEntry,
            onCloseSearch = screenModel::closeSearch,
        )
    }
}

@Composable
fun ScoresDialogContent(
    state: ScoresDialogUiState,
    coverModelProvider: (mangabakaId: Long, coverVersion: String?, widthDp: Float) -> Any?,
    onOpenUrl: (String) -> Unit,
    onTryAgain: () -> Unit,
    onChooseAnother: () -> Unit,
    onNoScores: () -> Unit,
    onBackToAutomatic: () -> Unit,
    onSearchQueryChange: (String) -> Unit,
    onSubmitSearch: () -> Unit,
    onSelectSearchResult: (ScoreSearchResult) -> Unit,
    onCloseSearch: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BackHandler(enabled = state.mode == ScoresDialogMode.SEARCH) {
        onCloseSearch()
    }
    when (state.mode) {
        ScoresDialogMode.DETAIL -> ScoresDetailContent(
            state = state,
            coverModelProvider = coverModelProvider,
            onOpenUrl = onOpenUrl,
            onTryAgain = onTryAgain,
            onChooseAnother = onChooseAnother,
            onNoScores = onNoScores,
            onBackToAutomatic = onBackToAutomatic,
            modifier = modifier,
        )
        ScoresDialogMode.SEARCH -> ScoresSearchContent(
            query = state.searchQuery,
            searchState = state.searchState,
            coverModelProvider = coverModelProvider,
            onQueryChange = onSearchQueryChange,
            onSubmit = onSubmitSearch,
            onSelectResult = onSelectSearchResult,
            onBack = onCloseSearch,
            modifier = modifier,
        )
    }
}

@Composable
private fun ScoresDetailContent(
    state: ScoresDialogUiState,
    coverModelProvider: (mangabakaId: Long, coverVersion: String?, widthDp: Float) -> Any?,
    onOpenUrl: (String) -> Unit,
    onTryAgain: () -> Unit,
    onChooseAnother: () -> Unit,
    onNoScores: () -> Unit,
    onBackToAutomatic: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(MaterialTheme.padding.medium),
        verticalArrangement = Arrangement.spacedBy(MaterialTheme.padding.medium),
    ) {
        Text(
            text = stringResource(KMR.strings.scores_title),
            style = MaterialTheme.typography.titleLarge,
        )

        when (val detail = state.detailState) {
            ScoresDetailState.Loading -> {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 32.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator()
                }
            }
            is ScoresDetailState.Matched -> {
                MatchedEntryCard(
                    entry = detail.entry,
                    enabledSites = state.enabledSites,
                    coverModel = detail.entry.id?.let { coverModelProvider(it, detail.entry.cover, 96f) },
                    onOpenUrl = onOpenUrl,
                )
            }
            is ScoresDetailState.Unrated -> {
                MatchedEntryCard(
                    entry = detail.entry,
                    enabledSites = state.enabledSites,
                    coverModel = detail.entry.id?.let { coverModelProvider(it, detail.entry.cover, 96f) },
                    onOpenUrl = onOpenUrl,
                )
                Text(
                    text = stringResource(KMR.strings.scores_unrated_message),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            ScoresDetailState.Suppressed -> {
                Text(
                    text = stringResource(KMR.strings.scores_suppressed_message),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            ScoresDetailState.NothingFound -> {
                StatusMessageWithRetry(
                    message = stringResource(KMR.strings.scores_nothing_found),
                    onTryAgain = onTryAgain,
                )
            }
            ScoresDetailState.LinkedEntryNotFound -> {
                StatusMessageWithRetry(
                    message = stringResource(KMR.strings.scores_linked_entry_not_found),
                    onTryAgain = onTryAgain,
                )
            }
            ScoresDetailState.ServerUnreachable -> {
                StatusMessageWithRetry(
                    message = stringResource(KMR.strings.scores_server_unreachable),
                    onTryAgain = onTryAgain,
                )
            }
            ScoresDetailState.WrongKey -> {
                StatusMessageWithRetry(
                    message = stringResource(KMR.strings.scores_wrong_key),
                    onTryAgain = onTryAgain,
                )
            }
        }

        HorizontalDivider()

        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
        ) {
            Button(
                onClick = onChooseAnother,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(text = stringResource(KMR.strings.scores_choose_another_entry))
            }
            if (state.detailState !is ScoresDetailState.Suppressed) {
                OutlinedButton(
                    onClick = onNoScores,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(text = stringResource(KMR.strings.scores_no_scores_for_title))
                }
            }
            if (state.hasOverride) {
                TextButton(
                    onClick = onBackToAutomatic,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(text = stringResource(KMR.strings.scores_back_to_automatic))
                }
            }
        }
    }
}

@Composable
private fun MatchedEntryCard(
    entry: ScoreEntry,
    enabledSites: List<ScoreSite>,
    coverModel: Any?,
    onOpenUrl: (String) -> Unit,
) {
    val entryId = entry.id
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.medium),
        verticalAlignment = Alignment.Top,
    ) {
        if (coverModel != null) {
            AsyncImage(
                model = coverModel,
                contentDescription = entry.title,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .width(96.dp)
                    .aspectRatio(2f / 3f)
                    .clip(RoundedCornerShape(8.dp)),
            )
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = entry.title.orEmpty(),
                style = MaterialTheme.typography.titleMedium,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
            val meta = listOfNotNull(
                entry.type?.replaceFirstChar { it.titlecase(Locale.getDefault()) },
                entry.year?.toString(),
            ).joinToString(" · ")
            if (meta.isNotEmpty()) {
                Text(
                    text = meta,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            entry.score?.let { combined ->
                Text(
                    text = stringResource(KMR.strings.scores_combined_score, "${combined.roundToInt()}%"),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            if (entryId != null) {
                TextButton(
                    onClick = { onOpenUrl("https://mangabaka.org/$entryId") },
                    contentPadding = PaddingValues(horizontal = 0.dp, vertical = 4.dp),
                ) {
                    Text(text = stringResource(KMR.strings.scores_open_on_mangabaka))
                    Spacer(modifier = Modifier.width(4.dp))
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.OpenInNew,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
    }

    val bySource = entry.ratings.associateBy { it.source.lowercase(Locale.ROOT) }
    val orderedSites = (enabledSites + ScoreSite.defaultOrder).distinct()
    val displayRatings = orderedSites.mapNotNull { site ->
        bySource[site.id]?.let { site to it }
    }
    if (displayRatings.isNotEmpty()) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            for ((site, rating) in displayRatings) {
                val url = rating.url?.takeIf { it.isNotBlank() }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .then(
                            if (url != null) {
                                Modifier.clickable { onOpenUrl(url) }
                            } else {
                                Modifier
                            },
                        )
                        .padding(horizontal = 8.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    ScoreSiteLogo(
                        site = site,
                        modifier = Modifier.size(20.dp),
                    )
                    Text(
                        text = site.displayName,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = rating.formatOwnScale(),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (url != null) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Outlined.OpenInNew,
                            contentDescription = stringResource(KMR.strings.scores_open_on_site, site.displayName),
                            modifier = Modifier.size(16.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusMessageWithRetry(
    message: String,
    onTryAgain: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
    ) {
        Text(
            text = message,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OutlinedButton(onClick = onTryAgain) {
            Text(text = stringResource(KMR.strings.scores_try_again))
        }
    }
}

@Composable
private fun ScoresSearchContent(
    query: String,
    searchState: ScoresSearchState,
    coverModelProvider: (mangabakaId: Long, coverVersion: String?, widthDp: Float) -> Any?,
    onQueryChange: (String) -> Unit,
    onSubmit: () -> Unit,
    onSelectResult: (ScoreSearchResult) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            Column {
                TopAppBar(
                    navigationIcon = {
                        IconButton(onClick = onBack) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                                contentDescription = stringResource(MR.strings.action_close),
                            )
                        }
                    },
                    title = {
                        Text(text = stringResource(KMR.strings.scores_choose_another_entry))
                    },
                )
                OutlinedTextField(
                    value = query,
                    onValueChange = onQueryChange,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = MaterialTheme.padding.medium, vertical = MaterialTheme.padding.small),
                    placeholder = { Text(text = stringResource(KMR.strings.scores_search_hint)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { onSubmit() }),
                    trailingIcon = {
                        Row {
                            if (query.isNotEmpty()) {
                                IconButton(onClick = { onQueryChange("") }) {
                                    Icon(
                                        imageVector = Icons.Default.Close,
                                        contentDescription = stringResource(KMR.strings.scores_clear_search),
                                    )
                                }
                            }
                            IconButton(onClick = onSubmit) {
                                Icon(
                                    imageVector = Icons.Outlined.Search,
                                    contentDescription = stringResource(KMR.strings.scores_search_hint),
                                )
                            }
                        }
                    },
                )
                HorizontalDivider()
            }
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            when (searchState) {
                ScoresSearchState.Idle -> Unit
                ScoresSearchState.Loading -> {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator()
                    }
                }
                ScoresSearchState.Empty -> {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(MaterialTheme.padding.medium),
                        contentAlignment = Alignment.Center,
                    ) {
                        StatusMessageWithRetry(
                            message = stringResource(KMR.strings.scores_search_no_results),
                            onTryAgain = onSubmit,
                        )
                    }
                }
                ScoresSearchState.ServerUnreachable -> {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(MaterialTheme.padding.medium),
                        contentAlignment = Alignment.Center,
                    ) {
                        StatusMessageWithRetry(
                            message = stringResource(KMR.strings.scores_server_unreachable),
                            onTryAgain = onSubmit,
                        )
                    }
                }
                ScoresSearchState.WrongKey -> {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(MaterialTheme.padding.medium),
                        contentAlignment = Alignment.Center,
                    ) {
                        StatusMessageWithRetry(
                            message = stringResource(KMR.strings.scores_wrong_key),
                            onTryAgain = onSubmit,
                        )
                    }
                }
                is ScoresSearchState.Results -> {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(MaterialTheme.padding.medium),
                        verticalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
                    ) {
                        items(
                            items = searchState.items,
                            key = { it.id },
                        ) { result ->
                            SearchResultRow(
                                result = result,
                                coverModel = coverModelProvider(result.id, result.cover, 56f),
                                onClick = { onSelectResult(result) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SearchResultRow(
    result: ScoreSearchResult,
    coverModel: Any?,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(MaterialTheme.padding.small),
        horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.medium),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (coverModel != null) {
            AsyncImage(
                model = coverModel,
                contentDescription = result.title,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .width(56.dp)
                    .aspectRatio(2f / 3f)
                    .clip(RoundedCornerShape(6.dp)),
            )
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = result.title,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            val meta = listOfNotNull(
                result.type?.replaceFirstChar { it.titlecase(Locale.getDefault()) },
                result.year?.toString(),
                result.score?.let { "${it.roundToInt()}%" },
            ).joinToString(" · ")
            if (meta.isNotEmpty()) {
                Text(
                    text = meta,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
