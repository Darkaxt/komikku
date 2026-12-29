package eu.kanade.presentation.scores

import cafe.adriel.voyager.core.model.StateScreenModel
import cafe.adriel.voyager.core.model.screenModelScope
import eu.kanade.tachiyomi.data.scores.ChipPosition
import eu.kanade.tachiyomi.data.scores.ScoreEntry
import eu.kanade.tachiyomi.data.scores.ScoreOverridesStore
import eu.kanade.tachiyomi.data.scores.ScoreSearchResult
import eu.kanade.tachiyomi.data.scores.ScoreSite
import eu.kanade.tachiyomi.data.scores.ScoreStatus
import eu.kanade.tachiyomi.data.scores.ScoresClient
import eu.kanade.tachiyomi.data.scores.ScoresException
import eu.kanade.tachiyomi.data.scores.ScoresPreferences
import eu.kanade.tachiyomi.data.scores.ScoresRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.model.Manga
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.Locale

sealed interface ScoresDetailState {
    data object Loading : ScoresDetailState
    data class Matched(val entry: ScoreEntry) : ScoresDetailState
    data class Unrated(val entry: ScoreEntry) : ScoresDetailState
    data object Suppressed : ScoresDetailState
    data object NothingFound : ScoresDetailState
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

fun buildScoresDialogCoverUrl(
    mangabakaId: Long,
    coverVersion: String?,
    preferences: ScoresPreferences,
    widthPx: Int = 384,
    aspect: Float = 2f / 3f,
): String? {
    val base = ScoresClient.normalizeAddress(preferences.serverAddress.get()) ?: return null
    val baseHttp = base.toHttpUrlOrNull() ?: return null
    val enabledSites = preferences.getEnabledSites().ifEmpty { ScoreSite.defaultOrder }
    val builder = baseHttp.newBuilder()
        .addPathSegment("-")
        .addPathSegment("mangabaka")
        .addPathSegment("rating-order")
        .addPathSegment("$mangabakaId.jpg")
        .addQueryParameter("order", enabledSites.joinToString(",") { it.id })
        .addQueryParameter("maxRatings", "2")
        .addQueryParameter("theme", preferences.getTheme().id)
        .addQueryParameter("ratingBarPos", ChipPosition.BOTTOM.paramValue)
        .addQueryParameter("aspect", String.format(Locale.US, "%.3f", aspect))
        .addQueryParameter("width", widthPx.coerceAtLeast(1).toString())
        .addQueryParameter("fallback", "true")
    coverVersion?.takeIf { it.isNotBlank() }?.let {
        builder.addQueryParameter("v", it)
    }
    return builder.build().toString()
}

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
    init {
        loadDetail()
    }

    fun loadDetail() {
        val currentOverride = overridesStore.get(sourceId, mangaUrl)
        val hasOverride = currentOverride != null
        if (currentOverride is eu.kanade.tachiyomi.data.scores.ScoreOverride.Suppress) {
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

        screenModelScope.launch(ioDispatcher) {
            try {
                val manga = getManga(mangaId)
                if (manga == null) {
                    mutableState.update { it.copy(detailState = ScoresDetailState.NothingFound) }
                    return@launch
                }
                val entry = repository.refresh(manga)
                if (entry == null) {
                    // Check if credentials are wrong or server unreachable
                    val valid = try {
                        repository.testConnection()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        null
                    }
                    val errorState = when (valid) {
                        false -> ScoresDetailState.WrongKey
                        null -> ScoresDetailState.ServerUnreachable
                        true -> ScoresDetailState.NothingFound
                    }
                    mutableState.update { it.copy(detailState = errorState) }
                } else {
                    val detail = when (entry.status) {
                        ScoreStatus.MATCHED -> ScoresDetailState.Matched(entry)
                        ScoreStatus.UNRATED -> ScoresDetailState.Unrated(entry)
                        ScoreStatus.NONE -> ScoresDetailState.NothingFound
                    }
                    mutableState.update { it.copy(detailState = detail) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: ScoresException) {
                val errorState = if (e.isAuthError) {
                    ScoresDetailState.WrongKey
                } else {
                    ScoresDetailState.ServerUnreachable
                }
                mutableState.update { it.copy(detailState = errorState) }
            } catch (_: Throwable) {
                mutableState.update { it.copy(detailState = ScoresDetailState.ServerUnreachable) }
            }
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
        mutableState.update { it.copy(mode = ScoresDialogMode.DETAIL) }
    }

    fun updateSearchQuery(query: String) {
        mutableState.update { it.copy(searchQuery = query) }
    }

    fun submitSearch() {
        val query = state.value.searchQuery.trim()
        if (query.isEmpty()) {
            mutableState.update { it.copy(searchState = ScoresSearchState.Empty) }
            return
        }
        mutableState.update { it.copy(searchState = ScoresSearchState.Loading) }
        screenModelScope.launch(ioDispatcher) {
            try {
                val results = repository.search(query)
                mutableState.update {
                    it.copy(
                        searchState = if (results.isEmpty()) {
                            ScoresSearchState.Empty
                        } else {
                            ScoresSearchState.Results(results)
                        },
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: ScoresException) {
                val err = if (e.isAuthError) {
                    ScoresSearchState.WrongKey
                } else {
                    ScoresSearchState.ServerUnreachable
                }
                mutableState.update { it.copy(searchState = err) }
            } catch (_: Throwable) {
                mutableState.update { it.copy(searchState = ScoresSearchState.ServerUnreachable) }
            }
        }
    }

    fun linkEntry(result: ScoreSearchResult) {
        repository.link(sourceId, mangaUrl, result.id)
        mutableState.update {
            it.copy(
                mode = ScoresDialogMode.DETAIL,
                hasOverride = true,
            )
        }
        loadDetail()
    }

    fun suppressScores() {
        repository.suppress(sourceId, mangaUrl)
        mutableState.update {
            it.copy(
                mode = ScoresDialogMode.DETAIL,
                detailState = ScoresDetailState.Suppressed,
                hasOverride = true,
            )
        }
    }

    fun backToAutomatic() {
        repository.automatic(sourceId, mangaUrl)
        mutableState.update {
            it.copy(
                mode = ScoresDialogMode.DETAIL,
                hasOverride = false,
            )
        }
        loadDetail()
    }

    fun coverUrlFor(mangabakaId: Long, coverVersion: String?): String? =
        buildScoresDialogCoverUrl(
            mangabakaId = mangabakaId,
            coverVersion = coverVersion,
            preferences = preferences,
        )
}
