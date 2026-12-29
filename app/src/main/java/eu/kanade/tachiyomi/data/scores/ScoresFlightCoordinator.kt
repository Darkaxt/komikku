package eu.kanade.tachiyomi.data.scores

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

/**
 * Coordinates pending batch queuing and deduplication of in-flight match/refresh requests
 * across concurrent observers, automatic refreshes, and explicit dialog lookups.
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
) {
    private class SingleFlight(
        val hasExplicitCaller: AtomicBoolean,
        val deferred: Deferred<ScoresLookup.Outcome>,
    )

    private val mutex = Mutex()
    private val pending = LinkedHashMap<String, ScoreQuery>()
    private val inFlightMatches = HashMap<FlightKey, Deferred<ScoreEntry>>()
    private val inFlightRefreshes = HashMap<FlightKey, SingleFlight>()
    private var batchJob: Job? = null

    suspend fun enqueue(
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
        mutex.withLock {
            if (isCoveredByInFlightLocked(cacheKey, query, currentConfig)) return
            pending[cacheKey] = query
            if (batchJob?.isActive != true) {
                batchJob = scope.launch {
                    delay(batchWindowMillis)
                    drainBatches(executeBatch)
                }
            }
        }
    }

    fun removePendingIfUnused(cacheKey: String) {
        scope.launch {
            mutex.withLock {
                if (!hasActiveSlot(cacheKey)) {
                    pending.remove(cacheKey)
                }
            }
        }
    }

    fun clearPending() {
        scope.launch {
            mutex.withLock {
                pending.clear()
                batchJob?.cancel()
                batchJob = null
            }
        }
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
        val flight = mutex.withLock {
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
                val explicitFlag = AtomicBoolean(explicit)
                val requestSeq = nextRequestSeq()
                val deferred = scope.async {
                    try {
                        runLookup(requestSeq, explicitFlag::get)
                    } finally {
                        mutex.withLock {
                            if (inFlightRefreshes[flightKey]?.deferred === coroutineContext[Job]) {
                                inFlightRefreshes.remove(flightKey)
                            }
                        }
                    }
                }
                SingleFlight(explicitFlag, deferred).also { inFlightRefreshes[flightKey] = it }
            }
        }
        return flight.deferred.await()
    }

    suspend fun awaitSharedMatch(
        flightKey: FlightKey,
        runMatch: suspend () -> ScoreEntry,
    ): ScoreEntry {
        val deferred = mutex.withLock {
            inFlightMatches[flightKey] ?: scope.async {
                try {
                    runMatch()
                } finally {
                    mutex.withLock {
                        if (inFlightMatches[flightKey] === coroutineContext[Job]) {
                            inFlightMatches.remove(flightKey)
                        }
                    }
                }
            }.also { inFlightMatches[flightKey] = it }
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
        executeBatch: suspend (
            batch: List<Pair<String, ScoreQuery>>,
            generation: Long,
            autoGeneration: Long,
            requestSeq: Long,
            matchDeferreds: Map<String, CompletableDeferred<ScoreEntry>>,
        ) -> Unit,
    ) {
        while (true) {
            if (!isActive() || isBackingOff()) {
                mutex.withLock { pending.clear() }
                return
            }

            val generation = currentGeneration()
            val autoGeneration = currentAutoGeneration()
            val requestSeq = nextRequestSeq()
            val matchDeferreds = LinkedHashMap<String, CompletableDeferred<ScoreEntry>>()
            val registeredKeys = ArrayList<FlightKey>()

            val batch: List<Pair<String, ScoreQuery>> = mutex.withLock {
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
                taken
            }

            if (batch.isEmpty()) return

            try {
                executeBatch(batch, generation, autoGeneration, requestSeq, matchDeferreds)
            } finally {
                mutex.withLock {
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
