package eu.kanade.tachiyomi.data.scores

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Bounded on-device cache for [ScoreEntry] values, stored in its own JSON file
 * (never in the app's SQLite database). Lazy-loaded on first access so nothing is
 * read or written when scores are off or unconfigured.
 */
class ScoresDiskCache(
    private val file: File,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val ttlMillis: Long = DEFAULT_TTL_MILLIS,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    @Serializable
    data class CachedRecord(
        val entry: ScoreEntry,
        val fetchedAt: Long,
        val lastAccessedAt: Long,
    )

    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Any()
    private var loaded = false
    private val entries = LinkedHashMap<String, CachedRecord>()

    fun get(key: String): CachedRecord? = synchronized(lock) {
        ensureLoaded()
        val record = entries[key] ?: return null
        val updated = record.copy(lastAccessedAt = clock())
        entries[key] = updated
        updated
    }

    fun isFresh(record: CachedRecord): Boolean = (clock() - record.fetchedAt) < ttlMillis

    fun put(key: String, entry: ScoreEntry) = synchronized(lock) {
        ensureLoaded()
        val now = clock()
        entries[key] = CachedRecord(entry = entry, fetchedAt = now, lastAccessedAt = now)
        evictIfNeeded()
        persist()
    }

    fun putAll(newEntries: Map<String, ScoreEntry>) {
        synchronized(lock) {
            if (newEntries.isEmpty()) return
            ensureLoaded()
            val now = clock()
            for ((key, entry) in newEntries) {
                entries[key] = CachedRecord(entry = entry, fetchedAt = now, lastAccessedAt = now)
            }
            evictIfNeeded()
            persist()
        }
    }

    fun remove(key: String) = synchronized(lock) {
        ensureLoaded()
        if (entries.remove(key) != null) {
            persist()
        }
    }

    fun clear() = synchronized(lock) {
        loaded = true
        entries.clear()
        if (file.exists()) {
            file.delete()
        }
    }

    fun size(): Int = synchronized(lock) {
        ensureLoaded()
        entries.size
    }

    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        if (!file.exists()) return
        val parsed = runCatching {
            json.decodeFromString<Map<String, CachedRecord>>(file.readText())
        }.getOrNull() ?: return
        entries.putAll(parsed)
        evictIfNeeded()
    }

    private fun evictIfNeeded() {
        if (entries.size <= maxEntries) return
        val toRemove = entries.entries
            .sortedBy { it.value.lastAccessedAt }
            .take(entries.size - maxEntries)
            .map { it.key }
        for (k in toRemove) {
            entries.remove(k)
        }
    }

    private fun persist() {
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(json.encodeToString<Map<String, CachedRecord>>(entries))
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
        }
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES = 2000
        const val DEFAULT_TTL_MILLIS = 24L * 60L * 60L * 1000L
    }
}
