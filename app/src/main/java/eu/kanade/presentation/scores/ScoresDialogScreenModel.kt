package eu.kanade.presentation.scores

import cafe.adriel.voyager.core.model.StateScreenModel
import cafe.adriel.voyager.core.model.screenModelScope
import eu.kanade.tachiyomi.data.scores.ChipPosition
import eu.kanade.tachiyomi.data.scores.RatedCoverUrlBuilder
import eu.kanade.tachiyomi.data.scores.ScoreEntry
import eu.kanade.tachiyomi.data.scores.ScoreOverride
import eu.kanade.tachiyomi.data.scores.ScoreOverridesStore
import eu.kanade.tachiyomi.data.scores.ScoreSearchResult
import eu.kanade.tachiyomi.data.scores.ScoreSite
import eu.kanade.tachiyomi.data.scores.ScoreStatus
import eu.kanade.tachiyomi.data.scores.ScoresException
import eu.kanade.tachiyomi.data.scores.ScoresPreferences
import eu.kanade.tachiyomi.data.scores.ScoresRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.model.Manga
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

sealed interface ScoresDetailState {
    data object Loading : ScoresDetailState
    data class Matched(val entry: ScoreEntry) : ScoresDetailState
    data class Unrated(val entry: ScoreEntry) : ScoresDetailState
    data object Suppressed : ScoresDetailState
    data object NothingFound : ScoresDetailState
    data object LinkedEntryNotFound : ScoresDetailState
    data object ServerUnreachable : ScoresDetailState
    data object WrongKey : ScoresDetailState
}

sealed interface ScoresSearchState {
    data object Idle : ScoresSearchState
    data object Loading : ScoresSearchState
    data class Results(val items: List<ScoreSearchResult>) : ScoresSearchState
    data object Empty : ScoresSearchState
    data object ServerUnreachable : ScoresSearchState
    data object WrongKey : ScoresSearchState
}

enum class ScoresDialogMode {
    DETAIL,
    SEARCH,
}

data class ScoresDialogUiState(
    val mode: ScoresDialogMode = ScoresDialogMode.DETAIL,
    val detailState: ScoresDetailState = ScoresDetailState.Loading,
    val hasOverride: Boolean = false,
    val searchQuery: String = "",
    val searchState: ScoresSearchState = ScoresSearchState.Idle,
    val enabledSites: List<ScoreSite> = ScoreSite.defaultOrder,
)

class ScoresDialogScreenModel(
    private val mangaId: Long,
    private val sourceId: Long,
    private val mangaUrl: String,
    private val mangaTitle: String,
    private val repository: ScoresRepository = Injekt.get(),
    private val preferences: ScoresPreferences = Injekt.get(),
    private val overridesStore: ScoreOverridesStore = Injekt.get(),
    private val getManga: suspend (Long) -> Manga? = { id -> Injekt.get<GetManga>().await(id) },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : StateScreenModel<ScoresDialogUiState>(
    ScoresDialogUiState(
        hasOverride = overridesStore.get(sourceId, mangaUrl) != null,
        searchQuery = mangaTitle,
        enabledSites = preferences.getEnabledSites().ifEmpty { ScoreSite.defaultOrder },
    ),
) {
    private var detailJob: Job? = null
    private var searchJob: Job? = null
    private var detailSeq: Long = 0L
    private var searchSeq: Long = 0L
    private var searchResultConfiguration: Long? = null

    init {
        loadDetail()
        screenModelScope.launch(ioDispatcher) {
            repository.configurationFlow
                .drop(1)
                .collect {
                    onConfigurationChanged()
                }
        }
    }

    private fun onConfigurationChanged() {
        if (searchResultConfiguration != null) {
            searchResultConfiguration = -1L
        }
        if (state.value.mode == ScoresDialogMode.SEARCH) {
            submitSearch()
        } else {
            searchJob?.cancel()
            searchSeq++
            mutableState.update { it.copy(searchState = ScoresSearchState.Idle) }
        }
        loadDetail()
    }

    fun loadDetail() {
        detailJob?.cancel()
        val seq = ++detailSeq

        val currentOverride = overridesStore.get(sourceId, mangaUrl)
        val hasOverride = currentOverride != null
        if (currentOverride is ScoreOverride.Suppress) {
            mutableState.update {
                it.copy(
                    detailState = ScoresDetailState.Suppressed,
                    hasOverride = true,
                    enabledSites = preferences.getEnabledSites().ifEmpty { ScoreSite.defaultOrder },
                )
            }
            return
        }

        mutableState.update {
            it.copy(
                detailState = ScoresDetailState.Loading,
                hasOverride = hasOverride,
                enabledSites = preferences.getEnabledSites().ifEmpty { ScoreSite.defaultOrder },
            )
        }

        detailJob = screenModelScope.launch(ioDispatcher) {
            runDetailLookup(seq)
        }
    }

    private suspend fun runDetailLookup(seq: Long) {
        val config = repository.configuration()
        val resultState = try {
            val manga = getManga(mangaId)
            if (manga == null) {
                ScoresDetailState.NothingFound
            } else {
                when (val outcome = repository.loadForDialog(manga)) {
                    is ScoresRepository.DialogLookupResult.Entry -> {
                        when (outcome.entry.status) {
                            ScoreStatus.MATCHED -> ScoresDetailState.Matched(outcome.entry)
                            ScoreStatus.UNRATED -> ScoresDetailState.Unrated(outcome.entry)
                            ScoreStatus.NONE -> ScoresDetailState.NothingFound
                        }
                    }
                    ScoresRepository.DialogLookupResult.NothingFound -> ScoresDetailState.NothingFound
                    ScoresRepository.DialogLookupResult.LinkedEntryNotFound -> ScoresDetailState.LinkedEntryNotFound
                    ScoresRepository.DialogLookupResult.Suppressed -> ScoresDetailState.Suppressed
                    ScoresRepository.DialogLookupResult.WrongKey -> ScoresDetailState.WrongKey
                    ScoresRepository.DialogLookupResult.Unreachable -> ScoresDetailState.ServerUnreachable
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            ScoresDetailState.ServerUnreachable
        }
        if (seq == detailSeq && repository.configuration() == config) {
            mutableState.update { it.copy(detailState = resultState) }
        }
    }

    fun openSearch() {
        mutableState.update {
            it.copy(
                mode = ScoresDialogMode.SEARCH,
                searchQuery = it.searchQuery.ifBlank { mangaTitle },
            )
        }
        submitSearch()
    }

    fun closeSearch() {
        searchJob?.cancel()
        searchSeq++
        mutableState.update { it.copy(mode = ScoresDialogMode.DETAIL) }
    }

    fun updateSearchQuery(query: String) {
        mutableState.update { it.copy(searchQuery = query) }
    }

    fun submitSearch() {
        searchJob?.cancel()
        val seq = ++searchSeq
        searchResultConfiguration = -1L
        val query = state.value.searchQuery.trim()
        if (query.isEmpty()) {
            mutableState.update { it.copy(searchState = ScoresSearchState.Empty) }
            return
        }
        mutableState.update { it.copy(searchState = ScoresSearchState.Loading) }
        searchJob = screenModelScope.launch(ioDispatcher) {
            val config = repository.configuration()
            val nextState = try {
                val results = repository.search(query)
                if (results.isEmpty()) {
                    ScoresSearchState.Empty
                } else {
                    ScoresSearchState.Results(results)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: ScoresException) {
                if (e.isAuthError) {
                    ScoresSearchState.WrongKey
                } else {
                    ScoresSearchState.ServerUnreachable
                }
            } catch (_: Throwable) {
                ScoresSearchState.ServerUnreachable
            }
            if (seq == searchSeq && repository.configuration() == config) {
                searchResultConfiguration = if (nextState is ScoresSearchState.Results) config else -1L
                mutableState.update { it.copy(searchState = nextState) }
            }
        }
    }

    fun linkEntry(result: ScoreSearchResult) {
        // Results returned under an older server configuration cannot be linked, also when the tap on one comes just
        // after the new server's results replaced them.
        val currentConfig = repository.configuration()
        if (searchResultConfiguration != null && searchResultConfiguration != currentConfig) return
        if (state.value.mode == ScoresDialogMode.SEARCH) {
            val shown = (state.value.searchState as? ScoresSearchState.Results)?.items.orEmpty()
            if (searchResultConfiguration != currentConfig || result !in shown) return
        }
        searchJob?.cancel()
        searchSeq++
        detailJob?.cancel()
        val seq = ++detailSeq
        mutableState.update {
            it.copy(
                mode = ScoresDialogMode.DETAIL,
                detailState = ScoresDetailState.Loading,
                hasOverride = true,
                enabledSites = preferences.getEnabledSites().ifEmpty { ScoreSite.defaultOrder },
            )
        }
        // UNDISPATCHED submits the correction to repository.scope before suspending, so closing
        // the dialog immediately after a tap never loses the correction.
        detailJob = screenModelScope.launch(ioDispatcher, start = CoroutineStart.UNDISPATCHED) {
            repository.link(sourceId, mangaUrl, result.id)
            if (seq == detailSeq) {
                runDetailLookup(seq)
            }
        }
    }

    fun suppressScores() {
        searchJob?.cancel()
        searchSeq++
        detailJob?.cancel()
        detailSeq++
        mutableState.update {
            it.copy(
                mode = ScoresDialogMode.DETAIL,
                detailState = ScoresDetailState.Suppressed,
                hasOverride = true,
                enabledSites = preferences.getEnabledSites().ifEmpty { ScoreSite.defaultOrder },
            )
        }
        detailJob = screenModelScope.launch(ioDispatcher, start = CoroutineStart.UNDISPATCHED) {
            repository.suppress(sourceId, mangaUrl)
        }
    }

    fun backToAutomatic() {
        searchJob?.cancel()
        searchSeq++
        detailJob?.cancel()
        val seq = ++detailSeq
        mutableState.update {
            it.copy(
                mode = ScoresDialogMode.DETAIL,
                detailState = ScoresDetailState.Loading,
                hasOverride = false,
                enabledSites = preferences.getEnabledSites().ifEmpty { ScoreSite.defaultOrder },
            )
        }
        detailJob = screenModelScope.launch(ioDispatcher, start = CoroutineStart.UNDISPATCHED) {
            repository.automatic(sourceId, mangaUrl)
            if (seq == detailSeq) {
                runDetailLookup(seq)
            }
        }
    }

    fun coverUrlFor(
        mangabakaId: Long,
        coverVersion: String?,
        widthDp: Float = 96f,
        widthPx: Int = 384,
    ): String? = RatedCoverUrlBuilder.buildForId(
        mangabakaId = mangabakaId,
        coverVersion = coverVersion,
        aspect = 2f / 3f,
        widthPx = widthPx,
        widthDp = widthDp,
        chipPosition = ChipPosition.BOTTOM,
        preferences = preferences,
        requireActive = false,
    )
}
