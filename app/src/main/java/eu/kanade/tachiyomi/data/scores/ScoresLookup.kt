package eu.kanade.tachiyomi.data.scores

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred

internal data class FlightKey(
    val cacheKey: String,
    val query: ScoreQuery,
    val configuration: Long,
)

internal class StaleLookupException : Exception("stale lookup")

/**
 * Single-entry and batch lookup against the scores server, shared by both
 * the explicit "Scores" dialog and the quiet title-page/cover paths.
 */
internal class ScoresLookup(
    private val client: ScoresClient,
    private val diskCache: ScoresDiskCache,
    private val isBatchActive: (generation: Long, autoGeneration: Long) -> Boolean,
    private val isStillCurrent: (cacheKey: String, query: ScoreQuery, generation: Long, autoGeneration: Long, explicit: Boolean) -> Boolean,
    private val storeAndEmit: (cacheKey: String, entry: ScoreEntry, query: ScoreQuery, generation: Long, autoGeneration: Long, requestSeq: Long, explicit: Boolean) -> Unit,
    private val storeAndEmitBatch: (entries: Map<String, Pair<ScoreEntry, ScoreQuery>>, generation: Long, autoGeneration: Long, requestSeq: Long) -> Unit,
    private val invalidateSlotAndCache: (cacheKey: String, query: ScoreQuery, requestSeq: Long) -> Unit,
    private val awaitSharedMatch: suspend (flightKey: FlightKey, runMatch: suspend () -> ScoreEntry) -> ScoreEntry,
    private val onSuccess: (generation: Long, startedAt: Long) -> Unit,
    private val onBackoffFailure: (generation: Long, startedAt: Long, error: Throwable) -> Unit,
    private val clock: () -> Long,
) {
    sealed interface Outcome {
        data class Entry(val entry: ScoreEntry) : Outcome
        data object NothingFound : Outcome
        data object LinkedEntryNotFound : Outcome
        data object Stale : Outcome
    }

    suspend fun lookupSingle(
        query: ScoreQuery,
        generation: Long,
        autoGeneration: Long,
        requestSeq: Long,
        isExplicit: () -> Boolean,
    ): Outcome {
        val cacheKey = query.key.serialize()
        val cached = diskCache.get(cacheKey)
        val cachedId = if (cached != null && diskCache.isSatisfiedBy(cached, query)) {
            cached.entry.id
        } else {
            null
        }
        val linkedId = query.ids?.mangabaka
        val existingId = linkedId ?: cachedId
        val resolvedId = existingId ?: run {
            if (!isStillCurrent(cacheKey, query, generation, autoGeneration, isExplicit())) {
                return Outcome.Stale
            }
            val flightKey = FlightKey(cacheKey, query, generation)
            val matched = try {
                awaitSharedMatch(flightKey) {
                    matchWithFallback(query, generation, autoGeneration, isExplicit)
                }
            } catch (_: StaleLookupException) {
                return Outcome.Stale
            }
            if (!isStillCurrent(cacheKey, query, generation, autoGeneration, isExplicit())) {
                return Outcome.Stale
            }
            if (matched.id == null || matched.status == ScoreStatus.NONE) {
                storeAndEmit(
                    cacheKey,
                    ScoreEntry(status = ScoreStatus.NONE),
                    query,
                    generation,
                    autoGeneration,
                    requestSeq,
                    isExplicit(),
                )
                return Outcome.NothingFound
            }
            matched.id
        }

        if (!isStillCurrent(cacheKey, query, generation, autoGeneration, isExplicit())) {
            return Outcome.Stale
        }
        val refreshStartedAt = clock()
        val refreshed = client.refresh(resolvedId)
        if (!isStillCurrent(cacheKey, query, generation, autoGeneration, isExplicit())) {
            return Outcome.Stale
        }
        onSuccess(generation, refreshStartedAt)

        if (refreshed != null) {
            storeAndEmit(cacheKey, refreshed, query, generation, autoGeneration, requestSeq, isExplicit())
            return Outcome.Entry(refreshed)
        }

        if (linkedId != null) {
            // Linked entry disappeared on the server: show nothing, keep the link so the user can repair it.
            storeAndEmit(
                cacheKey,
                ScoreEntry(status = ScoreStatus.NONE),
                query,
                generation,
                autoGeneration,
                requestSeq,
                isExplicit(),
            )
            return Outcome.LinkedEntryNotFound
        }

        // 404 for automatic match: clear old cache/slot and re-match once.
        invalidateSlotAndCache(cacheKey, query, requestSeq)
        if (!isStillCurrent(cacheKey, query, generation, autoGeneration, isExplicit())) {
            return Outcome.Stale
        }
        val rematched = try {
            matchWithFallback(query, generation, autoGeneration, isExplicit)
        } catch (_: StaleLookupException) {
            return Outcome.Stale
        }
        if (!isStillCurrent(cacheKey, query, generation, autoGeneration, isExplicit())) {
            return Outcome.Stale
        }
        if (rematched.id == null || rematched.status == ScoreStatus.NONE) {
            storeAndEmit(
                cacheKey,
                ScoreEntry(status = ScoreStatus.NONE),
                query,
                generation,
                autoGeneration,
                requestSeq,
                isExplicit(),
            )
            return Outcome.NothingFound
        }
        val finalEntry = if (rematched.id != resolvedId) {
            val secondRefreshStartedAt = clock()
            val detail = client.refresh(rematched.id)
            if (detail != null) {
                onSuccess(generation, secondRefreshStartedAt)
                detail
            } else {
                rematched
            }
        } else {
            rematched
        }
        if (!isStillCurrent(cacheKey, query, generation, autoGeneration, isExplicit())) {
            return Outcome.Stale
        }
        storeAndEmit(cacheKey, finalEntry, query, generation, autoGeneration, requestSeq, isExplicit())
        return Outcome.Entry(finalEntry)
    }

    private suspend fun matchWithFallback(
        query: ScoreQuery,
        generation: Long,
        autoGeneration: Long,
        isExplicit: () -> Boolean,
    ): ScoreEntry {
        val cacheKey = query.key.serialize()
        val startedAt = clock()
        val primary = client.match(listOf(buildMatchItem("0", query)))["0"]
            ?: throw ScoresException("unexpected answer")
        onSuccess(generation, startedAt)

        if (primary.status == ScoreStatus.NONE &&
            query.fallbackTitle != null &&
            query.ids?.mangabaka == null
        ) {
            if (!isStillCurrent(cacheKey, query, generation, autoGeneration, isExplicit())) {
                throw StaleLookupException()
            }
            val fallbackStartedAt = clock()
            val fallback = client.match(listOf(buildMatchItem("0", query, useFallbackTitle = true)))["0"]
                ?: throw ScoresException("unexpected answer")
            onSuccess(generation, fallbackStartedAt)
            return fallback
        }
        return primary
    }

    suspend fun executeBatch(
        batch: List<Pair<String, ScoreQuery>>,
        generation: Long,
        autoGeneration: Long,
        requestSeq: Long,
        matchDeferreds: Map<String, CompletableDeferred<ScoreEntry>>,
    ) {
        val startedAt = clock()
        val requestItems = batch.mapIndexed { index, (_, q) ->
            buildMatchItem(index.toString(), q)
        }
        try {
            val responseMap = try {
                client.match(requestItems)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                for (deferred in matchDeferreds.values) {
                    deferred.completeExceptionally(e)
                }
                onBackoffFailure(generation, startedAt, e)
                return
            }

            if (!isBatchActive(generation, autoGeneration)) return
            onSuccess(generation, startedAt)

            val fallbackQueries = mutableListOf<Pair<String, ScoreQuery>>()
            val toStore = LinkedHashMap<String, Pair<ScoreEntry, ScoreQuery>>(batch.size)

            batch.forEachIndexed { index, (cacheKey, query) ->
                val entry = responseMap[index.toString()] ?: throw ScoresException("unexpected answer")
                val canFallback = entry.status == ScoreStatus.NONE &&
                    query.fallbackTitle != null &&
                    query.ids?.mangabaka == null
                if (canFallback) {
                    if (isStillCurrent(cacheKey, query, generation, autoGeneration, false)) {
                        fallbackQueries.add(cacheKey to query)
                    }
                } else {
                    matchDeferreds[cacheKey]?.complete(entry)
                    if (isStillCurrent(cacheKey, query, generation, autoGeneration, false)) {
                        toStore[cacheKey] = entry to query
                    }
                }
            }

            if (fallbackQueries.isNotEmpty() && isBatchActive(generation, autoGeneration)) {
                val fallbackStartedAt = clock()
                val fallbackItems = fallbackQueries.mapIndexed { index, (_, q) ->
                    buildMatchItem(index.toString(), q, useFallbackTitle = true)
                }
                val fallbackMap = try {
                    client.match(fallbackItems)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    for ((cacheKey, _) in fallbackQueries) {
                        matchDeferreds[cacheKey]?.completeExceptionally(e)
                    }
                    onBackoffFailure(generation, fallbackStartedAt, e)
                    null
                }
                if (!isBatchActive(generation, autoGeneration)) return
                if (fallbackMap != null) {
                    onSuccess(generation, fallbackStartedAt)
                    fallbackQueries.forEachIndexed { index, (cacheKey, query) ->
                        val entry = fallbackMap[index.toString()] ?: throw ScoresException("unexpected answer")
                        matchDeferreds[cacheKey]?.complete(entry)
                        if (isStillCurrent(cacheKey, query, generation, autoGeneration, false)) {
                            toStore[cacheKey] = entry to query
                        }
                    }
                }
            }

            if (!isBatchActive(generation, autoGeneration) || toStore.isEmpty()) return
            storeAndEmitBatch(toStore, generation, autoGeneration, requestSeq)
        } finally {
            for (deferred in matchDeferreds.values) {
                if (!deferred.isCompleted) {
                    deferred.completeExceptionally(StaleLookupException())
                }
            }
        }
    }

    companion object {
        internal fun buildMatchItem(
            ref: String,
            query: ScoreQuery,
            useFallbackTitle: Boolean = false,
        ): MatchRequestItem {
            val linkedId = query.ids?.mangabaka
            if (linkedId != null) {
                return MatchRequestItem(
                    ref = ref,
                    title = null,
                    author = null,
                    ids = ScoreIds(mangabaka = linkedId),
                )
            }
            return MatchRequestItem(
                ref = ref,
                title = if (useFallbackTitle) query.fallbackTitle!! else query.title,
                author = query.author,
                ids = query.ids,
            )
        }
    }
}

internal fun querySatisfies(asked: ScoreQuery, needed: ScoreQuery): Boolean {
    val neededManual = needed.ids?.mangabaka
    val askedManual = asked.ids?.mangabaka
    if (neededManual != null) {
        return askedManual == neededManual
    }
    if (askedManual != null) return false
    if (asked.title != needed.title) return false
    val neededIds = needed.ids?.takeUnless { it.isEmpty() }
    if (neededIds != null && asked.ids != neededIds) return false
    if (needed.author != null && asked.author != needed.author) return false
    return true
}
