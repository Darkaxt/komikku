package eu.kanade.tachiyomi.data.scores

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred

/** One title that is asked for, with what was valid when it began. */
internal class ScoreRequest(
    val query: ScoreQuery,
    val connection: ScoresConnection,
    val autoGeneration: Long,
    val seq: Long,
    val startedByDialog: Boolean = false,
) {
    val cacheKey: String = query.key.serialize()

    /** Whether a dialog waits for it: it then goes on while scores are off or resting. */
    @Volatile
    var isExplicit: Boolean = startedByDialog
        private set

    fun joinFromDialog() {
        isExplicit = true
    }
}

/** A title in a batch. Its [answer] is shared with requests for the same title. */
internal class BatchItem(val request: ScoreRequest) {
    val answer = CompletableDeferred<ScoreEntry>()
}

internal class StaleLookupException : Exception("stale lookup")

/**
 * Single-entry and batch lookup against the scores server, shared by both
 * the explicit "Scores" dialog and the quiet title-page/cover paths.
 */
internal class ScoresLookup(
    private val client: ScoresClient,
    private val diskCache: ScoresDiskCache,
    private val isStillCurrent: (ScoreRequest) -> Boolean,
    private val isBackingOff: () -> Boolean,
    private val store: (List<Pair<ScoreRequest, ScoreEntry>>) -> Unit,
    private val invalidate: (ScoreRequest) -> Unit,
    private val awaitSharedMatch: suspend (ScoreRequest, runMatch: suspend () -> ScoreEntry) -> ScoreEntry,
    private val onSuccess: (configuration: Long, startedAt: Long) -> Unit,
    private val onFailure: (configuration: Long, startedAt: Long, error: Throwable) -> Unit,
    private val clock: () -> Long,
) {
    sealed interface Outcome {
        data class Entry(val entry: ScoreEntry) : Outcome
        data object NothingFound : Outcome
        data object LinkedEntryNotFound : Outcome
        data object Stale : Outcome
    }

    suspend fun lookupSingle(request: ScoreRequest): Outcome = try {
        lookUp(request)
    } catch (_: StaleLookupException) {
        Outcome.Stale
    }

    private suspend fun lookUp(request: ScoreRequest): Outcome {
        val linkedId = request.query.ids?.mangabaka
        val id = linkedId
            ?: diskCache.get(request.cacheKey)?.takeIf { diskCache.isSatisfiedBy(it, request.query) }?.entry?.id
            ?: matchShared(request).id
            ?: return nothingFound(request)

        refresh(request, id)?.let { return found(request, it) }

        if (linkedId != null) {
            // Linked entry disappeared on the server: show nothing, keep the link so the user can repair it.
            nothingFound(request)
            return Outcome.LinkedEntryNotFound
        }

        // 404 for automatic match: clear old cache/slot and re-match once.
        invalidate(request)
        val rematched = match(request)
        val newId = rematched.id ?: return nothingFound(request)
        val detail = if (newId != id) refresh(request, newId) else null
        return found(request, detail ?: rematched)
    }

    private fun found(request: ScoreRequest, entry: ScoreEntry): Outcome {
        store(listOf(request to entry))
        return Outcome.Entry(entry)
    }

    private fun nothingFound(request: ScoreRequest): Outcome {
        store(listOf(request to ScoreEntry(status = ScoreStatus.NONE)))
        return Outcome.NothingFound
    }

    /** Null when the server has no such entry. */
    private suspend fun refresh(request: ScoreRequest, id: Long): ScoreEntry? = ask(request) {
        client.refresh(id, request.connection.server)
    }

    private suspend fun matchShared(request: ScoreRequest): ScoreEntry {
        val matched = try {
            awaitSharedMatch(request) { match(request) }
        } catch (_: StaleLookupException) {
            // The batch it was shared with has ended early, which says nothing about this request
            match(request)
        }
        if (!isStillCurrent(request)) throw StaleLookupException()
        return matched
    }

    private suspend fun match(request: ScoreRequest): ScoreEntry {
        val primary = matchOnce(request, useFallbackTitle = false)
        return if (canFallBack(request, primary)) matchOnce(request, useFallbackTitle = true) else primary
    }

    private suspend fun matchOnce(request: ScoreRequest, useFallbackTitle: Boolean): ScoreEntry = ask(request) {
        client.match(listOf(buildMatchItem("0", request.query, useFallbackTitle)), request.connection.server)["0"]
            ?: throw ScoresException("unexpected answer")
    }

    private suspend fun <T> ask(request: ScoreRequest, question: suspend () -> T): T {
        if (!mayAsk(request)) throw StaleLookupException()
        val startedAt = clock()
        val answer = question()
        if (!isStillCurrent(request)) throw StaleLookupException()
        onSuccess(request.connection.number, startedAt)
        return answer
    }

    private fun mayAsk(request: ScoreRequest): Boolean =
        isStillCurrent(request) && (request.isExplicit || !isBackingOff())

    private fun canFallBack(request: ScoreRequest, primary: ScoreEntry): Boolean =
        primary.status == ScoreStatus.NONE &&
            request.query.fallbackTitle != null &&
            request.query.ids?.mangabaka == null

    suspend fun executeBatch(batch: List<BatchItem>) {
        try {
            val answers = matchAll(batch, useFallbackTitle = false) ?: return
            val found = ArrayList<Pair<ScoreRequest, ScoreEntry>>(batch.size)
            fun settle(item: BatchItem, entry: ScoreEntry) {
                item.answer.complete(entry)
                found += item.request to entry
            }

            val (withoutMatch, settled) = batch.zip(answers).partition { (item, entry) ->
                canFallBack(item.request, entry)
            }
            settled.forEach { (item, entry) -> settle(item, entry) }

            val fallback = withoutMatch.map { (item, _) -> item }.filter { mayAsk(it.request) }
            if (fallback.isNotEmpty()) {
                val fallbackAnswers = matchAll(fallback, useFallbackTitle = true).orEmpty()
                fallback.zip(fallbackAnswers).forEach { (item, entry) -> settle(item, entry) }
            }
            store(found)
        } finally {
            batch.forEach { it.answer.completeExceptionally(StaleLookupException()) }
        }
    }

    /** Null when there was no usable answer. */
    private suspend fun matchAll(batch: List<BatchItem>, useFallbackTitle: Boolean): List<ScoreEntry>? {
        val connection = batch.first().request.connection
        val startedAt = clock()
        val answers = try {
            client.match(
                batch.mapIndexed { index, item ->
                    buildMatchItem(index.toString(), item.request.query, useFallbackTitle)
                },
                connection.server,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            batch.forEach { it.answer.completeExceptionally(e) }
            onFailure(connection.number, startedAt, e)
            return null
        }
        onSuccess(connection.number, startedAt)
        return batch.indices.map { answers[it.toString()] ?: throw ScoresException("unexpected answer") }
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
    if (asked.ids?.takeUnless { it.isEmpty() } != needed.ids?.takeUnless { it.isEmpty() }) return false
    if (needed.author != null && asked.author != needed.author) return false
    return true
}
