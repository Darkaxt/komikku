package eu.kanade.tachiyomi.data.comments

import eu.kanade.tachiyomi.data.comments.CommentsTranslationMerge.PartState
import eu.kanade.tachiyomi.data.scores.ScoreServer
import eu.kanade.tachiyomi.data.scores.ScoresBackoff
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Coordinates on-demand comment translation while comments are collected.
 *
 * - Runs all disk/cache work on [dispatcher], never on the caller's thread.
 * - Active flows follow server, target language, and translation mode changes automatically.
 * - Batches up to [MAX_BATCH_SIZE] items per call, bound to [SlotKey.serverAddress].
 * - Distinguishes retryable transport/offline/backoff errors from server `failed` results.
 * - Respects ON_TAP reveal semantics: `reveal` records uncovered numbers until `translate` is asked.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class CommentsTranslator(
    private val scope: CoroutineScope,
    private val dispatcher: CoroutineDispatcher,
    private val client: CommentsClient,
    private val diskCache: CommentsDiskCache,
    private val backoff: ScoresBackoff,
    private val isOnline: () -> Boolean,
    private val serverFlow: Flow<ScoreServer?>,
    private val targetFlow: Flow<String>,
    private val modeFlow: Flow<CommentsTranslateMode>,
    private val currentServer: () -> ScoreServer?,
    private val currentServerGen: () -> Long,
    private val currentTarget: () -> String,
    private val currentMode: () -> CommentsTranslateMode,
    private val clock: () -> Long,
    private val batchWindowMillis: Long = DEFAULT_BATCH_WINDOW_MILLIS,
    private val maxSlots: Int = DEFAULT_MAX_SLOTS,
) {
    private data class SlotKey(
        val serverAddress: String,
        val ref: String,
        val id: String,
        val rev: String,
        val target: String,
    )

    private class Slot(
        val key: SlotKey,
        val comment: Comment,
        val state: MutableStateFlow<Translation>,
    ) {
        var collectors: Int = 0
        var lastTouchedAt: Long = 0L
        var visible: PartState = PartState.NotAsked
        val passages: MutableMap<Int, PartState> = LinkedHashMap()
        val revealedNumbers: MutableSet<Int> = LinkedHashSet()
        val queuedPassages: MutableSet<Int> = LinkedHashSet()
        var userRequested: Boolean = false
        var wantVisible: Boolean = false
        var explicitFrom: String? = null
        var inFlightVisible: Boolean = false
        var inFlightPassages: Set<Int> = emptySet()
        var retryJob: Job? = null
        var cacheLoaded: Boolean = false
    }

    private val lock = Any()
    private val slots = ConcurrentHashMap<SlotKey, Slot>()
    private val pendingQueue = LinkedHashSet<SlotKey>()
    private val totalCollectors = AtomicInteger(0)
    private var batchJob: Job? = null

    fun hasActiveCollectors(): Boolean = totalCollectors.get() > 0

    /** Called when backoff pause ends or network connection returns (Item 7). */
    fun onWake() {
        if (!isOnline() || backoff.isBackingOff()) return
        val mode = currentMode()
        val toSchedule = synchronized(lock) {
            var added = false
            for ((key, slot) in slots) {
                if (slot.collectors <= 0) continue
                if (requeueNeededLocked(key, slot, mode, includeRetryable = true)) {
                    added = true
                }
            }
            added
        }
        if (toSchedule) scheduleBatch()
    }

    fun translation(ref: String, comment: Comment): Flow<Translation> {
        return combine(serverFlow, targetFlow, modeFlow) { server, target, mode ->
            Triple(server, target, mode)
        }
            .distinctUntilChanged()
            .flatMapLatest { (server, target, mode) ->
                if (server == null || mode == CommentsTranslateMode.NEVER) {
                    return@flatMapLatest flowOf(Translation.None)
                }
                if (comment.language != null && comment.language.equals(target, ignoreCase = true)) {
                    return@flatMapLatest flowOf(Translation.None)
                }
                observeSlot(server, ref, comment, target, mode)
            }
            .flowOn(dispatcher)
    }

    fun translate(ref: String, comment: Comment, from: String? = null) {
        scope.launch {
            val server = currentServer() ?: return@launch
            val target = currentTarget()
            val mode = currentMode()
            if (mode == CommentsTranslateMode.NEVER) return@launch
            if (comment.language != null && comment.language.equals(target, ignoreCase = true)) return@launch

            val key = SlotKey(server.address, ref, comment.id, comment.rev, target)
            val slot = getOrCreateSlotOnDispatcher(key, comment, mode)
            val cachedPassages = loadCachedPassages(key, slot)
            synchronized(lock) {
                slot.lastTouchedAt = clock()
                slot.userRequested = true
                // Keep earlier language choice when `from` is null (e.g. "Try again") (Item 3)
                val chosen = from?.takeIf { it.isNotBlank() }
                if (chosen != null) slot.explicitFrom = chosen
                for ((n, done) in cachedPassages) {
                    if (slot.passages[n] !is PartState.Done) {
                        slot.passages[n] = PartState.Done(done.from, done.text)
                    }
                }
                // Never ask for visible text of a whole-comment spoiler (Item 4)
                if (!comment.spoiler && slot.visible !is PartState.Done) {
                    slot.visible = PartState.Running
                    slot.wantVisible = true
                }
                // Queue any revealed passages that aren't done yet
                for (n in slot.revealedNumbers) {
                    val cur = slot.passages[n]
                    if (cur !is PartState.Done && n !in slot.inFlightPassages) {
                        slot.passages[n] = PartState.Running
                        slot.queuedPassages.add(n)
                    }
                }
                if (slot.wantVisible || slot.queuedPassages.isNotEmpty()) {
                    pendingQueue.add(key)
                }
                updateStateLocked(slot, mode)
            }
            scheduleBatch()
        }
    }

    fun reveal(ref: String, comment: Comment, number: Int) {
        scope.launch {
            val server = currentServer() ?: return@launch
            val target = currentTarget()
            val mode = currentMode()
            if (mode == CommentsTranslateMode.NEVER) return@launch
            // Item 10: comment already in target language asks nothing
            if (comment.language != null && comment.language.equals(target, ignoreCase = true)) return@launch

            val key = SlotKey(server.address, ref, comment.id, comment.rev, target)
            val slot = getOrCreateSlotOnDispatcher(key, comment, mode)
            val cached = diskCache.getTranslation(passageCacheKey(key, number))
            val shouldQueue = synchronized(lock) {
                slot.lastTouchedAt = clock()
                slot.revealedNumbers.add(number)
                // Item 10: visible text was already `same` -> ask nothing
                if (slot.visible == PartState.Same) return@synchronized false
                // Item 9: in ON_TAP, uncovering before user asks to translate only notes the number
                if (mode == CommentsTranslateMode.ON_TAP && !slot.userRequested) {
                    updateStateLocked(slot, mode)
                    return@synchronized false
                }
                if (slot.passages[number] is PartState.Done) return@synchronized false
                if (cached != null) {
                    slot.passages[number] = PartState.Done(cached.from, cached.text)
                    updateStateLocked(slot, mode)
                    return@synchronized false
                }
                slot.passages[number] = PartState.Running
                slot.queuedPassages.add(number)
                pendingQueue.add(key)
                updateStateLocked(slot, mode)
                true
            }
            if (shouldQueue) scheduleBatch()
        }
    }

    private fun observeSlot(
        server: ScoreServer,
        ref: String,
        comment: Comment,
        target: String,
        mode: CommentsTranslateMode,
    ): Flow<Translation> = flow {
        val key = SlotKey(server.address, ref, comment.id, comment.rev, target)
        val slot = getOrCreateSlotOnDispatcher(key, comment, mode)
        totalCollectors.incrementAndGet()
        val shouldQueue = synchronized(lock) {
            slot.collectors++
            slot.lastTouchedAt = clock()
            requeueNeededLocked(key, slot, mode, includeRetryable = true)
        }
        if (shouldQueue) scheduleBatch()
        emitAll(
            slot.state.onCompletion {
                totalCollectors.decrementAndGet()
                synchronized(lock) {
                    slot.collectors = (slot.collectors - 1).coerceAtLeast(0)
                    slot.lastTouchedAt = clock()
                    if (slot.collectors == 0) {
                        slot.retryJob?.cancel()
                        slot.retryJob = null
                        pendingQueue.remove(key)
                        evictIdleSlotsLocked()
                    }
                }
            },
        )
    }

    /**
     * Re-queues any wanted visible/passage work that is neither in-flight nor waiting on retryJob
     * (fixes Item 6: scroll-away while Running/pending and return; Item 7: Retryable on wake/return).
     */
    private fun requeueNeededLocked(
        key: SlotKey,
        slot: Slot,
        mode: CommentsTranslateMode,
        includeRetryable: Boolean,
    ): Boolean {
        var queue = false
        val waitingRetry = slot.retryJob?.isActive == true
        val wantAutoVisible = mode == CommentsTranslateMode.AUTO || slot.userRequested

        if (!slot.comment.spoiler && wantAutoVisible && !slot.inFlightVisible && !waitingRetry) {
            val needVis = slot.visible == PartState.NotAsked ||
                slot.visible == PartState.Running ||
                (includeRetryable && slot.visible == PartState.Retryable)
            if (needVis) {
                slot.visible = PartState.Running
                slot.wantVisible = true
                queue = true
            }
        }
        if (wantAutoVisible && !waitingRetry) {
            for (n in slot.revealedNumbers) {
                if (n in slot.inFlightPassages) continue
                val st = slot.passages[n]
                val needP = st == null || st == PartState.Running ||
                    (includeRetryable && st == PartState.Retryable)
                if (needP) {
                    slot.passages[n] = PartState.Running
                    slot.queuedPassages.add(n)
                    queue = true
                }
            }
        }
        if (queue) pendingQueue.add(key)
        updateStateLocked(slot, mode)
        return queue
    }

    private fun getOrCreateSlotOnDispatcher(
        key: SlotKey,
        comment: Comment,
        mode: CommentsTranslateMode,
    ): Slot {
        val slot = slots.computeIfAbsent(key) {
            Slot(key = key, comment = comment, state = MutableStateFlow(Translation.None))
        }
        val needLoad = synchronized(lock) { !slot.cacheLoaded }
        if (needLoad) {
            val cachedVisible = if (comment.spoiler) null else diskCache.getTranslation(visibleCacheKey(key))
            synchronized(lock) {
                if (!slot.cacheLoaded) {
                    slot.cacheLoaded = true
                    if (cachedVisible != null && slot.visible == PartState.NotAsked) {
                        slot.visible = PartState.Done(cachedVisible.from, cachedVisible.text)
                    }
                    updateStateLocked(slot, mode)
                }
            }
        }
        return slot
    }

    private fun loadCachedPassages(key: SlotKey, slot: Slot): Map<Int, Translation.Done> {
        val nums = synchronized(lock) { slot.revealedNumbers.toList() }
        val out = HashMap<Int, Translation.Done>()
        for (n in nums) {
            diskCache.getTranslation(passageCacheKey(key, n))?.let { out[n] = it }
        }
        return out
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
            val work = synchronized(lock) {
                if (pendingQueue.isEmpty()) {
                    batchJob = null
                    return
                }
                pickNextBatchLocked()
            } ?: continue
            executeBatch(work)
        }
    }

    private data class BatchWork(
        val serverAddress: String,
        val ref: String,
        val target: String,
        val source: String?,
        val isRevealBatch: Boolean,
        val entries: List<Pair<Slot, List<Int>>>,
    )

    private fun effectiveSource(slot: Slot, isRevealBatch: Boolean): String? {
        slot.explicitFrom?.let { return it }
        // Item 8: for a passage of a comment whose visible text is translated, send its `from`
        if (isRevealBatch) {
            val vis = slot.visible as? PartState.Done
            return vis?.from?.takeIf { it.isNotBlank() }
        }
        return null
    }

    private fun pickNextBatchLocked(): BatchWork? {
        val firstKey = pendingQueue.first()
        val firstSlot = slots[firstKey]
        if (firstSlot == null || (firstSlot.collectors <= 0 && !firstSlot.wantVisible && firstSlot.queuedPassages.isEmpty())) {
            pendingQueue.remove(firstKey)
            return null
        }

        val firstNeedsVisible = firstSlot.wantVisible && !firstSlot.inFlightVisible
        val isRevealBatch = !firstNeedsVisible && firstSlot.queuedPassages.isNotEmpty() && firstSlot.inFlightPassages.isEmpty()
        if (!firstNeedsVisible && !isRevealBatch) {
            pendingQueue.remove(firstKey)
            return null
        }

        val serverAddress = firstKey.serverAddress
        val ref = firstKey.ref
        val target = firstKey.target
        val source = effectiveSource(firstSlot, isRevealBatch)
        val picked = ArrayList<Pair<Slot, List<Int>>>()

        for (k in pendingQueue.toList()) {
            if (picked.size >= MAX_BATCH_SIZE) break
            if (k.serverAddress != serverAddress || k.ref != ref || k.target != target) continue
            val s = slots[k] ?: continue
            if (effectiveSource(s, isRevealBatch) != source) continue
            if (!isRevealBatch) {
                if (s.wantVisible && !s.inFlightVisible) {
                    s.wantVisible = false
                    s.inFlightVisible = true
                    picked.add(s to emptyList())
                    if (s.queuedPassages.isEmpty()) pendingQueue.remove(k)
                }
            } else {
                if (s.queuedPassages.isNotEmpty() && s.inFlightPassages.isEmpty()) {
                    val revealList = s.queuedPassages.toList()
                    s.queuedPassages.clear()
                    s.inFlightPassages = revealList.toSet()
                    picked.add(s to revealList)
                    if (!s.wantVisible) pendingQueue.remove(k)
                }
            }
        }
        return if (picked.isEmpty()) null else BatchWork(serverAddress, ref, target, source, isRevealBatch, picked)
    }

    private suspend fun executeBatch(work: BatchWork) {
        val server = currentServer()
        // Item 11: a batch goes only to the server its keys name; drop after server change
        if (server == null || server.address != work.serverAddress) {
            clearInFlight(work, requeue = false)
            return
        }
        if (!isOnline() || backoff.isBackingOff()) {
            if (backoff.isBackingOff()) backoff.ensureWakeTimer()
            markBatchRetryable(work)
            return
        }
        val serverGen = currentServerGen()
        val items = work.entries.map { (slot, reveal) ->
            TranslateRequestItem(id = slot.key.id, rev = slot.key.rev, reveal = reveal)
        }
        val startedAt = clock()
        val results = try {
            client.translate(
                ref = work.ref,
                items = items,
                target = work.target,
                source = work.source,
                server = server,
            )
        } catch (e: CancellationException) {
            clearInFlight(work, requeue = true)
            throw e
        } catch (e: Exception) {
            if (isOnline() && isCommentsBackoffFailure(e)) {
                backoff.recordFailure(serverGen, startedAt)
            }
            markBatchRetryable(work)
            return
        }

        if (currentServer()?.address != work.serverAddress) {
            clearInFlight(work, requeue = false)
            return
        }
        backoff.recordSuccess(serverGen, startedAt)

        val byId = results.associateBy { it.id }
        val mode = currentMode()
        var needsMore = false
        for ((slot, reveal) in work.entries) {
            val res = byId[slot.key.id]
            synchronized(lock) {
                if (work.isRevealBatch) slot.inFlightPassages = emptySet() else slot.inFlightVisible = false
                if (res == null) {
                    setPartState(slot, work.isRevealBatch, reveal, PartState.Retryable)
                } else {
                    applyResultLocked(slot, res, work.isRevealBatch, reveal, work.serverAddress)
                }
                if (slot.queuedPassages.isNotEmpty() || slot.wantVisible) {
                    pendingQueue.add(slot.key)
                    needsMore = true
                }
                updateStateLocked(slot, mode)
            }
        }
        if (needsMore) scheduleBatch()
    }

    private fun applyResultLocked(
        slot: Slot,
        res: TranslateResultItem,
        isReveal: Boolean,
        requestedReveal: List<Int>,
        serverAddress: String,
    ) {
        val from = res.from ?: slot.explicitFrom ?: ""
        when (res.state) {
            TranslateResultState.OK -> {
                if (!isReveal && res.text != null) {
                    slot.visible = PartState.Done(from, res.text)
                    diskCache.putTranslation(visibleCacheKey(slot.key), Translation.Done(from, res.text))
                }
                for (p in res.passages) {
                    slot.passages[p.number] = PartState.Done(from, p.text)
                    diskCache.putTranslation(passageCacheKey(slot.key, p.number), Translation.Done(from, p.text))
                }
            }
            TranslateResultState.SAME -> setPartState(slot, isReveal, requestedReveal, PartState.Same)
            TranslateResultState.UNSURE -> setPartState(slot, isReveal, requestedReveal, PartState.Unsure)
            TranslateResultState.UNSUPPORTED -> setPartState(slot, isReveal, requestedReveal, PartState.Unsupported)
            TranslateResultState.GONE -> setPartState(slot, isReveal, requestedReveal, PartState.Outdated)
            TranslateResultState.FAILED -> setPartState(slot, isReveal, requestedReveal, PartState.Failed)
            TranslateResultState.PENDING -> {
                val waitSec = (res.retryAfter ?: DEFAULT_PENDING_RETRY_SECONDS).coerceIn(1, 30)
                if (slot.collectors > 0) {
                    slot.retryJob?.cancel()
                    slot.retryJob = scope.launch {
                        delay(waitSec * 1000L)
                        val requeue = synchronized(lock) {
                            if (currentServer()?.address != serverAddress || slot.collectors <= 0) {
                                return@synchronized false
                            }
                            if (isReveal) slot.queuedPassages.addAll(requestedReveal) else slot.wantVisible = true
                            pendingQueue.add(slot.key)
                            true
                        }
                        if (requeue) scheduleBatch()
                    }
                }
            }
        }
    }

    private fun setPartState(slot: Slot, isReveal: Boolean, numbers: List<Int>, state: PartState) {
        if (isReveal) {
            for (n in numbers) slot.passages[n] = state
        } else {
            slot.visible = state
        }
    }

    private fun markBatchRetryable(work: BatchWork) {
        val mode = currentMode()
        synchronized(lock) {
            for ((slot, reveal) in work.entries) {
                if (work.isRevealBatch) slot.inFlightPassages = emptySet() else slot.inFlightVisible = false
                setPartState(slot, work.isRevealBatch, reveal, PartState.Retryable)
                updateStateLocked(slot, mode)
            }
        }
    }

    private fun clearInFlight(work: BatchWork, requeue: Boolean) {
        synchronized(lock) {
            for ((slot, reveal) in work.entries) {
                if (work.isRevealBatch) {
                    slot.inFlightPassages = emptySet()
                    if (requeue) {
                        for (n in reveal) {
                            if (slot.passages[n] == PartState.Running) slot.queuedPassages.add(n)
                        }
                    }
                } else {
                    slot.inFlightVisible = false
                    if (requeue && slot.visible == PartState.Running) slot.wantVisible = true
                }
            }
        }
    }

    private fun updateStateLocked(slot: Slot, mode: CommentsTranslateMode) {
        slot.state.value = CommentsTranslationMerge.compute(
            comment = slot.comment,
            visible = slot.visible,
            passages = slot.passages,
            revealedNumbers = slot.revealedNumbers,
            mode = mode,
            userRequested = slot.userRequested,
        )
    }

    private fun evictIdleSlotsLocked() {
        if (slots.size <= maxSlots) return
        val idle = slots.entries
            .filter { it.value.collectors <= 0 && !it.value.inFlightVisible && it.value.inFlightPassages.isEmpty() }
            .sortedBy { it.value.lastTouchedAt }
        val toDrop = (slots.size - maxSlots).coerceAtMost(idle.size)
        for (i in 0 until toDrop) {
            val k = idle[i].key
            slots.remove(k)
            pendingQueue.remove(k)
        }
    }

    private fun visibleCacheKey(key: SlotKey): String = "${key.ref}|${key.id}|${key.rev}|${key.target}|v"
    private fun passageCacheKey(key: SlotKey, number: Int): String =
        "${key.ref}|${key.id}|${key.rev}|${key.target}|p$number"

    companion object {
        const val MAX_BATCH_SIZE = 8
        const val DEFAULT_BATCH_WINDOW_MILLIS = 50L
        const val DEFAULT_PENDING_RETRY_SECONDS = 3
        const val DEFAULT_MAX_SLOTS = 200
    }
}
