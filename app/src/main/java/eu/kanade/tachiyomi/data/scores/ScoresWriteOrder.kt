package eu.kanade.tachiyomi.data.scores

/**
 * The order of the requests for a title, so that an answer never replaces that of a later request, or what the user
 * chose meanwhile. A title is only remembered while a request for it is open.
 */
internal class ScoresWriteOrder {
    private class Record {
        val open = HashSet<Long>()
        var latest = 0L
    }

    private val records = HashMap<String, Record>()
    private var lastSeq = 0L

    val size: Int
        @Synchronized get() = records.size

    /** Every request that begins must also [end]. */
    @Synchronized
    fun begin(cacheKey: String): Long {
        val seq = ++lastSeq
        records.getOrPut(cacheKey, ::Record).open += seq
        return seq
    }

    @Synchronized
    fun end(cacheKey: String, seq: Long) {
        val record = records[cacheKey] ?: return
        record.open -= seq
        if (record.open.isEmpty()) records -= cacheKey
    }

    /** False when something later was written. A request may write more than once. */
    @Synchronized
    fun claim(cacheKey: String, seq: Long): Boolean {
        if (isOvertaken(cacheKey, seq)) return false
        records[cacheKey]?.latest = seq
        return true
    }

    @Synchronized
    fun isOvertaken(cacheKey: String, seq: Long): Boolean = (records[cacheKey]?.latest ?: 0L) > seq

    /** The answers to all requests that are open now come too late. */
    @Synchronized
    fun overtakeAll(cacheKey: String) {
        records[cacheKey]?.latest = ++lastSeq
    }
}
