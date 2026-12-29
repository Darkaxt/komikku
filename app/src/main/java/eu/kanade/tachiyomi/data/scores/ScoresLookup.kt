package eu.kanade.tachiyomi.data.scores

import kotlinx.coroutines.CancellationException

/**
 * Single-entry and batch lookup against the scores server, shared by both
 * the explicit "Scores" dialog and the quiet title-page/cover paths.
 */
internal class ScoresLookup(
    private val client: ScoresClient,
    private val diskCache: ScoresDiskCache,
    private val currentGeneration: () -> Long,
    private val isStillCurrent: (cacheKey: String, query: ScoreQuery, generation: Long) -> Boolean,
    private val storeAndEmit: (cacheKey: String, entry: ScoreEntry, query: ScoreQuery) -> Unit,
    private val emitToSlot: (cacheKey: String, entry: ScoreEntry) -> Unit,
    private val clearActiveSlot: (cacheKey: String, query: ScoreQuery) -> Unit,
    private val onSuccess: () -> Unit,
    private val onBackoffFailure: (generation: Long, startedAt: Long, error: Throwable) -> Unit,
    private val clock: () -> Long,
) {
    sealed interface Outcome {
        data class Entry(val entry: ScoreEntry) : Outcome
        data object NothingFound : Outcome
        data object LinkedEntryNotFound : Outcome
        data object Stale : Outcome
    }

    suspend fun lookupSingle(query: ScoreQuery, generation: Long): Outcome {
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
            val matched = matchWithFallback(query)
            if (!isStillCurrent(cacheKey, query, generation)) return Outcome.Stale
            if (matched.id == null || matched.status == ScoreStatus.NONE) {
                storeAndEmit(cacheKey, matched, query)
                return Outcome.NothingFound
            }
            matched.id
        }

        val refreshed = client.refresh(resolvedId)
        if (!isStillCurrent(cacheKey, query, generation)) return Outcome.Stale
        onSuccess()

        if (refreshed != null) {
            storeAndEmit(cacheKey, refreshed, query)
            return Outcome.Entry(refreshed)
        }

        // 404: entry was merged or removed on the server — clear both cache and active observer slot.
        diskCache.remove(cacheKey)
        clearActiveSlot(cacheKey, query)
        if (linkedId != null) return Outcome.LinkedEntryNotFound

        val rematched = matchWithFallback(query)
        if (!isStillCurrent(cacheKey, query, generation)) return Outcome.Stale
        if (rematched.id == null || rematched.status == ScoreStatus.NONE) {
            storeAndEmit(cacheKey, rematched, query)
            return Outcome.NothingFound
        }
        val finalEntry = if (rematched.id != resolvedId) {
            client.refresh(rematched.id) ?: rematched
        } else {
            rematched
        }
        if (!isStillCurrent(cacheKey, query, generation)) return Outcome.Stale
        storeAndEmit(cacheKey, finalEntry, query)
        return Outcome.Entry(finalEntry)
    }

    private suspend fun matchWithFallback(query: ScoreQuery): ScoreEntry {
        val primary = client.match(
            listOf(
                MatchRequestItem(
                    ref = "0",
                    title = query.title,
                    author = query.author,
                    ids = query.ids,
                ),
            ),
        )["0"] ?: ScoreEntry(status = ScoreStatus.NONE)

        if (primary.status == ScoreStatus.NONE && query.fallbackTitle != null) {
            return client.match(
                listOf(
                    MatchRequestItem(
                        ref = "0",
                        title = query.fallbackTitle,
                        author = query.author,
                        ids = query.ids,
                    ),
                ),
            )["0"] ?: ScoreEntry(status = ScoreStatus.NONE)
        }
        return primary
    }

    suspend fun executeBatch(
        batch: List<Pair<String, ScoreQuery>>,
        generation: Long,
    ) {
        val startedAt = clock()
        val requestItems = batch.mapIndexed { index, (_, q) ->
            MatchRequestItem(
                ref = index.toString(),
                title = q.title,
                author = q.author,
                ids = q.ids,
            )
        }
        val responseMap = try {
            client.match(requestItems)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            onBackoffFailure(generation, startedAt, e)
            return
        }

        if (currentGeneration() != generation) return
        onSuccess()

        val fallbackQueries = mutableListOf<Pair<String, ScoreQuery>>()
        val toStore = LinkedHashMap<String, Pair<ScoreEntry, ScoreQuery?>>(batch.size)

        batch.forEachIndexed { index, (cacheKey, query) ->
            if (!isStillCurrent(cacheKey, query, generation)) return@forEachIndexed
            val entry = responseMap[index.toString()] ?: ScoreEntry(status = ScoreStatus.NONE)
            if (entry.status == ScoreStatus.NONE && query.fallbackTitle != null) {
                fallbackQueries.add(cacheKey to query)
            } else {
                toStore[cacheKey] = entry to query
            }
        }

        if (fallbackQueries.isNotEmpty() && currentGeneration() == generation) {
            val fallbackStartedAt = clock()
            val fallbackItems = fallbackQueries.mapIndexed { index, (_, q) ->
                MatchRequestItem(
                    ref = index.toString(),
                    title = q.fallbackTitle!!,
                    author = q.author,
                    ids = q.ids,
                )
            }
            val fallbackMap = try {
                client.match(fallbackItems)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                onBackoffFailure(generation, fallbackStartedAt, e)
                null
            }
            if (currentGeneration() != generation) return
            if (fallbackMap != null) {
                fallbackQueries.forEachIndexed { index, (cacheKey, query) ->
                    if (isStillCurrent(cacheKey, query, generation)) {
                        val entry = fallbackMap[index.toString()] ?: ScoreEntry(status = ScoreStatus.NONE)
                        toStore[cacheKey] = entry to query
                    }
                }
            }
        }

        if (currentGeneration() != generation || toStore.isEmpty()) return
        diskCache.putAll(toStore)
        for ((cacheKey, pair) in toStore) {
            val (entry, query) = pair
            if (query != null && isStillCurrent(cacheKey, query, generation)) {
                emitToSlot(cacheKey, entry)
            }
        }
    }
}

private val BACKOFF_HTTP_CODES = setOf(401, 403, 429, 503)

internal fun isBackoffFailure(error: Throwable): Boolean = when (error) {
    is ScoresException -> error.httpCode == null || error.httpCode in BACKOFF_HTTP_CODES
    else -> true
}

internal fun querySatisfies(asked: ScoreQuery, needed: ScoreQuery): Boolean {
    if (asked.title != needed.title) return false
    if (needed.ids != null && !needed.ids.isEmpty()) {
        if (asked.ids != needed.ids) return false
    } else if (asked.ids?.mangabaka != null) {
        return false
    }
    if (needed.author != null && asked.author != needed.author) return false
    return true
}
