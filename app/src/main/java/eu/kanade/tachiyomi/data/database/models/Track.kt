@file:Suppress("PropertyName")

package eu.kanade.tachiyomi.data.database.models

import java.io.Serializable

interface Track : Serializable {

    var id: Long?

    var manga_id: Long

    var tracker_id: Long

    var remote_id: Long

    var library_id: Long?

    var title: String

    var last_chapter_read: Double

    var total_chapters: Long

    var score: Double

    var status: Long

    var started_reading_date: Long

    var finished_reading_date: Long

    var tracking_url: String

    var private: Boolean

    // KMK -->
    /** The account has a start date without a day, which is 0 here as if there was none. Not stored. */
    var is_start_date_partial: Boolean

    /** The same for the finish date. */
    var is_finish_date_partial: Boolean

    /** All is as the account said it just now, also that it has no date. Not stored, as this gets old. */
    var is_just_read: Boolean

    /** The start date is one that the account doesn't have yet, so that the next write sends it. Not stored. */
    var is_start_date_new: Boolean

    /** The same for the finish date. */
    var is_finish_date_new: Boolean
    // KMK <--

    fun copyPersonalFrom(other: Track, copyRemotePrivate: Boolean = true) {
        last_chapter_read = other.last_chapter_read
        score = other.score
        status = other.status
        started_reading_date = other.started_reading_date
        // KMK -->
        is_start_date_partial = other.is_start_date_partial
        is_finish_date_partial = other.is_finish_date_partial
        // KMK <--
        finished_reading_date = other.finished_reading_date
        if (copyRemotePrivate) private = other.private
    }

    companion object {
        fun create(serviceId: Long): Track = TrackImpl().apply {
            tracker_id = serviceId
        }
    }
}
