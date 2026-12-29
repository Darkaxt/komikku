package eu.kanade.presentation.scores

import eu.kanade.tachiyomi.data.scores.ScoreEntry
import eu.kanade.tachiyomi.data.scores.ScoreKey
import eu.kanade.tachiyomi.data.scores.ScorePlacement
import eu.kanade.tachiyomi.data.scores.ScoresPreferences
import eu.kanade.tachiyomi.data.scores.ScoresRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import tachiyomi.domain.manga.model.Manga

/**
 * Coordinates title-page score observation and once-per-open refresh.
 * Lives inside [eu.kanade.tachiyomi.ui.manga.MangaScreenModel] so it survives configuration changes.
 */
class TitlePageScoresController(
    private val repository: ScoresRepository,
    private val preferences: ScoresPreferences,
) {
    private var refreshedOnce = false

    fun shouldRefreshOnOpen(): Boolean {
        if (!preferences.isActive()) return false
        return preferences.showOnTitlePage.get() ||
            preferences.showInBrowse.get() ||
            preferences.showInSearchAndFeeds.get() ||
            preferences.showInRecommendations.get() ||
            preferences.showInLibrary.get()
    }

    suspend fun cachedTitlePageScore(manga: Manga): ScoreEntry? {
        if (!preferences.isEnabledFor(ScorePlacement.TITLE_PAGE)) return null
        return try {
            repository.cachedEntry(manga)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
    }

    /** What the page shows until [observeTitlePage] says more. Right from the start after [cachedTitlePageScore]. */
    fun rememberedTitlePageScore(manga: Manga): ScoreEntry? {
        if (!preferences.isEnabledFor(ScorePlacement.TITLE_PAGE)) return null
        return repository.rememberedEntry(ScoreKey(manga.source, manga.url))
    }

    fun observeTitlePage(manga: Manga): Flow<ScoreEntry?> {
        if (!preferences.isEnabledFor(ScorePlacement.TITLE_PAGE)) {
            return flowOf(null)
        }
        return repository.observe(manga)
    }

    suspend fun refreshOnceOnOpen(manga: Manga): Boolean {
        if (refreshedOnce) return false
        if (!shouldRefreshOnOpen()) return false
        refreshedOnce = true
        repository.refresh(manga)
        return true
    }

    suspend fun refreshOnPullToRefresh(manga: Manga): Boolean {
        if (!shouldRefreshOnOpen()) return false
        repository.refresh(manga)
        return true
    }
}
