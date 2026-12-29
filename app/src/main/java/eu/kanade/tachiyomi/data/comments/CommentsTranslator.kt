package eu.kanade.tachiyomi.data.comments

import eu.kanade.tachiyomi.data.scores.ScoreServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * Coordinates on-demand comment translation while comments are collected.
 * Batches up to [MAX_BATCH_SIZE] items per `/comments/translate` call, retries `pending` after
 * `retry_after` while collected, never sends hidden passages unless revealed, and caches
 * translations per `(ref, commentId, rev, target)` and revealed passage.
 */
internal class CommentsTranslator(
    private val scope: CoroutineScope,
    private val client: CommentsClient,
    private val diskCache: CommentsDiskCache,
    private val preferences: CommentsPreferences,
    private val currentServer: () -> ScoreServer?,
    private val currentTarget: () -> String,
    private val currentGeneration: () -> Long,
    private val batchWindowMillis: Long = DEFAULT_BATCH_WINDOW_MILLIS,
) {
    private data class SlotKey(val ref: String, val id: String, val rev: String, val target: String)

    private class Slot(
        val ref: String,
        val comment: Comment,
        val target: String,
        val state: MutableStateFlow<Translation>,
    ) {
        var collectors: Int = 0
        var revealedPassages: MutableSet<Int> = LinkedHashSet()
        var pendingPassages: MutableSet<Int> = LinkedHashSet()
        var explicitFrom: String? = null
        var retryJob: Job? = null
        var inFlight: Boolean = false
        var manualRequested: Boolean = false
    }

    private val lock = Any()
    private val slots = ConcurrentHashMap<SlotKey, Slot>()
    private val pendingQueue = LinkedHashSet<SlotKey>()
    private var batchJob: Job? = null

    fun reset() {
        synchronized(lock) {
            batchJob?.cancel()
            batchJob = null
            pendingQueue.clear()
            for (slot in slots.values) {
                slot.retryJob?.cancel()
                slot.retryJob = null
                slot.inFlight = false
            }
            slots.clear()
        }
    }

    fun translation(ref: String, comment: Comment): Flow<Translation> {
        val target = currentTarget()
        val key = SlotKey(ref, comment.id, comment.rev, target)
        val slot = getOrCreateSlot(key, ref, comment, target)
        return slot.state
            .onStart {
                val shouldQueue = synchronized(lock) {
                    slot.collectors++
                    evaluateSlotLocked(key, slot)
                }
                if (shouldQueue) scheduleBatch()
            }
            .onCompletion {
                synchronized(lock) {
                    slot.collectors = (slot.collectors - 1).coerceAtLeast(0)
                    if (slot.collectors == 0) {
                        slot.retryJob?.cancel()
                        slot.retryJob = null
                        pendingQueue.remove(key)
                    }
                }
            }
    }

    fun translate(ref: String, comment: Comment, from: String? = null) {
        val target = currentTarget()
        val key = SlotKey(ref, comment.id, comment.rev, target)
        val slot = getOrCreateSlot(key, ref, comment, target)
        synchronized(lock) {
            slot.manualRequested = true
            slot.explicitFrom = from?.takeIf { it.isNotBlank() }
            slot.state.value = Translation.Running
            pendingQueue.add(key)
        }
        scheduleBatch()
    }

    fun reveal(ref: String, comment: Comment, number: Int) {
        val target = currentTarget()
        val key = SlotKey(ref, comment.id, comment.rev, target)
        val slot = getOrCreateSlot(key, ref, comment, target)
        val shouldQueue = synchronized(lock) {
            if (number in slot.revealedPassages) return@synchronized false
            val cached = diskCache.getTranslation(passageCacheKey(key, number))
            if (cached != null) {
                slot.revealedPassages.add(number)
                val merged = mergePassageIntoState(slot.state.value, number, cached.from, cached.text)
                slot.state.value = merged
                return@synchronized false
            }
            if (preferences.getTranslateMode() == CommentsTranslateMode.NEVER) {
                return@synchronized false
            }
            slot.pendingPassages.add(number)
            pendingQueue.add(key)
            true
        }
        if (shouldQueue) scheduleBatch()
    }

    private fun getOrCreateSlot(key: SlotKey, ref: String, comment: Comment, target: String): Slot {
        return slots.computeIfAbsent(key) {
            Slot(
                ref = ref,
                comment = comment,
                target = target,
                state = MutableStateFlow(initialStateFor(key, comment, target)),
            )
        }
    }

    private fun initialStateFor(key: SlotKey, comment: Comment, target: String): Translation {
        val mode = preferences.getTranslateMode()
        if (mode == CommentsTranslateMode.NEVER) return Translation.None
        if (comment.language != null && comment.language.equals(target, ignoreCase = true)) {
            return Translation.None
        }
        val cached = diskCache.getTranslation(visibleCacheKey(key))
        if (cached != null) return cached
        return when (mode) {
            CommentsTranslateMode.ON_TAP -> Translation.Offered(chooseLanguage = false)
            CommentsTranslateMode.AUTO -> Translation.Running
            CommentsTranslateMode.NEVER -> Translation.None
        }
    }

    private fun evaluateSlotLocked(key: SlotKey, slot: Slot): Boolean {
        val mode = preferences.getTranslateMode()
        if (mode == CommentsTranslateMode.NEVER) {
            slot.state.value = Translation.None
            return false
        }
        if (slot.comment.language != null && slot.comment.language.equals(slot.target, ignoreCase = true)) {
            slot.state.value = Translation.None
            return false
        }
        val cached = diskCache.getTranslation(visibleCacheKey(key))
        if (cached != null && slot.pendingPassages.isEmpty()) {
            slot.state.value = cached
            return false
        }
        if (mode == CommentsTranslateMode.ON_TAP && !slot.manualRequested && slot.pendingPassages.isEmpty()) {
            slot.state.value = Translation.Offered(chooseLanguage = false)
            return false
        }
        if (slot.inFlight) return false
        if (slot.state.value !is Translation.Done) {
            slot.state.value = Translation.Running
        }
        pendingQueue.add(key)
        return true
    }

    private fun scheduleBatch() {
        synchronized(lock) {
            if (batchJob?.isActive == true) return
            batchJob = scope.launch {
                if (batchWindowMillis > 0L) delay(batchWindowMillis)
                drainBatches()
            }
        }
    }

    private suspend fun drainBatches() {
        while (true) {
            val batch = synchronized(lock) {
                if (pendingQueue.isEmpty()) {
                    batchJob = null
                    return
                }
                val first = pendingQueue.first()
                val firstSlot = slots[first]
                val ref = first.ref
                val target = first.target
                val source = firstSlot?.explicitFrom
                val picked = pendingQueue
                    .filter { k ->
                        val s = slots[k]
                        k.ref == ref && k.target == target && s != null && s.explicitFrom == source &&
                            (s.collectors > 0 || s.manualRequested || s.pendingPassages.isNotEmpty())
                    }
                    .take(MAX_BATCH_SIZE)
                if (picked.isEmpty()) {
                    pendingQueue.remove(first)
                    emptyList()
                } else {
                    picked.forEach { k ->
                        pendingQueue.remove(k)
                        slots[k]?.inFlight = true
                    }
                    picked.mapNotNull { k -> slots[k]?.let { k to it } }
                }
            }
            if (batch.isEmpty()) continue
            executeBatch(batch)
        }
    }

    private suspend fun executeBatch(batch: List<Pair<SlotKey, Slot>>) {
        val server = currentServer() ?: run {
            markFailed(batch)
            return
        }
        val gen = currentGeneration()
        val ref = batch.first().first.ref
        val target = batch.first().first.target
        val source = batch.first().second.explicitFrom
        val items = batch.map { (key, slot) ->
            val reveal = synchronized(lock) { slot.pendingPassages.toList() }
            TranslateRequestItem(id = key.id, rev = key.rev, reveal = reveal)
        }

        val results = try {
            client.translate(ref = ref, items = items, target = target, source = source, server = server)
        } catch (e: CancellationException) {
            synchronized(lock) { batch.forEach { it.second.inFlight = false } }
            throw e
        } catch (_: Exception) {
            markFailed(batch)
            return
        }

        if (currentGeneration() != gen) {
            synchronized(lock) { batch.forEach { it.second.inFlight = false } }
            return
        }

        val byId = results.associateBy { it.id }
        for ((key, slot) in batch) {
            val res = byId[key.id]
            synchronized(lock) {
                slot.inFlight = false
                if (res == null) {
                    if (slot.state.value !is Translation.Done) slot.state.value = Translation.Failed
                } else {
                    applyResultLocked(key, slot, res, gen)
                }
            }
        }
    }

    private fun applyResultLocked(
        key: SlotKey,
        slot: Slot,
        res: TranslateResultItem,
        gen: Long,
    ) {
        when (res.state) {
            TranslateResultState.OK -> {
                val from = res.from ?: slot.explicitFrom ?: ""
                if (res.text != null) {
                    val done = Translation.Done(from = from, text = res.text)
                    diskCache.putTranslation(visibleCacheKey(key), done)
                    slot.state.value = done
                }
                for (passage in res.passages) {
                    slot.pendingPassages.remove(passage.number)
                    slot.revealedPassages.add(passage.number)
                    diskCache.putTranslation(
                        passageCacheKey(key, passage.number),
                        Translation.Done(from = from, text = passage.text),
                    )
                    slot.state.value = mergePassageIntoState(
                        slot.state.value,
                        passage.number,
                        from,
                        passage.text,
                    )
                }
            }
            TranslateResultState.SAME -> {
                slot.pendingPassages.clear()
                slot.state.value = Translation.None
            }
            TranslateResultState.UNSURE -> {
                slot.pendingPassages.clear()
                slot.state.value = Translation.Offered(chooseLanguage = true)
            }
            TranslateResultState.UNSUPPORTED -> {
                slot.pendingPassages.clear()
                slot.state.value = Translation.Unsupported
            }
            TranslateResultState.GONE -> {
                slot.pendingPassages.clear()
                slot.state.value = Translation.Outdated
            }
            TranslateResultState.FAILED -> {
                slot.pendingPassages.clear()
                if (slot.state.value !is Translation.Done) {
                    slot.state.value = Translation.Failed
                }
            }
            TranslateResultState.PENDING -> {
                val waitSec = (res.retryAfter ?: DEFAULT_PENDING_RETRY_SECONDS).coerceIn(1, 30)
                if (slot.collectors > 0) {
                    slot.retryJob?.cancel()
                    slot.retryJob = scope.launch {
                        delay(waitSec * 1000L)
                        val requeue = synchronized(lock) {
                            if (currentGeneration() != gen || slot.collectors <= 0) return@synchronized false
                            pendingQueue.add(key)
                            true
                        }
                        if (requeue) scheduleBatch()
                    }
                }
            }
        }
    }

    private fun markFailed(batch: List<Pair<SlotKey, Slot>>) {
        synchronized(lock) {
            for ((_, slot) in batch) {
                slot.inFlight = false
                slot.pendingPassages.clear()
                if (slot.state.value !is Translation.Done) {
                    slot.state.value = Translation.Failed
                }
            }
        }
    }

    private fun mergePassageIntoState(
        current: Translation,
        number: Int,
        from: String,
        passageBlocks: List<CommentBlock>,
    ): Translation.Done {
        if (number == 0 || current !is Translation.Done) {
            return Translation.Done(from = from, text = passageBlocks)
        }
        val replacementSpans = passageBlocks.flatMap { it.spans }
        val updatedBlocks = current.text.map { block ->
            block.copy(spans = replaceHiddenSpan(block.spans, number, replacementSpans))
        }
        return Translation.Done(from = current.from.ifBlank { from }, text = updatedBlocks)
    }

    private fun replaceHiddenSpan(
        spans: List<CommentSpan>,
        number: Int,
        replacement: List<CommentSpan>,
    ): List<CommentSpan> = spans.map { span ->
        if (span is CommentSpan.Hidden && span.number == number) {
            span.copy(spans = replacement)
        } else {
            span
        }
    }

    private fun visibleCacheKey(key: SlotKey): String = "${key.ref}|${key.id}|${key.rev}|${key.target}|v"
    private fun passageCacheKey(key: SlotKey, number: Int): String =
        "${key.ref}|${key.id}|${key.rev}|${key.target}|p$number"

    companion object {
        const val MAX_BATCH_SIZE = 8
        const val DEFAULT_BATCH_WINDOW_MILLIS = 50L
        const val DEFAULT_PENDING_RETRY_SECONDS = 3
    }
}
