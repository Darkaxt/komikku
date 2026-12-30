package eu.kanade.tachiyomi.data.scores

import eu.kanade.tachiyomi.data.track.TrackerManager
import exh.metadata.metadata.MangaDexSearchMetadata
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import tachiyomi.domain.manga.interactor.GetFlatMetadataById
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.track.interactor.GetTracks
import tachiyomi.domain.track.model.Track

/**
 * Resolves a [Manga] into a [ScoreQuery] following S4 priority:
 * 1. User's link / "no scores" choice (by sourceId + url)
 * 2. Tracking service IDs (AniList, MyAnimeList or else Shikimori, which has its ids, MangaUpdates, Kitsu)
 * 3. Source metadata IDs (MangaDexSearchMetadata) or recommendation URL IDs (AniList, MAL, MangaUpdates)
 * 4. Source's original title (with fallback to user-renamed title) and author
 */
class ScoreQueryResolver(
    private val overrides: ScoreOverridesStore,
    private val getTracks: suspend (Long) -> List<Track>,
    private val getMangaDexMetadata: suspend (Long) -> MangaDexSearchMetadata?,
    private val trackChanges: (Long) -> Flow<List<Track>> = { mangaId -> flow { emit(getTracks(mangaId)) } },
) {
    constructor(
        overrides: ScoreOverridesStore,
        getTracksInteractor: GetTracks,
        getFlatMetadataById: GetFlatMetadataById,
    ) : this(
        overrides = overrides,
        getTracks = { mangaId ->
            if (mangaId > 0L) getTracksInteractor.await(mangaId) else emptyList()
        },
        getMangaDexMetadata = { mangaId ->
            if (mangaId > 0L) {
                runCatching {
                    getFlatMetadataById.await(mangaId)?.raise<MangaDexSearchMetadata>()
                }.getOrNull()
            } else {
                null
            }
        },
        trackChanges = { mangaId ->
            if (mangaId > 0L) {
                getTracksInteractor.subscribe(mangaId).catch { emit(getTracksInteractor.await(mangaId)) }
            } else {
                flowOf(emptyList())
            }
        },
    )

    /** The ids of [manga] in its tracking services, now and whenever they change. */
    fun trackIds(manga: Manga): Flow<ScoreIds> =
        trackChanges(manga.id).map(::extractTrackIds).distinctUntilChanged()

    /** @param knownTrackIds when they were already looked up */
    suspend fun resolve(manga: Manga, knownTrackIds: ScoreIds? = null): ScoreQuery {
        val key = ScoreKey(manga.source, manga.url)
        val primaryTitle = manga.ogTitle.ifBlank { manga.title }
        val fallbackTitle = manga.title.takeIf { it.isNotBlank() && it != primaryTitle }
        val author = manga.author?.takeIf { it.isNotBlank() }

        when (val override = overrides.get(key)) {
            is ScoreOverride.Suppress -> {
                return ScoreQuery(
                    key = key,
                    title = primaryTitle,
                    fallbackTitle = fallbackTitle,
                    author = author,
                    suppressed = true,
                )
            }
            is ScoreOverride.Link -> {
                return ScoreQuery(
                    key = key,
                    title = primaryTitle,
                    fallbackTitle = null,
                    author = null,
                    ids = ScoreIds(mangabaka = override.mangabakaId),
                )
            }
            null -> Unit
        }

        val trackIds = knownTrackIds ?: extractTrackIds(getTracks(manga.id))
        val sourceIds = if (trackIds.isEmpty()) {
            extractSourceIds(manga)
        } else {
            null
        }

        val ids = when {
            !trackIds.isEmpty() -> trackIds
            sourceIds != null && !sourceIds.isEmpty() -> sourceIds
            else -> null
        }

        return ScoreQuery(
            key = key,
            title = primaryTitle,
            fallbackTitle = fallbackTitle,
            author = author,
            ids = ids,
        )
    }

    internal fun extractTrackIds(tracks: List<Track>): ScoreIds {
        var anilist: Long? = null
        var mal: Long? = null
        var shikimori: Long? = null
        var mangaupdates: Long? = null
        var kitsu: Long? = null
        for (track in tracks) {
            val remoteId = track.remoteId
            if (remoteId <= 0L) continue
            when (track.trackerId) {
                TRACKER_MAL -> if (mal == null) mal = remoteId
                TrackerManager.ANILIST -> if (anilist == null) anilist = remoteId
                TrackerManager.KITSU -> if (kitsu == null) kitsu = remoteId
                TRACKER_SHIKIMORI -> if (shikimori == null) shikimori = remoteId
                TRACKER_MANGAUPDATES -> if (mangaupdates == null) mangaupdates = remoteId
            }
        }
        return ScoreIds(
            anilist = anilist,
            mal = mal ?: shikimori,
            mangaupdates = mangaupdates,
            kitsu = kitsu,
        )
    }

    private suspend fun extractSourceIds(manga: Manga): ScoreIds {
        val recIds = extractIdsFromUrl(manga.url)
        val mdMeta = getMangaDexMetadata(manga.id)
        if (mdMeta == null) return recIds

        return ScoreIds(
            anilist = mdMeta.anilistId?.toPositiveLong() ?: recIds.anilist,
            mal = mdMeta.myAnimeListId?.toPositiveLong() ?: recIds.mal,
            mangaupdates = mdMeta.mangaUpdatesId?.let(::parseMangaDexMangaUpdatesId) ?: recIds.mangaupdates,
            kitsu = mdMeta.kitsuId?.toPositiveLong() ?: recIds.kitsu,
        )
    }

    companion object {
        // Match myAnimeList, shikimori and mangaUpdates in TrackerManager
        const val TRACKER_MAL = 1L
        const val TRACKER_SHIKIMORI = 4L
        const val TRACKER_MANGAUPDATES = 7L

        private val ANILIST_URL_REGEX = Regex("""https?://(?:www\.)?anilist\.co/manga/(\d+)""", RegexOption.IGNORE_CASE)
        private val MAL_URL_REGEX = Regex("""https?://(?:www\.)?myanimelist\.net/manga/(\d+)""", RegexOption.IGNORE_CASE)
        private val MU_SERIES_BASE36_REGEX = Regex(
            """https?://(?:www\.)?mangaupdates\.com/series/([0-9a-zA-Z]+)(?:/|$|\?)""",
            RegexOption.IGNORE_CASE,
        )

        fun extractIdsFromUrl(url: String): ScoreIds {
            val anilist = ANILIST_URL_REGEX.find(url)?.groupValues?.get(1)?.toPositiveLong()
            val mal = MAL_URL_REGEX.find(url)?.groupValues?.get(1)?.toPositiveLong()
            val mu = MU_SERIES_BASE36_REGEX.find(url)?.groupValues?.get(1)
                ?.lowercase()
                ?.toLongOrNull(36)
                ?.takeIf { it > 0L }
            return ScoreIds(
                anilist = anilist,
                mal = mal,
                mangaupdates = mu,
            )
        }

        /**
         * Decodes a MangaDex `mu` link value. Modern MangaUpdates series IDs are base-36 strings;
         * digits-only values are legacy sequential IDs (see MangaUpdates.searchById) and are
         * ignored rather than sent as current numeric IDs.
         */
        fun parseMangaDexMangaUpdatesId(raw: String): Long? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.all(Char::isDigit)) return null
            if (!trimmed.all { it in '0'..'9' || it in 'a'..'z' || it in 'A'..'Z' }) return null
            return trimmed.lowercase().toLongOrNull(36)?.takeIf { it > 0L }
        }

        private fun String.toPositiveLong(): Long? = trim().toLongOrNull()?.takeIf { it > 0L }
    }
}
