package eu.kanade.tachiyomi.data.scores

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Coordinates pending batch queuing and deduplication of in-flight match/refresh requests
 * across concurrent observers, automatic refreshes, and explicit dialog lookups.
 *
 * Uses a plain monitor lock (no suspending critical sections) so [clearPending],
 * [removePendingIfUnused], and cancellation cleanup in `finally` blocks are synchronous
 * and never race or leak entries.
 */
internal class ScoresFlightCoordinator(
    private val scope: CoroutineScope,
    private val batchWindowMillis: Long,
    private val order: ScoresWriteOrder,
    private val isActive: () -> Boolean,
    private val isBackingOff: () -> Boolean,
    private val ensureBackoffWakeTimer: () -> Unit,
    private val currentConfiguration: () -> Long,
    private val currentAutoGeneration: () -> Long,
    private val bestSlotQuery: (cacheKey: String) -> ScoreQuery?,
    private val executeBatch: suspend (batch: List<BatchItem>) -> Unit,
    private val lookupSingle: suspend (ScoreRequest) -> ScoresLookup.Outcome,
    private val onSingleEnded: (cacheKey: String) -> Unit,
    private val onFailure: (configuration: Long, startedAt: Long, error: Throwable) -> Unit,
    private val clock: () -> Long,
) {
    private data class FlightKey(val cacheKey: String, val query: ScoreQuery, val configuration: Long)
    private class Flight<T>(val request: ScoreRequest, val answer: Deferred<T>)

    private val lock = Any()
    private val pending = LinkedHashMap<String, ScoreQuery>()
    private val matches = HashMap<FlightKey, Flight<ScoreEntry>>()
    private val lookups = HashMap<FlightKey, Flight<ScoresLookup.Outcome>>()
    private var batchJob: Job? = null

    fun enqueue(cacheKey: String, query: ScoreQuery) {
        if (!isActive()) return
        if (isBackingOff()) {
            ensureBackoffWakeTimer()
            return
        }
        val jobToStart: Job? = synchronized(lock) {
            if (isCoveredByInFlightLocked(cacheKey, query)) return
            pending[cacheKey] = query
            if (batchJob == null || batchJob?.isCompleted == true) {
                scope.launch(start = CoroutineStart.LAZY) {
                    delay(batchWindowMillis)
                    drainBatches(coroutineContext[Job])
                }.also { batchJob = it }
            } else {
                null
            }
        }
        jobToStart?.start()
    }

    fun removePendingIfUnused(cacheKey: String) {
        synchronized(lock) {
            if (bestSlotQuery(cacheKey) == null) {
                pending.remove(cacheKey)
            }
        }
    }

    fun clearPending() {
        val jobToCancel = synchronized(lock) {
            pending.clear()
            batchJob.also { batchJob = null }
        }
        jobToCancel?.cancel()
    }

    /**
     * Asks for one title, together with who already does. The lookup goes on when its callers are gone.
     *
     * @param explicit for a dialog, which hears of a failure itself. That of an automatic lookup starts a rest.
     */
    suspend fun lookUp(query: ScoreQuery, explicit: Boolean): ScoresLookup.Outcome {
        val cacheKey = query.key.serialize()
        val flight = synchronized(lock) {
            pending[cacheKey]?.let { if (querySatisfies(query, it)) pending.remove(cacheKey) }
            val key = FlightKey(cacheKey, query, currentConfiguration())
            val existing = lookups[key]?.takeIf { isValid(it.request) }
            if (explicit) existing?.request?.joinFromDialog()
            existing ?: startLookupLocked(key, explicit)
        }
        flight.answer.start()
        return flight.answer.await()
    }

    private fun startLookupLocked(key: FlightKey, explicit: Boolean): Flight<ScoresLookup.Outcome> {
        val request = newRequest(key, explicit)
        val answer = scope.async(start = CoroutineStart.LAZY) {
            val startedAt = clock()
            try {
                lookupSingle(request)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (!request.startedByDialog) onFailure(request.configuration, startedAt, e)
                throw e
            } finally {
                synchronized(lock) { lookups.removeFlight(key, request) }
                order.end(request.cacheKey, request.seq)
                // Whoever relied on it may still have nothing
                onSingleEnded(request.cacheKey)
            }
        }
        return Flight(request, answer).also { lookups[key] = it }
    }

    suspend fun awaitSharedMatch(request: ScoreRequest, runMatch: suspend () -> ScoreEntry): ScoreEntry {
        val key = FlightKey(request.cacheKey, request.query, request.configuration)
        val flight = synchronized(lock) {
            matches[key]?.takeIf { isValid(it.request) } ?: run {
                val answer = scope.async(start = CoroutineStart.LAZY) {
                    try {
                        runMatch()
                    } finally {
                        synchronized(lock) { matches.removeFlight(key, request) }
                    }
                }
                Flight(request, answer).also { matches[key] = it }
            }
        }
        flight.answer.start()
        return flight.answer.await()
    }

    private fun newRequest(key: FlightKey, explicit: Boolean = false) = ScoreRequest(
        query = key.query,
        configuration = key.configuration,
        autoGeneration = currentAutoGeneration(),
        seq = order.begin(key.cacheKey),
        startedByDialog = explicit,
    )

    /** Not once a newer flight has taken its place. */
    private fun <T> HashMap<FlightKey, Flight<T>>.removeFlight(key: FlightKey, request: ScoreRequest) {
        if (this[key]?.request === request) remove(key)
    }

    /**
     * Whether the answer may still be used. Not that of an automatic request from before scores were switched off, nor
     * one that comes after a later answer or a choice of the user.
     */
    private fun isValid(request: ScoreRequest): Boolean =
        request.configuration == currentConfiguration() &&
            (request.isExplicit || request.autoGeneration == currentAutoGeneration()) &&
            !order.isOvertaken(request.cacheKey, request.seq)

    private fun isCoveredByInFlightLocked(cacheKey: String, query: ScoreQuery): Boolean =
        (matches.values.asSequence() + lookups.values).map { it.request }.any { request ->
            request.cacheKey == cacheKey && querySatisfies(request.query, query) && isValid(request)
        }

    private suspend fun drainBatches(self: Job?) {
        while (true) {
            val batch = synchronized(lock) {
                // Cancelled just after its answer came: what is pending now belongs to the next job
                if (batchJob !== self) return
                if (!isActive() || isBackingOff()) pending.clear()
                takeBatchLocked().ifEmpty {
                    batchJob = null
                    return
                }
            }

            val startedAt = clock()
            try {
                executeBatch(batch)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                onFailure(batch.first().request.configuration, startedAt, e)
            } finally {
                synchronized(lock) {
                    for (item in batch) {
                        val request = item.request
                        matches.removeFlight(FlightKey(request.cacheKey, request.query, request.configuration), request)
                    }
                }
                batch.forEach { order.end(it.request.cacheKey, it.request.seq) }
            }
        }
    }

    private fun takeBatchLocked(): List<BatchItem> {
        val configuration = currentConfiguration()
        val taken = ArrayList<BatchItem>()
        val iterator = pending.entries.iterator()
        while (iterator.hasNext() && taken.size < ScoresClient.MAX_BATCH_SIZE) {
            val (cacheKey, query) = iterator.next()
            iterator.remove()
            val best = bestSlotQuery(cacheKey) ?: continue
            if (!querySatisfies(query, best) || isCoveredByInFlightLocked(cacheKey, query)) continue
            val key = FlightKey(cacheKey, query, configuration)
            val item = BatchItem(newRequest(key))
            matches[key] = Flight(item.request, item.answer)
            taken += item
        }
        return taken
    }
}
