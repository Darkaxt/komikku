package eu.kanade.presentation.scores

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import eu.kanade.domain.manga.model.hasCustomCover
import eu.kanade.tachiyomi.data.scores.ChipPosition
import eu.kanade.tachiyomi.data.scores.CoverPicture
import eu.kanade.tachiyomi.data.scores.RatedCoverFreshness
import eu.kanade.tachiyomi.data.scores.RatedCoverUrlBuilder
import eu.kanade.tachiyomi.data.scores.ScoreEntry
import eu.kanade.tachiyomi.data.scores.ScoreKey
import eu.kanade.tachiyomi.data.scores.ScorePlacement
import eu.kanade.tachiyomi.data.scores.ScoreRating
import eu.kanade.tachiyomi.data.scores.ScoreSite
import eu.kanade.tachiyomi.data.scores.ScoreStatus
import eu.kanade.tachiyomi.data.scores.ScoreTheme
import eu.kanade.tachiyomi.data.scores.ScoresPreferences
import eu.kanade.tachiyomi.data.scores.ScoresRepository
import eu.kanade.tachiyomi.source.Source
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withContext
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.source.local.isLocal
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import kotlin.math.roundToInt

/** A title together with the place it is shown in, which decides whether it gets scores. */
@Immutable
data class ScoredTitle(
    val manga: Manga,
    val placement: ScorePlacement,
) {
    internal val key = ScoreKey(manga.source, manga.url)
}

/** Null when the screen has no scores. */
fun Manga.scoredIn(placement: ScorePlacement?): ScoredTitle? = placement?.let { ScoredTitle(this, it) }

/** The settings that change what a tile shows. */
@Immutable
internal data class ScoreDisplaySettings(
    val address: String,
    val placements: Set<ScorePlacement>,
    val sites: List<ScoreSite>,
    val theme: ScoreTheme,
    val picture: CoverPicture,
)

/** The shape and size a rated cover is asked for. */
internal data class CoverPlace(
    val aspect: Float,
    val widthPx: Int,
    val widthDp: Int,
    val chips: ChipPosition,
) {
    val maxChips: Int
        get() = if (widthDp >= RatedCoverUrlBuilder.THREE_CHIPS_MIN_WIDTH_DP) 3 else 2

    companion object {
        private const val WIDTH_STEP = 32

        /** The width is rounded up, so that columns that differ by a pixel ask for the same picture. */
        fun of(widthPx: Int, density: Float, aspect: Float?, chips: ChipPosition): CoverPlace? {
            if (widthPx <= 0 || aspect == null || !aspect.isFinite() || aspect <= 0f) return null
            return CoverPlace(
                aspect = aspect,
                widthPx = (widthPx + WIDTH_STEP - 1) / WIDTH_STEP * WIDTH_STEP,
                widthDp = (widthPx / density).roundToInt(),
                chips = chips,
            )
        }
    }
}

/** The ratings of the sites that are switched on, in the user's order. */
internal fun ScoreEntry.ratingsOf(sites: List<ScoreSite>): List<ScoreRating> {
    if (status != ScoreStatus.MATCHED || id == null) return emptyList()
    return sites.mapNotNull { site -> ratings.find { it.source == site.id } }
}

/**
 * What the tiles of all lists and grids share: the current settings, and what a tile that scrolls back needs to show
 * its scores at once instead of the source's cover first. The scores themselves are only remembered by the repository.
 */
class ScoreCovers internal constructor(
    private val preferences: ScoresPreferences,
    private val observeScores: (Manga) -> Flow<ScoreEntry?>,
    private val recallScores: (ScoreKey) -> ScoreEntry?,
    private val getSource: (Long) -> Source?,
    private val hasCustomCover: (Manga) -> Boolean,
    private val serverRevision: () -> Flow<Long>,
    private val freshness: RatedCoverFreshness = RatedCoverFreshness.shared,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private data class TitleKey(val key: ScoreKey, val coverLastModified: Long)
    private data class AddressKey(val title: TitleKey, val settings: ScoreDisplaySettings, val place: CoverPlace)
    private class Address(val entry: ScoreEntry, val url: String)

    /** Titles that were found to have no cover of their own, which is too slow to look up for a first frame. */
    private val withoutOwnCover = RecentMap<TitleKey, Unit>()
    private val addresses = RecentMap<AddressKey, Address>()

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    /** Null without a server and with scores off. */
    internal val settings: StateFlow<ScoreDisplaySettings?> = settingsChanges()
        .map { currentSettings() }
        .distinctUntilChanged()
        .onEach {
            addresses.clear()
            if (it == null) withoutOwnCover.clear()
        }
        .stateIn(scope, SharingStarted.Eagerly, currentSettings())

    internal val rememberedTitles: Int
        get() = addresses.size + withoutOwnCover.size

    /** For after something was remembered: scores may have been switched off, and all forgotten, just before. */
    private fun forgetWhenInactive() {
        if (preferences.isActive()) return
        addresses.clear()
        withoutOwnCover.clear()
    }

    private fun settingsChanges(): Flow<Any?> = with(preferences) {
        merge(
            serverChanges(),
            enabled.changes(),
            showInBrowse.changes(),
            showInSearchAndFeeds.changes(),
            showInRecommendations.changes(),
            showInLibrary.changes(),
            sitesConfig.changes(),
            theme.changes(),
            coverPicture.changes(),
        )
    }

    private fun currentSettings(): ScoreDisplaySettings? {
        if (!preferences.isActive()) return null
        return ScoreDisplaySettings(
            address = preferences.server()?.address ?: return null,
            placements = ScorePlacement.entries.filterTo(HashSet()) { preferences.isEnabledFor(it) },
            sites = preferences.getEnabledSites(),
            theme = preferences.getTheme(),
            picture = preferences.getCoverPicture(),
        )
    }

    /**
     * The entry of a title, null when it has none or none is known.
     *
     * @param withPicture true where the rated cover replaces the source's: null for titles that keep their own cover
     */
    internal fun observe(title: ScoredTitle, withPicture: Boolean): Flow<ScoreEntry?> = flow {
        val keepsItsCover = withPicture && hasCustomCover(title.manga)
        if (keepsItsCover) withoutOwnCover.remove(title.titleKey())
        if (keepsItsCover || !title.manga.mayHaveScores(withPicture)) {
            emit(null)
            return@flow
        }
        if (withPicture) {
            withoutOwnCover[title.titleKey()] = Unit
            forgetWhenInactive()
        }
        emitAll(observeScores(title.manga).map { it.unlessNone() })
    }
        .catch { e ->
            // Scores are never a reason to close the screen
            logScoresError("Failed to observe the scores of a title", e)
            emit(null)
        }
        .distinctUntilChanged()
        .flowOn(dispatcher)

    /** What [observe] will probably say first, without waiting. */
    internal fun recall(title: ScoredTitle, withPicture: Boolean): ScoreEntry? {
        if (withPicture && withoutOwnCover[title.titleKey()] == null) return null
        return recallScores(title.key).unlessNone()
    }

    private fun ScoreEntry?.unlessNone(): ScoreEntry? = this?.takeIf { it.status != ScoreStatus.NONE }

    internal suspend fun address(
        title: ScoredTitle,
        entry: ScoreEntry,
        settings: ScoreDisplaySettings,
        place: CoverPlace,
    ): String? = withContext(dispatcher) {
        val sendsSourceCover = settings.picture == CoverPicture.SOURCE
        RatedCoverUrlBuilder.build(
            entry = entry,
            aspect = place.aspect,
            widthPx = place.widthPx,
            widthDp = place.widthDp.toFloat(),
            chipPosition = place.chips,
            preferences = preferences,
            sourceCoverUrl = title.manga.thumbnailUrl.takeIf { sendsSourceCover },
            source = if (sendsSourceCover) sourceOf(title.manga) else null,
        )?.also {
            addresses[AddressKey(title.titleKey(), settings, place)] = Address(entry, it)
            forgetWhenInactive()
        }
    }

    /** Null also when the source fails to load: its cover's address is then not sent. */
    private fun sourceOf(manga: Manga): Source? = try {
        getSource(manga.source)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        logScoresError("Failed to look up a source", e)
        null
    }

    /**
     * Changes with the server or its key, once pictures are asked for with the new one. It says nothing about either.
     */
    internal fun serverRevisions(): Flow<Long> = serverRevision()

    /** Whether the server gave the picture only for a time that is over. */
    internal fun isExpired(ratedUrl: String): Boolean = freshness.isExpired(ratedUrl)

    /** The address [address] made last for the same question, without waiting. */
    internal fun recallAddress(
        title: ScoredTitle,
        entry: ScoreEntry,
        settings: ScoreDisplaySettings,
        place: CoverPlace,
    ): String? = addresses[AddressKey(title.titleKey(), settings, place)]?.takeIf { it.entry == entry }?.url

    private fun ScoredTitle.titleKey() = TitleKey(key, manga.coverLastModified)

    companion object {
        internal fun create(): ScoreCovers {
            val repository by lazy { Injekt.get<ScoresRepository>() }
            val sourceManager by lazy { Injekt.get<SourceManager>() }
            return ScoreCovers(
                preferences = Injekt.get(),
                observeScores = { repository.observe(it) },
                recallScores = { repository.rememberedEntry(it) },
                getSource = { sourceManager.get(it) },
                hasCustomCover = { it.hasCustomCover() },
                serverRevision = { repository.configurationFlow },
            )
        }
    }
}

/** Without the message, which may contain an address. */
internal fun Any.logScoresError(what: String, error: Throwable) {
    logcat(LogPriority.WARN) { "$what: ${error.javaClass.simpleName}" }
}

/** Local titles have no scores. Titles whose cover address the user changed keep their cover. */
internal fun Manga.mayHaveScores(withPicture: Boolean): Boolean =
    !isLocal() && (!withPicture || thumbnailUrl == ogThumbnailUrl)

internal val LocalScoreCovers = staticCompositionLocalOf { ScoreCovers.create() }

/** A small map that forgets what was not used for the longest time. */
private class RecentMap<K : Any, V : Any>(private val maxSize: Int = 500) {
    private val map = object : LinkedHashMap<K, V>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>): Boolean = size > maxSize
    }

    val size: Int
        get() = synchronized(map) { map.size }

    operator fun get(key: K): V? = synchronized(map) { map[key] }

    operator fun set(key: K, value: V) {
        synchronized(map) { map[key] = value }
    }

    fun remove(key: K) {
        synchronized(map) { map.remove(key) }
    }

    fun clear() = synchronized(map) { map.clear() }
}
