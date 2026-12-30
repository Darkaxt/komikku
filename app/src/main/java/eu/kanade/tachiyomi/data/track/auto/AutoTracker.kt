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
import exh.source.MERGED_SOURCE_ID
import exh.source.isEhBasedManga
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
    private val getMergedParts: suspend (Long) -> List<Manga>,
    private val isIncognito: (Long) -> Boolean,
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
        // A visit in incognito mode doesn't count later either
        if (!preferences.autoLinkTitles.get() || isIncognito(manga.source) || !waiting.add(manga.id)) return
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
        val start = look(mangaId) ?: return
        val wanted = loggedInTrackers().filter { it.id in LINKABLE && mayLink(start, it) }
        if (wanted.isEmpty() || !isOnline() || isAnswered(start.connection, start.query, wanted)) return

        val answer = askForIds(start.connection, start.query) ?: return
        val contradicted = start.links.filter { (service, id) -> id > 0L && (answer.of(service) ?: id) != id }.keys
        val isChosenByUser = start.query.ids?.mangabaka != null
        if (contradicted.isNotEmpty() && !isChosenByUser) {
            return rememberAnswer(start.connection, start.query, wanted)
        }
        // Then only the one service stays as it is, or the two that have the same ids
        val ids = if (contradicted.any { it in MAL_IDS }) answer.copy(mal = null) else answer
        val (known, unknown) = wanted.partition { ids.of(it.id) != null }
        // Not only until the first one that fails
        val isComplete = known.map { linkTo(start, ids, it) }.all { it }
        if (isComplete && unknown.isNotEmpty()) {
            val now = lookAgain(start, ids) ?: return
            // The new links are part of the next question
            rememberAnswer(start.connection, queryResolver.resolve(now.manga, now.trackIds), unknown)
        }
    }

    /** All that decides whether a title may be linked and to which entry. */
    private class Look(
        val connection: ScoresConnection,
        val manga: Manga,
        /** By service, of [LINKABLE]. */
        val links: Map<Long, Long>,
        val trackIds: ScoreIds,
        val query: ScoreQuery,
    )

    /** @return null when nothing may be linked */
    private suspend fun look(mangaId: Long, knownTrackIds: ScoreIds? = null): Look? {
        val connection = scores.connection()
        if (!preferences.autoLinkTitles.get() || connection.server == null) return null
        val manga = getManga(mangaId)?.takeIf { it.favorite && !isIncognito(it.source) && !isGallery(it) }
            ?: return null
        val tracks = getTracks(mangaId).filter { it.trackerId in LINKABLE }
        val links = tracks.associate { it.trackerId to it.remoteId }
        val mal = links[ScoreQueryResolver.TRACKER_MAL]
        val shikimori = links[ScoreQueryResolver.TRACKER_SHIKIMORI]
        if (mal != null && shikimori != null && mal != shikimori) return null
        val trackIds = queryResolver.extractTrackIds(tracks)
        val query = queryResolver.resolve(manga, knownTrackIds ?: trackIds)
        return if (query.suppressed) null else Look(connection, manga, links, trackIds, query)
    }

    /** @return null when what led to [ids] has changed since [start], other than by links to that same entry */
    private suspend fun lookAgain(start: Look, ids: ScoreIds): Look? =
        look(start.manga.id, start.trackIds)?.takeIf { now ->
            now.connection == start.connection && now.query == start.query &&
                start.links.all { (service, id) -> now.links[service] == id } &&
                now.links.all { (service, id) -> service in start.links || ids.of(service) == id }
        }

    /** Also a merged title of which no other part is known, as that may be one. */
    private suspend fun isGallery(manga: Manga): Boolean {
        if (manga.source != MERGED_SOURCE_ID) return manga.isEhBasedManga()
        // What a title is merged of can include the merged title itself
        val parts = getMergedParts(manga.id).filter { it.source != MERGED_SOURCE_ID }
        return parts.isEmpty() || parts.any { it.isEhBasedManga() }
    }

    private fun mayLink(look: Look, tracker: Tracker): Boolean =
        tracker.id !in look.links && !removals.contains(look.manga, tracker.id)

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

    /** False when it is to be tried again: it failed, or something changed meanwhile. */
    private suspend fun linkTo(start: Look, ids: ScoreIds, tracker: Tracker): Boolean = try {
        val remoteId = ids.of(tracker.id)
        val entry = when {
            remoteId == null || lookAgain(start, ids) == null -> null
            tracker is MangaUpdates -> tracker.searchByNumber(remoteId)
            else -> tracker.searchById(remoteId.toString())
        }
        entry != null && entry.remote_id == remoteId && withTrackLock(start.manga.id, tracker.id) {
            val now = lookAgain(start, ids)
            // The user may have been faster
            if (now != null && mayLink(now, tracker)) {
                entry.manga_id = now.manga.id
                withContext(QuietTracking) { addTracks.bind(tracker, entry, now.manga.id) }
            }
            now != null
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logcat(LogPriority.WARN, e) { "Could not link a title to ${tracker.name} by itself" }
        false
    }

    private fun ScoreIds.of(trackerId: Long): Long? = when (trackerId) {
        TrackerManager.ANILIST -> anilist
        TrackerManager.KITSU -> kitsu
        ScoreQueryResolver.TRACKER_MANGAUPDATES -> mangaupdates
        in MAL_IDS -> mal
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

    companion object {
        // Shikimori has MyAnimeList's ids
        private val MAL_IDS = setOf(ScoreQueryResolver.TRACKER_MAL, ScoreQueryResolver.TRACKER_SHIKIMORI)

        private const val ANSWER_MILLIS = 24L * 60L * 60L * 1000L

        internal val LINKABLE = setOf(
            TrackerManager.ANILIST,
            TrackerManager.KITSU,
            ScoreQueryResolver.TRACKER_MAL,
            ScoreQueryResolver.TRACKER_MANGAUPDATES,
            ScoreQueryResolver.TRACKER_SHIKIMORI,
        )
    }
}
