package eu.kanade.tachiyomi.data.comments

import eu.kanade.tachiyomi.data.scores.ScoreServer
import eu.kanade.tachiyomi.data.scores.ScoresBackoff
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.launch

/**
 * The open `/comments` questions, one at a time for the same thing: whoever asks the same joins, a refresh too.
 *
 * A question goes on when everybody has left, and its answer is remembered. But it counts only while a title or
 * chapter it was asked for would still ask the same: not after a correction, another pick, site, language or server.
 */
internal class CommentsFlightCoordinator(
    private val scope: CoroutineScope,
    private val client: CommentsClient,
    private val diskCache: CommentsDiskCache,
    private val catalog: CommentsCatalog,
    private val backoff: ScoresBackoff,
    private val currentServerGen: () -> Long,
    private val isOnline: () -> Boolean,
    private val onUnsupportedServer: (String) -> Unit,
    private val pendingRetryMillis: Long,
    private val clock: () -> Long,
) {
    private data class FlightKey(val server: ScoreServer, val cacheKey: String)

    /** @param state null when nobody asks this any more */
    private class Progress(val state: CommentsState?, val isOver: Boolean)

    private class Flight(val key: FlightKey, val request: CommentsRequest, val serverGen: Long, first: CommentsState) {
        val progress = MutableStateFlow(Progress(first, isOver = false))

        // Only under the lock
        var collectors = 0
        var retrySleep: Job? = null

        /** For each title or chapter this was asked for, whether it still asks the same. */
        val askers = HashMap<String, suspend () -> Boolean>()
    }

    private val lock = Any()
    private val activeFlights = HashMap<FlightKey, Flight>()

    /**
     * Ends with the question. Its last state is null when the question was given up, as [isAsked] was no longer true:
     * the collector then has to look again at what to ask.
     *
     * @param asker the title or chapter, [isAsked] whether this is what it asks now
     */
    fun collect(
        server: ScoreServer,
        cacheKey: String,
        request: CommentsRequest,
        remembered: CommentsState,
        asker: String,
        isAsked: suspend () -> Boolean,
    ): Flow<CommentsState?> = flow {
        val key = FlightKey(server, cacheKey)
        val flight = synchronized(lock) {
            val joined = activeFlights[key] ?: Flight(key, request, currentServerGen(), remembered).also {
                activeFlights[key] = it
                scope.launch { run(it, remembered) }
            }
            joined.collectors++
            joined.askers[asker] = isAsked
            joined
        }
        try {
            emitAll(
                flight.progress.transformWhile {
                    emit(it.state)
                    !it.isOver
                },
            )
        } finally {
            synchronized(lock) {
                if (--flight.collectors == 0) flight.retrySleep?.cancel()
            }
        }
    }

    private suspend fun isStillAsked(flight: Flight): Boolean {
        val asked = synchronized(lock) { flight.askers.toMap() }
        val given = asked.filterValues { !it() }.keys
        // Somebody may have joined meanwhile
        return synchronized(lock) {
            flight.askers -= given
            flight.askers.isNotEmpty()
        }
    }

    /** @param freshUntil null when there is nothing new to remember */
    private fun end(flight: Flight, state: CommentsState?, freshUntil: Long? = null) {
        if (state != null && freshUntil != null) {
            diskCache.put(flight.key.cacheKey, state.groups, state.sites, freshUntil)
        }
        synchronized(lock) {
            if (activeFlights[flight.key] === flight) activeFlights.remove(flight.key)
            if (!flight.progress.value.isOver) flight.progress.value = Progress(state, isOver = true)
        }
    }

    private suspend fun run(flight: Flight, remembered: CommentsState) {
        val server = flight.key.server
        var latest = remembered
        var isAnswered = false
        try {
            var attempt = 0
            while (true) {
                val startedAt = clock()
                val answer = try {
                    client.fetchComments(flight.request, server)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: CommentsNotSupportedException) {
                    val isAsked = isStillAsked(flight)
                    if (isAsked) onUnsupportedServer(server.address)
                    end(flight, CommentsState(phase = CommentsState.Phase.UNAVAILABLE).takeIf { isAsked })
                    return
                } catch (e: Exception) {
                    if (isOnline() && isCommentsBackoffFailure(e)) backoff.recordFailure(flight.serverGen, startedAt)
                    val state = latest.copy(phase = phaseWithoutAnswer()).takeIf { isStillAsked(flight) }
                    end(flight, state, freshUntil = 0L.takeIf { isAnswered })
                    return
                }
                backoff.recordSuccess(flight.serverGen, startedAt)

                val isEverySiteKnown = catalog.learn(answer.sites.map { it.site } + answer.groups.map { it.site }, server)
                if (!isStillAsked(flight)) {
                    end(flight, null)
                    return
                }
                latest = stateOf(answer)
                if (!isEverySiteKnown) {
                    // Whether the user wants to see the new one can't be told
                    end(flight, latest.copy(phase = phaseWithoutAnswer()))
                    return
                }
                isAnswered = true

                val hasPending = latest.sites.any { it.result == CommentSiteState.Result.PENDING }
                if (!hasPending || attempt == MAX_PENDING_RETRIES) {
                    val freshUntil = if (hasPending) 0L else answer.freshUntilMillis
                    end(flight, latest.copy(phase = CommentsState.Phase.DONE), freshUntil)
                    return
                }
                synchronized(lock) { flight.progress.value = Progress(latest, isOver = false) }
                if (!sleepWhileCollected(flight)) {
                    end(flight, latest.takeIf { isStillAsked(flight) }, freshUntil = 0L)
                    return
                }
                if (!isStillAsked(flight)) {
                    end(flight, null)
                    return
                }
                attempt++
            }
        } finally {
            // Whatever went wrong, nobody waits for it without end
            end(flight, latest.copy(phase = CommentsState.Phase.UNREACHABLE))
        }
    }

    /** False when everybody has left. Then nobody can join any more. */
    private suspend fun sleepWhileCollected(flight: Flight): Boolean {
        while (true) {
            val sleep = synchronized(lock) {
                if (flight.collectors == 0) {
                    activeFlights.remove(flight.key)
                    return false
                }
                scope.launch { delay(pendingRetryMillis) }.also { flight.retrySleep = it }
            }
            sleep.join()
            if (!sleep.isCancelled) return true
        }
    }

    private fun phaseWithoutAnswer(): CommentsState.Phase {
        if (!isOnline()) return CommentsState.Phase.OFFLINE
        backoff.ensureWakeTimer()
        return CommentsState.Phase.UNREACHABLE
    }

    private fun stateOf(answer: CommentsFetchResult): CommentsState {
        val names = catalog.sites.value.associate { it.id to it.name }
        return CommentsState(
            groups = answer.groups.filter { catalog.isShown(it.site) },
            sites = answer.sites.filter { catalog.isShown(it.site) }.map {
                CommentSiteState(site = it.site, name = names[it.site] ?: it.site, result = it.result, pick = it.pick)
            },
            phase = CommentsState.Phase.PARTIAL,
        )
    }

    private companion object {
        const val MAX_PENDING_RETRIES = 2
    }
}
