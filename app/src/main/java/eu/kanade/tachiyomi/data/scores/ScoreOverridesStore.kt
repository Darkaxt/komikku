package eu.kanade.tachiyomi.data.scores

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Persists user-chosen MangaBaka links and "no scores" suppressions in [ScoresPreferences.overrides],
 * keyed by (sourceId, url) rather than internal manga ID so they survive backup/restore.
 */
class ScoreOverridesStore(
    private val preferences: ScoresPreferences,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Any()
    private var cachedRaw: String? = null
    private var cachedMap: Map<String, StoredOverride> = emptyMap()

    internal val isLoaded: Boolean
        get() = synchronized(lock) { cachedRaw != null }

    @Serializable
    private data class StoredOverride(
        val type: String,
        val id: Long? = null,
    )

    fun get(sourceId: Long, url: String): ScoreOverride? =
        readMap()[ScoreKey(sourceId, url).serialize()]?.toDomain()

    fun get(key: ScoreKey): ScoreOverride? = get(key.sourceId, key.url)

    fun observe(sourceId: Long, url: String): Flow<ScoreOverride?> {
        val serializedKey = ScoreKey(sourceId, url).serialize()
        return preferences.overrides.changes()
            .map { parseMap(it)[serializedKey]?.toDomain() }
            .distinctUntilChanged()
    }

    val changes: Flow<Unit>
        get() = preferences.overrides.changes().map { }

    fun link(sourceId: Long, url: String, mangabakaId: Long) {
        update { map ->
            map[ScoreKey(sourceId, url).serialize()] = StoredOverride(TYPE_LINK, mangabakaId)
        }
    }

    fun suppress(sourceId: Long, url: String) {
        update { map ->
            map[ScoreKey(sourceId, url).serialize()] = StoredOverride(TYPE_SUPPRESS)
        }
    }

    fun automatic(sourceId: Long, url: String) {
        update { map ->
            map.remove(ScoreKey(sourceId, url).serialize())
        }
    }

    /** For a title that moves to another source. What the user chose there already stays. */
    fun copy(from: ScoreKey, to: ScoreKey) {
        if (get(from) == null || get(to) != null) return
        update { map -> map[from.serialize()]?.let { map.putIfAbsent(to.serialize(), it) } }
    }

    private fun update(transform: (MutableMap<String, StoredOverride>) -> Unit) {
        synchronized(lock) {
            val map = readMapLocked().toMutableMap()
            transform(map)
            val encoded = if (map.isEmpty()) "" else json.encodeToString(map)
            keepLocked(encoded, map)
            preferences.overrides.set(encoded)
        }
    }

    private fun readMap(): Map<String, StoredOverride> = synchronized(lock) {
        readMapLocked()
    }

    private fun readMapLocked(): Map<String, StoredOverride> {
        val raw = preferences.overrides.get()
        if (raw == cachedRaw) return cachedMap
        val parsed = parseMap(raw)
        keepLocked(raw, parsed)
        return parsed
    }

    /** Not while scores are off or without a server. [unload] is for when that begins. */
    private fun keepLocked(raw: String, map: Map<String, StoredOverride>) {
        val isKept = preferences.isActive()
        cachedRaw = raw.takeIf { isKept }
        cachedMap = if (isKept) map else emptyMap()
    }

    internal fun unload() {
        synchronized(lock) {
            cachedRaw = null
            cachedMap = emptyMap()
        }
    }

    private fun parseMap(raw: String): Map<String, StoredOverride> {
        if (raw.isBlank()) return emptyMap()
        return runCatching { json.decodeFromString<Map<String, StoredOverride>>(raw) }
            .getOrDefault(emptyMap())
    }

    private fun StoredOverride.toDomain(): ScoreOverride? = when (type) {
        TYPE_LINK -> id?.takeIf { it > 0L }?.let { ScoreOverride.Link(it) }
        TYPE_SUPPRESS -> ScoreOverride.Suppress
        else -> null
    }

    companion object {
        private const val TYPE_LINK = "link"
        private const val TYPE_SUPPRESS = "suppress"
    }
}
