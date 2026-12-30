package eu.kanade.tachiyomi.data.scores

import kotlinx.serialization.Serializable
import java.io.IOException
import java.util.Locale

enum class ScoreSite(val id: String, val displayName: String) {
    MYANIMELIST("myanimelist", "MyAnimeList"),
    ANILIST("anilist", "AniList"),
    MANGAUPDATES("mangaupdates", "MangaUpdates"),
    KITSU("kitsu", "Kitsu"),
    ANIMEPLANET("animeplanet", "Anime-Planet"),
    ANIMENEWSNETWORK("animenewsnetwork", "Anime News Network"),
    ;

    companion object {
        val defaultOrder: List<ScoreSite> = entries.toList()
        private val byId = entries.associateBy { it.id }

        fun fromId(id: String): ScoreSite? = byId[id.lowercase()]
    }
}

data class SiteConfig(
    val id: String,
    val enabled: Boolean,
)

enum class ScorePlacement {
    TITLE_PAGE,
    BROWSE,
    SEARCH_AND_FEEDS,
    RECOMMENDATIONS,
    LIBRARY,
}

enum class ScoreTheme(val id: String) {
    ROUNDED_BLOCKS("rounded-blocks"),
    BLOCKS("blocks"),
    BAR("bar"),
    BOXES("boxes"),
    SHARP_BLOCKS("sharp-blocks"),
    STRIPES("stripes"),
    ROUNDED_BLOCKS_LIGHT("rounded-blocks-light"),
    BLOCKS_LIGHT("blocks-light"),
    BAR_LIGHT("bar-light"),
    BOXES_LIGHT("boxes-light"),
    SHARP_BLOCKS_LIGHT("sharp-blocks-light"),
    STRIPES_LIGHT("stripes-light"),
    ;

    companion object {
        private val byId = entries.associateBy { it.id }
        fun fromId(id: String): ScoreTheme = byId[id] ?: ROUNDED_BLOCKS
    }
}

enum class CoverPicture(val id: String) {
    MANGABAKA("mangabaka"),
    SOURCE("source"),
    ;

    companion object {
        private val byId = entries.associateBy { it.id }
        fun fromId(id: String): CoverPicture = byId[id] ?: MANGABAKA
    }
}

enum class ChipPosition(val paramValue: String) {
    BOTTOM("bottom"),
    LEFT_CENTER("left-center"),
}

@Serializable
enum class ScoreStatus {
    MATCHED,
    UNRATED,
    NONE,
}

@Serializable
data class ScoreRating(
    val source: String,
    val value: Double,
    val score: Int,
    val url: String? = null,
) {
    fun formatPercent(): String = "$score%"

    fun formatOwnScale(locale: Locale = Locale.getDefault()): String = when (ScoreSite.fromId(source)) {
        ScoreSite.MYANIMELIST,
        ScoreSite.MANGAUPDATES,
        ScoreSite.ANIMENEWSNETWORK,
        ScoreSite.ANIMEPLANET,
        -> String.format(locale, "%.1f", value)
        ScoreSite.ANILIST,
        ScoreSite.KITSU,
        null,
        -> formatPercent()
    }
}

@Serializable
data class ScoreIds(
    val mangabaka: Long? = null,
    val anilist: Long? = null,
    val mal: Long? = null,
    val mangaupdates: Long? = null,
    val kitsu: Long? = null,
) {
    fun isEmpty(): Boolean =
        mangabaka == null && anilist == null && mal == null && mangaupdates == null && kitsu == null
}

@Serializable
data class ScoreEntry(
    val status: ScoreStatus,
    val id: Long? = null,
    val title: String? = null,
    val year: Int? = null,
    val type: String? = null,
    val score: Double? = null,
    val scoreAverage: Double? = null,
    val ratings: List<ScoreRating> = emptyList(),
    val cover: String? = null,
    /** Null from a server that doesn't give them. */
    val ids: ScoreIds? = null,
) {
    fun hasAnyRatingFor(enabledSites: List<ScoreSite>): Boolean {
        if (status != ScoreStatus.MATCHED || id == null || ratings.isEmpty()) return false
        val enabledIds = enabledSites.mapTo(HashSet()) { it.id }
        return ratings.any { it.source in enabledIds }
    }
}

data class ScoreSearchResult(
    val id: Long,
    val title: String,
    val year: Int? = null,
    val type: String? = null,
    val score: Double? = null,
    val ratings: List<ScoreRating> = emptyList(),
    val cover: String? = null,
)

data class MatchRequestItem(
    val ref: String,
    val title: String? = null,
    val author: String? = null,
    val ids: ScoreIds? = null,
)

sealed interface ScoreOverride {
    data class Link(val mangabakaId: Long) : ScoreOverride
    data object Suppress : ScoreOverride
}

data class ScoreKey(
    val sourceId: Long,
    val url: String,
) {
    fun serialize(): String = "$sourceId|$url"
}

data class ScoreQuery(
    val key: ScoreKey,
    val title: String,
    val fallbackTitle: String? = null,
    val author: String? = null,
    val ids: ScoreIds? = null,
    val suppressed: Boolean = false,
)

data class ScoreServer(
    val address: String,
    val apiKey: String,
) {
    override fun toString(): String = "ScoreServer(address=$address)"
}

/** The server that is used now, with a [number] that rises with every other one and says nothing about it. */
internal data class ScoresConnection(val number: Long, val server: ScoreServer?)

data class RatedCoverModel(
    val ratedUrl: String,
)

/** @param wasSent false when the request was refused here, which says nothing about the server */
class ScoresException(
    message: String,
    val httpCode: Int? = null,
    val isAuthError: Boolean = false,
    val isRateLimited: Boolean = false,
    val wasSent: Boolean = true,
) : IOException(message)
