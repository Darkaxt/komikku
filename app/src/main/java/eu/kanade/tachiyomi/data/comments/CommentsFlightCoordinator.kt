package eu.kanade.tachiyomi.data.comments

import eu.kanade.tachiyomi.data.scores.ScoreServer
import eu.kanade.tachiyomi.data.scores.ScoresBackoff
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Coordinates in-flight `/comments` requests: deduplication across concurrent collectors,
 * per-flight collector counting (stopping `pending` retries when the last collector leaves while
 * letting an active HTTP call finish and store), per-key `finally` removal, and server-bound
 * late-answer filtering.
 */
internal class CommentsFlightCoordinator(
    private val scope: CoroutineScope,
    private val client: CommentsClient,
    private val diskCache: CommentsDiskCache,
    private val backoff: ScoresBackoff,
    private val currentServer: () -> ScoreServer?,
    private val currentServerGen: () -> Long,
    private val isOnline: () -> Boolean,
    private val onUnsupportedServer: (String) -> Unit,
    private val siteNameLookup: () -> Map<String, String>,
    private val pendingRetryMillis: Long,
    private val clock: () -> Long,
) {
    private data class FlightKey(val serverAddress: String, val cacheKey: String)

    private class Flight(
        val key: FlightKey,
        val server: ScoreServer,
        val serverGen: Long,
        val state: MutableStateFlow<CommentsState>,
        val collectors: AtomicInteger = AtomicInteger(0),
    ) {
        @Volatile
        var retrySleepJob: Job? = null

        @Volatile
        var job: Job? = null
    }

    private val lock = Any()
    private val activeFlights = ConcurrentHashMap<FlightKey, Flight>()

    fun hasActiveFlights(): Boolean = activeFlights.values.any { it.collectors.get() > 0 }

    fun collectFlight(
        server: ScoreServer,
        serverGen: Long,
        cacheKey: String,
        req: CommentsRequest,
        cached: CommentsDiskCache.CachedComments?,
        forceNew: Boolean = false,
    ): Flow<CommentsState> {
        val key = FlightKey(server.address, cacheKey)
        val flight = synchronized(lock) {
            val existing = if (forceNew) null else activeFlights[key]
            if (existing != null) {
                existing.collectors.incrementAndGet()
                existing
            } else {
                val initial = if (cached != null) {
                    CommentsState(cached.groups, cached.sites, CommentsState.Phase.PARTIAL)
                } else {
                    CommentsState(phase = CommentsState.Phase.LOADING)
                }
                val created = Flight(
                    key = key,
                    server = server,
                    serverGen = serverGen,
                    state = MutableStateFlow(initial),
                    collectors = AtomicInteger(1),
                )
                activeFlights[key] = created
                created.job = scope.launch {
                    runFlight(created, req, cached)
                }
                created
            }
        }

        return flight.state.onCompletion {
            val remaining = flight.collectors.decrementAndGet()
            if (remaining <= 0) {
                // Stop waiting for next pending retry, but let an in-flight HTTP call finish & store
                flight.retrySleepJob?.cancel()
            }
        }
    }

    private suspend fun runFlight(
        flight: Flight,
        req: CommentsRequest,
        cached: CommentsDiskCache.CachedComments?,
    ) {
        var latestGroups = cached?.groups.orEmpty()
        var latestSites = cached?.sites.orEmpty()
        var hasFreshResponse = false
        var latestFreshUntil = 0L

        try {
            var attempt = 0
            while (attempt <= MAX_PENDING_RETRIES) {
                if (currentServer()?.address != flight.server.address) return

                val startedAt = clock()
                val res = try {
                    client.fetchComments(req, flight.server)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: CommentsNotSupportedException) {
                    if (currentServer()?.address == flight.server.address) {
                        onUnsupportedServer(flight.server.address)
                        flight.state.value = CommentsState(phase = CommentsState.Phase.UNAVAILABLE)
                    }
                    return
                } catch (e: Exception) {
                    if (currentServer()?.address != flight.server.address) return
                    if (!isOnline()) {
                        flight.state.value = CommentsState(
                            groups = latestGroups,
                            sites = latestSites,
                            phase = CommentsState.Phase.OFFLINE,
                        )
                    } else {
                        if (isCommentsBackoffFailure(e)) {
                            backoff.recordFailure(flight.serverGen, startedAt)
                        }
                        flight.state.value = CommentsState(
                            groups = latestGroups,
                            sites = latestSites,
                            phase = CommentsState.Phase.UNREACHABLE,
                        )
                    }
                    if (hasFreshResponse) {
                        // Store partial result as non-fresh so next look asks again
                        diskCache.put(flight.key.cacheKey, latestGroups, latestSites, freshUntilMillis = 0L)
                    }
                    return
                }

                // Discard late answer if server changed while in flight
                if (currentServer()?.address != flight.server.address) return
                backoff.recordSuccess(flight.serverGen, startedAt)

                val siteNames = siteNameLookup()
                val siteStates = res.sites.map { st ->
                    CommentSiteState(
                        site = st.site,
                        name = siteNames[st.site] ?: st.site,
                        result = st.result,
                        pick = st.pick,
                    )
                }
                val groups = CommentsRequestBuilder.annotatePickedGroups(res.groups, req)
                latestGroups = groups
                latestSites = siteStates
                latestFreshUntil = res.freshUntilMillis
                hasFreshResponse = true

                val hasPending = siteStates.any { it.result == CommentSiteState.Result.PENDING }
                val willRetry = hasPending && attempt < MAX_PENDING_RETRIES && flight.collectors.get() > 0
                val phase = if (willRetry) CommentsState.Phase.PARTIAL else CommentsState.Phase.DONE
                flight.state.value = CommentsState(groups = groups, sites = siteStates, phase = phase)

                if (!willRetry) {
                    // Never store an answer with pending sites as fresh
                    val storeFreshUntil = if (hasPending) 0L else latestFreshUntil
                    diskCache.put(flight.key.cacheKey, groups, siteStates, storeFreshUntil)
                    return
                }

                attempt++
                val sleepJob = scope.launch { delay(pendingRetryMillis) }
                flight.retrySleepJob = sleepJob
                try {
                    sleepJob.join()
                } catch (_: CancellationException) {
                    // Collector left during sleep: store as non-fresh and stop retrying
                    if (currentServer()?.address == flight.server.address) {
                        diskCache.put(flight.key.cacheKey, latestGroups, latestSites, freshUntilMillis = 0L)
                    }
                    return
                } finally {
                    flight.retrySleepJob = null
                }
                if (flight.collectors.get() <= 0) {
                    if (currentServer()?.address == flight.server.address) {
                        diskCache.put(flight.key.cacheKey, latestGroups, latestSites, freshUntilMillis = 0L)
                    }
                    return
                }
            }
        } finally {
            // Remove only ourselves, never a newer flight for the same key
            activeFlights.remove(flight.key, flight)
        }
    }

    companion object {
        const val MAX_PENDING_RETRIES = 2
    }
}
