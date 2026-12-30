package eu.kanade.tachiyomi.data.track.auto

import eu.kanade.domain.track.interactor.AddTracks
import eu.kanade.domain.track.service.TrackPreferences
import eu.kanade.tachiyomi.data.scores.ScoreIds
import eu.kanade.tachiyomi.data.scores.ScoreQuery
import eu.kanade.tachiyomi.data.scores.ScoreQueryResolver
import eu.kanade.tachiyomi.data.scores.ScoreStatus
import eu.kanade.tachiyomi.data.scores.ScoresClient
import eu.kanade.tachiyomi.data.scores.ScoresConnection
import eu.kanade.tachiyomi.data.scores.ScoresLookup
import eu.kanade.tachiyomi.data.scores.ScoresRepository
import eu.kanade.tachiyomi.data.track.Tracker
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.data.track.mangaupdates.MangaUpdates
import eu.kanade.tachiyomi.util.lang.Hash
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.track.model.Track
import java.util.concurrent.ConcurrentHashMap

/**
 * Links a title in the library to the user's tracking services, by the ids of the entry that the scores' server says it
 * is. Quietly: a failure is only logged, and the next opening of the title's page tries again.
 */
class AutoTracker(
    private val preferences: TrackPreferences,
    private val removals: AutoTrackRemovals,
    private val loggedInTrackers: () -> List<Tracker>,
    private val addTracks: AddTracks,
    private val getManga: suspend (Long) -> Manga?,
    private val getTracks: suspend (Long) -> List<Track>,
    private val isGallery: suspend (Manga) -> Boolean,
    private val queryResolver: ScoreQueryResolver,
    private val scores: ScoresRepository,
    private val client: ScoresClient,
    private val isOnline: () -> Boolean,
    private val clock: () -> Long = System::currentTimeMillis,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    /** Many titles may be added at once: they go one after the other. */
    private val oneAtATime = Mutex()
    private val waiting: MutableSet<Long> = ConcurrentHashMap.newKeySet()

    /** Returns at once, and goes on when the screen is closed. Does nothing for a title that is not in the library. */
    fun linkInBackground(manga: Manga) {
        if (!preferences.autoLinkTitles.get() || !waiting.add(manga.id)) return
        scope.launch {
            oneAtATime.withLock {
                // Whoever calls from here on may know something new, such as that the title is in the library by now
                waiting.remove(manga.id)
                try {
                    link(manga.id)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logcat(LogPriority.WARN, e) { "Could not link a title by itself" }
                }
            }
        }
    }

    private suspend fun link(mangaId: Long) {
        val connection = scores.connection()
        if (connection.server == null) return
        val manga = getManga(mangaId)?.takeIf { it.favorite } ?: return
        if (isGallery(manga)) return
        val wanted = loggedInTrackers().filter { it.id in LINKABLE && mayLink(manga, it) }
        if (wanted.isEmpty() || !isOnline()) return
        val query = queryResolver.resolve(manga)
        if (query.suppressed || isAnswered(connection, query, wanted)) return

        val ids = scores.keptEntry(query)?.ids ?: askForIds(connection, query) ?: return
        val (known, unknown) = wanted.partition { it.idIn(ids) != null }
        // Not only until the first one that fails
        val isComplete = known.map { linkTo(manga, it, it.idIn(ids)!!) }.all { it }
        if (isComplete && unknown.isNotEmpty()) {
            // The new links are part of the next question
            val next = if (known.isEmpty()) query else queryResolver.resolve(manga)
            rememberAnswer(connection, next, unknown)
        }
    }

    private suspend fun mayLink(manga: Manga, tracker: Tracker): Boolean =
        !removals.contains(manga, tracker.id) && getTracks(manga.id).none { it.trackerId == tracker.id }

    /** Null without an answer, empty when there is no match or the server doesn't give ids. */
    private suspend fun askForIds(connection: ScoresConnection, query: ScoreQuery): ScoreIds? {
        if (scores.isBackingOff()) return null
        val hasOtherTitle = query.fallbackTitle != null && query.ids?.mangabaka == null
        val items = listOfNotNull(
            ScoresLookup.buildMatchItem("0", query),
            if (hasOtherTitle) ScoresLookup.buildMatchItem("1", query, useFallbackTitle = true) else null,
        )
        val startedAt = scores.nowMillis()
        val answers = try {
            client.match(items, connection.server)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (isOnline()) scores.recordCoverFailure(e, startedAt, connection.number)
            return null
        }
        scores.recordCoverSuccess(startedAt, connection.number)
        if (scores.connection() != connection) return null
        val match = items.firstNotNullOfOrNull { item ->
            answers[item.ref]?.takeIf { it.status != ScoreStatus.NONE }
        }
        return match?.ids ?: ScoreIds()
    }

    /** False when it failed and is to be tried again. */
    private suspend fun linkTo(manga: Manga, tracker: Tracker, remoteId: Long): Boolean = try {
        val entry = if (tracker is MangaUpdates) {
            tracker.searchByNumber(remoteId)
        } else {
            tracker.searchById(remoteId.toString())
        }
        when {
            entry == null || entry.remote_id != remoteId -> false
            // The user may have been faster
            !mayLink(manga, tracker) -> true
            else -> {
                entry.manga_id = manga.id
                withContext(QuietTracking) { addTracks.bind(tracker, entry, manga.id) }
                true
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logcat(LogPriority.WARN, e) { "Could not link a title to ${tracker.name} by itself" }
        false
    }

    private fun Tracker.idIn(ids: ScoreIds): Long? = when (id) {
        TrackerManager.ANILIST -> ids.anilist
        TrackerManager.KITSU -> ids.kitsu
        ScoreQueryResolver.TRACKER_MANGAUPDATES -> ids.mangaupdates
        // Shikimori has MyAnimeList's ids
        ScoreQueryResolver.TRACKER_MAL, TRACKER_SHIKIMORI -> ids.mal
        else -> null
    }?.takeIf { it > 0L }

    private fun isAnswered(connection: ScoresConnection, query: ScoreQuery, trackers: List<Tracker>): Boolean =
        fingerprintOf(connection, query, trackers) in freshAnswers()

    /** That the server knows nothing for [trackers], which holds for a day and for this very question. */
    private fun rememberAnswer(connection: ScoresConnection, query: ScoreQuery, trackers: List<Tracker>) {
        val answers = freshAnswers() + (fingerprintOf(connection, query, trackers) to clock() + ANSWER_MILLIS)
        preferences.autoLinkAnswers.set(answers.mapTo(HashSet()) { (question, until) -> "$question $until" })
    }

    private fun freshAnswers(): Map<String, Long> = preferences.autoLinkAnswers.get()
        .associate { it.substringBefore(' ') to (it.substringAfter(' ').toLongOrNull() ?: 0L) }
        .filterValues { it - clock() in 1..ANSWER_MILLIS }

    private fun fingerprintOf(connection: ScoresConnection, query: ScoreQuery, trackers: List<Tracker>): String =
        Hash.sha256(
            listOf(
                connection.server?.address,
                query.key.serialize(),
                query.title,
                query.fallbackTitle,
                query.author,
                query.ids,
                trackers.map { it.id }.sorted(),
            ).joinToString("\n"),
        )

    private companion object {
        const val TRACKER_SHIKIMORI = 4L
        const val ANSWER_MILLIS = 24L * 60L * 60L * 1000L

        val LINKABLE = setOf(
            TrackerManager.ANILIST,
            TrackerManager.KITSU,
            ScoreQueryResolver.TRACKER_MAL,
            ScoreQueryResolver.TRACKER_MANGAUPDATES,
            TRACKER_SHIKIMORI,
        )
    }
}
