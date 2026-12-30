package eu.kanade.tachiyomi.data.comments

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** The titles and chapters somebody looks at now. Nothing is kept of the others. */
internal class CommentsSubjects {
    /** One title or chapter: who looks at it, how often it was refreshed, and who waits for that. */
    class Record {
        internal var observers = 0
        internal val refreshCount = MutableStateFlow(0L)
        internal var endedRefreshes = 0L
        internal val waiters = ArrayList<Waiter>()

        val refreshes: StateFlow<Long> get() = refreshCount
    }

    class Waiter internal constructor(internal val record: Record, internal val refresh: Long) {
        internal val answered = CompletableDeferred<Boolean>()

        suspend fun await(): Boolean = answered.await()
    }

    private val lock = Any()
    private val records = HashMap<String, Record>()

    val size: Int get() = synchronized(lock) { records.size }

    fun enter(key: String): Record = synchronized(lock) {
        records.getOrPut(key) { Record() }.also { it.observers++ }
    }

    /** The last one takes the record along, and whoever still waits for it. */
    fun leave(key: String) {
        val left = synchronized(lock) {
            val record = records[key] ?: return
            if (--record.observers > 0) return
            records.remove(key)
            record.waiters.toList().also { record.waiters.clear() }
        }
        left.forEach { it.answered.complete(false) }
    }

    /** Null when nobody looks at it: then nobody would ask either. */
    fun refresh(key: String): Waiter? = synchronized(lock) {
        val record = records[key] ?: return null
        val waiter = Waiter(record, record.refreshCount.value + 1L)
        record.waiters += waiter
        record.refreshCount.value = waiter.refresh
        waiter
    }

    fun forget(waiter: Waiter) {
        synchronized(lock) { waiter.record.waiters.remove(waiter) }
    }

    /** Whether the question that [refresh] wants has not ended yet. */
    fun isOpen(record: Record, refresh: Long): Boolean = synchronized(lock) { refresh > record.endedRefreshes }

    /** A question has ended that was asked after [refresh]. */
    fun end(record: Record, refresh: Long, answered: Boolean) {
        val done = synchronized(lock) {
            if (refresh > record.endedRefreshes) record.endedRefreshes = refresh
            val ended = record.waiters.filter { it.refresh <= refresh }
            record.waiters.removeAll(ended)
            ended
        }
        done.forEach { it.answered.complete(answered) }
    }
}
