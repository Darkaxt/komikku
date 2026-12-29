package eu.kanade.tachiyomi.data.scores

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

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
    private val isActive: () -> Boolean,
    private val isBackingOff: () -> Boolean,
    private val ensureBackoffWakeTimer: () -> Unit,
    private val currentGeneration: () -> Long,
    private val currentAutoGeneration: () -> Long,
    private val nextRequestSeq: () -> Long,
    private val hasActiveSlot: (cacheKey: String) -> Boolean,
    private val bestSlotQuery: (cacheKey: String) -> ScoreQuery?,
    private val onUnexpectedError: (generation: Long, startedAt: Long, error: Throwable) -> Unit,
    private val clock: () -> Long,
) {
    private class SingleFlight(
        val hasExplicitCaller: AtomicBoolean,
        val deferred: Deferred<ScoresLookup.Outcome>,
    )

    private val lock = Any()
    private val pending = LinkedHashMap<String, ScoreQuery>()
    private val inFlightMatches = HashMap<FlightKey, Deferred<ScoreEntry>>()
    private val inFlightRefreshes = HashMap<FlightKey, SingleFlight>()
    private var batchJob: Job? = null

    fun enqueue(
        cacheKey: String,
        query: ScoreQuery,
        executeBatch: suspend (
            batch: List<Pair<String, ScoreQuery>>,
            generation: Long,
            autoGeneration: Long,
            requestSeq: Long,
            matchDeferreds: Map<String, CompletableDeferred<ScoreEntry>>,
        ) -> Unit,
    ) {
        if (!isActive()) return
        if (isBackingOff()) {
            ensureBackoffWakeTimer()
            return
        }
        val currentConfig = currentGeneration()
        val jobToStart: Job? = synchronized(lock) {
            if (isCoveredByInFlightLocked(cacheKey, query, currentConfig)) return
            pending[cacheKey] = query
            if (batchJob == null || batchJob?.isCompleted == true) {
                scope.launch(start = CoroutineStart.LAZY) {
                    delay(batchWindowMillis)
                    drainBatches(coroutineContext[Job], executeBatch)
                }.also { batchJob = it }
            } else {
                null
            }
        }
        jobToStart?.start()
    }

    fun removePendingIfUnused(cacheKey: String) {
        synchronized(lock) {
            if (!hasActiveSlot(cacheKey)) {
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

    suspend fun runSharedSingleLookup(
        query: ScoreQuery,
        generation: Long,
        autoGeneration: Long,
        explicit: Boolean,
        runLookup: suspend (requestSeq: Long, isExplicit: () -> Boolean) -> ScoresLookup.Outcome,
    ): ScoresLookup.Outcome {
        val cacheKey = query.key.serialize()
        val flightKey = FlightKey(cacheKey, query, generation)
        var createdNew = false
        val flight = synchronized(lock) {
            val pendingQuery = pending[cacheKey]
            if (pendingQuery != null && querySatisfies(query, pendingQuery)) {
                pending.remove(cacheKey)
            }
            val existing = inFlightRefreshes[flightKey]
            if (existing != null) {
                if (explicit) {
                    existing.hasExplicitCaller.set(true)
                }
                existing
            } else {
                createdNew = true
                val explicitFlag = AtomicBoolean(explicit)
                val requestSeq = nextRequestSeq()
                val deferred = scope.async(start = CoroutineStart.LAZY) {
                    try {
                        runLookup(requestSeq, explicitFlag::get)
                    } finally {
                        synchronized(lock) {
                            if (inFlightRefreshes[flightKey]?.deferred === coroutineContext[Job]) {
                                inFlightRefreshes.remove(flightKey)
                            }
                        }
                    }
                }
                SingleFlight(explicitFlag, deferred).also { inFlightRefreshes[flightKey] = it }
            }
        }
        if (createdNew) {
            flight.deferred.start()
        }
        return flight.deferred.await()
    }

    suspend fun awaitSharedMatch(
        flightKey: FlightKey,
        runMatch: suspend () -> ScoreEntry,
    ): ScoreEntry {
        var createdNew = false
        val deferred = synchronized(lock) {
            inFlightMatches[flightKey] ?: run {
                createdNew = true
                scope.async(start = CoroutineStart.LAZY) {
                    try {
                        runMatch()
                    } finally {
                        synchronized(lock) {
                            if (inFlightMatches[flightKey] === coroutineContext[Job]) {
                                inFlightMatches.remove(flightKey)
                            }
                        }
                    }
                }.also { inFlightMatches[flightKey] = it }
            }
        }
        if (createdNew) {
            deferred.start()
        }
        return deferred.await()
    }

    private fun isCoveredByInFlightLocked(cacheKey: String, query: ScoreQuery, configuration: Long): Boolean {
        for (key in inFlightMatches.keys) {
            if (key.cacheKey == cacheKey &&
                key.configuration == configuration &&
                querySatisfies(key.query, query)
            ) {
                return true
            }
        }
        for (key in inFlightRefreshes.keys) {
            if (key.cacheKey == cacheKey &&
                key.configuration == configuration &&
                querySatisfies(key.query, query)
            ) {
                return true
            }
        }
        return false
    }

    private suspend fun drainBatches(
        self: Job?,
        executeBatch: suspend (
            batch: List<Pair<String, ScoreQuery>>,
            generation: Long,
            autoGeneration: Long,
            requestSeq: Long,
            matchDeferreds: Map<String, CompletableDeferred<ScoreEntry>>,
        ) -> Unit,
    ) {
        while (true) {
            val matchDeferreds = LinkedHashMap<String, CompletableDeferred<ScoreEntry>>()
            val registeredKeys = ArrayList<FlightKey>()
            var generation = 0L
            var autoGeneration = 0L
            var requestSeq = 0L

            val batch: List<Pair<String, ScoreQuery>> = synchronized(lock) {
                // Cancelled just after its answer came: what is pending now belongs to the next job
                if (batchJob !== self) return
                if (!isActive() || isBackingOff()) {
                    pending.clear()
                    batchJob = null
                    return
                }

                generation = currentGeneration()
                autoGeneration = currentAutoGeneration()
                requestSeq = nextRequestSeq()

                val iterator = pending.entries.iterator()
                val taken = ArrayList<Pair<String, ScoreQuery>>(min(pending.size, ScoresClient.MAX_BATCH_SIZE))
                while (iterator.hasNext() && taken.size < ScoresClient.MAX_BATCH_SIZE) {
                    val (k, q) = iterator.next()
                    iterator.remove()
                    val best = bestSlotQuery(k)
                    if (best != null &&
                        querySatisfies(q, best) &&
                        !isCoveredByInFlightLocked(k, q, generation)
                    ) {
                        val flightKey = FlightKey(k, q, generation)
                        val deferred = CompletableDeferred<ScoreEntry>()
                        inFlightMatches[flightKey] = deferred
                        matchDeferreds[k] = deferred
                        registeredKeys.add(flightKey)
                        taken.add(k to q)
                    }
                }
                if (taken.isEmpty()) {
                    batchJob = null
                    return
                }
                taken
            }

            val startedAt = clock()
            try {
                executeBatch(batch, generation, autoGeneration, requestSeq, matchDeferreds)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                onUnexpectedError(generation, startedAt, e)
            } finally {
                synchronized(lock) {
                    for (flightKey in registeredKeys) {
                        if (inFlightMatches[flightKey] === matchDeferreds[flightKey.cacheKey]) {
                            inFlightMatches.remove(flightKey)
                        }
                    }
                }
            }
        }
    }
}
