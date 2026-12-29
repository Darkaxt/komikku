package eu.kanade.tachiyomi.data.comments

import eu.kanade.tachiyomi.data.scores.ScoreServer
import eu.kanade.tachiyomi.data.scores.ScoresBackoff
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.launch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Coordinates in-flight `/comments` requests:
 * - Deduplicates concurrent collectors per `(serverAddress, cacheKey)`.
 * - Each flight carries the [refreshTick] it was started for: a forced collector joins an active
 *   flight whose tick is at least its own, and replaces only an older one.
 * - Collectors on a replaced flight automatically follow the replacement flight's states.
 * - Decides termination and removes from [activeFlights] atomically under [lock].
 */
@OptIn(ExperimentalCoroutinesApi::class)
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
        val refreshTick: Long,
        val state: MutableStateFlow<CommentsState>,
        val replacedBy: MutableStateFlow<Flight?> = MutableStateFlow(null),
        val collectors: AtomicInteger = AtomicInteger(0),
    ) {
        /** One for each who asked. Several titles can share a question, and a correction of one is none of the others. */
        val matchChecks = CopyOnWriteArrayList<() -> Boolean>()

        @Volatile
        var retrySleepJob: Job? = null

        @Volatile
        var job: Job? = null
    }

    private val lock = Any()
    private val activeFlights = HashMap<FlightKey, Flight>()

    fun collectFlight(
        server: ScoreServer,
        serverGen: Long,
        cacheKey: String,
        req: CommentsRequest,
        cached: CommentsDiskCache.CachedComments?,
        refreshTick: Long = 0L,
        forceNew: Boolean = false,
        isMatchCurrent: () -> Boolean = { true },
    ): Flow<CommentsState> {
        val key = FlightKey(server.address, cacheKey)
        val flight = synchronized(lock) {
            val existing = activeFlights[key]
            val canJoin = existing != null && (!forceNew || existing.refreshTick >= refreshTick)
            if (canJoin) {
                existing!!.collectors.incrementAndGet()
                existing.matchChecks += isMatchCurrent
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
                    refreshTick = refreshTick,
                    state = MutableStateFlow(initial),
                    collectors = AtomicInteger(1),
                )
                activeFlights[key] = created
                created.matchChecks += isMatchCurrent
                if (existing != null) {
                    created.matchChecks += existing.matchChecks
                    existing.replacedBy.value = created
                }
                created.job = scope.launch {
                    runFlight(created, req, cached)
                }
                created
            }
        }

        return followFlight(flight, alreadyIncremented = true)
    }

    private fun followFlight(flight: Flight, alreadyIncremented: Boolean): Flow<CommentsState> {
        if (!alreadyIncremented) {
            flight.collectors.incrementAndGet()
        }
        return flight.replacedBy
            .flatMapLatest { next ->
                if (next != null) {
                    followFlight(next, alreadyIncremented = false)
                } else {
                    flight.state
                }
            }
            .onCompletion {
                val remaining = flight.collectors.decrementAndGet()
                if (remaining <= 0) {
                    flight.retrySleepJob?.cancel()
                }
            }
    }

    private fun isCurrentFlight(flight: Flight): Boolean = synchronized(lock) { isCurrentLocked(flight) }

    /** False after another flight took over, for another server, and once the title's match was corrected. */
    private fun isCurrentLocked(flight: Flight): Boolean = activeFlights[flight.key] === flight &&
        currentServer()?.address == flight.server.address &&
        flight.matchChecks.any { it() }

    private fun finishFlight(
        flight: Flight,
        finalState: CommentsState? = null,
        storeGroups: List<CommentGroup>? = null,
        storeSites: List<CommentSiteState>? = null,
        storeFreshUntil: Long = 0L,
    ) {
        val shouldStore = synchronized(lock) {
            val isCurrent = isCurrentLocked(flight)
            if (activeFlights[flight.key] === flight) {
                activeFlights.remove(flight.key)
            }
            if (isCurrent && finalState != null) {
                flight.state.value = finalState
            }
            isCurrent
        }
        if (shouldStore && storeGroups != null && storeSites != null) {
            diskCache.put(flight.key.cacheKey, storeGroups, storeSites, storeFreshUntil)
        }
    }

    private fun stopIfNoCollectors(
        flight: Flight,
        groups: List<CommentGroup>,
        sites: List<CommentSiteState>,
    ): Boolean {
        val stoppedAndCurrent = synchronized(lock) {
            if (flight.collectors.get() > 0) return false
            val isCurrent = isCurrentLocked(flight)
            if (activeFlights[flight.key] === flight) {
                activeFlights.remove(flight.key)
            }
            isCurrent
        }
        if (stoppedAndCurrent) {
            diskCache.put(flight.key.cacheKey, groups, sites, freshUntilMillis = 0L)
        }
        return true
    }

    private suspend fun runFlight(
        flight: Flight,
        req: CommentsRequest,
        cached: CommentsDiskCache.CachedComments?,
    ) {
        var latestGroups = cached?.groups.orEmpty()
        var latestSites = cached?.sites.orEmpty()
        var hasFreshResponse = false

        try {
            var attempt = 0
            while (attempt <= MAX_PENDING_RETRIES) {
                if (!isCurrentFlight(flight)) return

                val startedAt = clock()
                val res = try {
                    client.fetchComments(req, flight.server)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: CommentsNotSupportedException) {
                    if (isCurrentFlight(flight)) {
                        onUnsupportedServer(flight.server.address)
                    }
                    finishFlight(flight, CommentsState(phase = CommentsState.Phase.UNAVAILABLE))
                    return
                } catch (e: Exception) {
                    if (!isCurrentFlight(flight)) {
                        finishFlight(flight)
                        return
                    }
                    val phase = if (!isOnline()) {
                        CommentsState.Phase.OFFLINE
                    } else {
                        if (isCommentsBackoffFailure(e)) {
                            backoff.recordFailure(flight.serverGen, startedAt)
                        }
                        CommentsState.Phase.UNREACHABLE
                    }
                    finishFlight(
                        flight = flight,
                        finalState = CommentsState(latestGroups, latestSites, phase),
                        storeGroups = if (hasFreshResponse) latestGroups else null,
                        storeSites = if (hasFreshResponse) latestSites else null,
                        storeFreshUntil = 0L,
                    )
                    return
                }

                if (!isCurrentFlight(flight)) {
                    finishFlight(flight)
                    return
                }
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
                hasFreshResponse = true

                val hasPending = siteStates.any { it.result == CommentSiteState.Result.PENDING }
                val canRetry = hasPending && attempt < MAX_PENDING_RETRIES

                if (!canRetry) {
                    val storeFreshUntil = if (hasPending) 0L else res.freshUntilMillis
                    finishFlight(
                        flight = flight,
                        finalState = CommentsState(groups, siteStates, CommentsState.Phase.DONE),
                        storeGroups = groups,
                        storeSites = siteStates,
                        storeFreshUntil = storeFreshUntil,
                    )
                    return
                }

                if (stopIfNoCollectors(flight, groups, siteStates)) return

                synchronized(lock) {
                    if (activeFlights[flight.key] === flight) {
                        flight.state.value = CommentsState(groups, siteStates, CommentsState.Phase.PARTIAL)
                    } else {
                        return
                    }
                }

                attempt++
                val sleepJob = scope.launch { delay(pendingRetryMillis) }
                flight.retrySleepJob = sleepJob
                try {
                    sleepJob.join()
                } catch (_: CancellationException) {
                    // Collector left during sleep
                } finally {
                    flight.retrySleepJob = null
                }

                if (stopIfNoCollectors(flight, groups, siteStates)) return
            }
        } finally {
            synchronized(lock) {
                if (activeFlights[flight.key] === flight) {
                    activeFlights.remove(flight.key)
                }
            }
        }
    }

    companion object {
        const val MAX_PENDING_RETRIES = 2
    }
}
