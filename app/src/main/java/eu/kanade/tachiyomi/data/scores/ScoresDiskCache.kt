package eu.kanade.tachiyomi.data.scores

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest

/**
 * Bounded on-device cache for [ScoreEntry] values, stored in its own JSON file
 * (never in the app's SQLite database). Lazy-loaded on first access so nothing is
 * read or written when scores are off or unconfigured.
 *
 * Stores a non-reversible SHA-256 fingerprint of the server address so the cache
 * survives app restarts for the same server and clears only when the address changes.
 */
class ScoresDiskCache(
    private val file: File,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val ttlMillis: Long = DEFAULT_TTL_MILLIS,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    @Serializable
    data class QuerySnapshot(
        val title: String,
        val author: String? = null,
        val ids: ScoreIds? = null,
    )

    @Serializable
    data class CachedRecord(
        val entry: ScoreEntry,
        val fetchedAt: Long,
        val lastAccessedAt: Long,
        val query: QuerySnapshot? = null,
    )

    @Serializable
    private data class CacheFile(
        val addressFingerprint: String? = null,
        val entries: Map<String, CachedRecord> = emptyMap(),
    )

    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Any()
    private var loaded = false
    private var storedFingerprint: String? = null
    private val entries = LinkedHashMap<String, CachedRecord>()

    /**
     * Ensures the cache belongs to [normalizedAddress]. If the stored non-reversible
     * fingerprint differs, clears the cache and records the new fingerprint.
     */
    fun ensureServerAddress(normalizedAddress: String) {
        val fp = fingerprint(normalizedAddress)
        synchronized(lock) {
            ensureLoaded()
            if (storedFingerprint != null && storedFingerprint != fp) {
                entries.clear()
                storedFingerprint = fp
                persist()
            } else if (storedFingerprint == null) {
                storedFingerprint = fp
            }
        }
    }

    fun get(key: String): CachedRecord? = synchronized(lock) {
        ensureLoaded()
        val record = entries[key] ?: return null
        val updated = record.copy(lastAccessedAt = clock())
        entries[key] = updated
        updated
    }

    fun isFresh(record: CachedRecord): Boolean = (clock() - record.fetchedAt) < ttlMillis

    /**
     * A remembered answer is valid for [query] only when the title and IDs match and
     * no new/different author is now known. A question with less knowledge (no author)
     * keeps the better answer that had an author.
     */
    fun isSatisfiedBy(record: CachedRecord, query: ScoreQuery): Boolean {
        val snap = record.query ?: return false
        if (snap.title != query.title) return false
        if (snap.ids != query.ids) return false
        if (query.author != null && snap.author != query.author) return false
        return true
    }

    fun put(key: String, entry: ScoreEntry, query: ScoreQuery? = null) {
        synchronized(lock) {
            ensureLoaded()
            val now = clock()
            entries[key] = CachedRecord(
                entry = entry,
                fetchedAt = now,
                lastAccessedAt = now,
                query = query?.toSnapshot(),
            )
            evictIfNeeded()
            persist()
        }
    }

    fun putAll(newEntries: Map<String, Pair<ScoreEntry, ScoreQuery?>>) {
        synchronized(lock) {
            if (newEntries.isEmpty()) return
            ensureLoaded()
            val now = clock()
            for ((key, pair) in newEntries) {
                entries[key] = CachedRecord(
                    entry = pair.first,
                    fetchedAt = now,
                    lastAccessedAt = now,
                    query = pair.second?.toSnapshot(),
                )
            }
            evictIfNeeded()
            persist()
        }
    }

    fun remove(key: String) {
        synchronized(lock) {
            ensureLoaded()
            if (entries.remove(key) != null) {
                persist()
            }
        }
    }

    fun clear() {
        synchronized(lock) {
            loaded = true
            entries.clear()
            storedFingerprint = null
            if (file.exists()) {
                file.delete()
            }
        }
    }

    fun size(): Int = synchronized(lock) {
        ensureLoaded()
        entries.size
    }

    private fun ScoreQuery.toSnapshot(): QuerySnapshot =
        QuerySnapshot(title = title, author = author, ids = ids)

    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        if (!file.exists()) return
        val raw = runCatching { file.readText() }.getOrNull() ?: return
        val parsed = runCatching { json.decodeFromString<CacheFile>(raw) }.getOrNull() ?: return
        storedFingerprint = parsed.addressFingerprint
        entries.putAll(parsed.entries)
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
            val payload = CacheFile(
                addressFingerprint = storedFingerprint,
                entries = entries,
            )
            tmp.writeText(json.encodeToString(payload))
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
        }
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES = 2000
        const val DEFAULT_TTL_MILLIS = 24L * 60L * 60L * 1000L

        fun fingerprint(normalizedAddress: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(normalizedAddress.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }
        }
    }
}
