package eu.kanade.tachiyomi.data.track.kitsu.dto

import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.data.track.kitsu.KitsuApi
import eu.kanade.tachiyomi.data.track.model.TrackSearch
import kotlinx.serialization.Serializable

/** One manga, asked for by its id. */
@Serializable
data class KitsuMangaResult(
    val data: KitsuListSearchItemIncluded,
) {
    fun toTrack(): TrackSearch {
        val manga = data.attributes
        return TrackSearch.create(TrackerManager.KITSU).apply {
            remote_id = data.id
            title = manga.canonicalTitle
            total_chapters = manga.chapterCount ?: 0
            cover_url = manga.posterImage?.original ?: ""
            summary = manga.synopsis ?: ""
            tracking_url = KitsuApi.mangaUrl(remote_id)
            publishing_status = manga.status
            publishing_type = manga.mangaType ?: ""
            start_date = manga.startDate ?: ""
        }
    }
}
