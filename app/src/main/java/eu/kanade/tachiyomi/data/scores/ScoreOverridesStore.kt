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

    private fun update(transform: (MutableMap<String, StoredOverride>) -> Unit) {
        val map = readMap().toMutableMap()
        transform(map)
        if (map.isEmpty()) {
            preferences.overrides.set("")
        } else {
            preferences.overrides.set(json.encodeToString(map))
        }
    }

    private fun readMap(): Map<String, StoredOverride> = parseMap(preferences.overrides.get())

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
