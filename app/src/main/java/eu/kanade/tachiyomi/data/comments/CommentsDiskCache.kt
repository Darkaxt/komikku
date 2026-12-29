package eu.kanade.tachiyomi.data.comments

import eu.kanade.tachiyomi.data.scores.ScoresDiskCache
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Bounded on-device cache for comments and translations, sibling of [ScoresDiskCache].
 * Stores a SHA-256 fingerprint of the server address so it clears on server change.
 */
class CommentsDiskCache(
    private val file: File,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val maxTranslations: Int = DEFAULT_MAX_TRANSLATIONS,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    @Serializable
    private data class StoredSpan(
        val kind: String,
        val text: String = "",
        val bold: Boolean = false,
        val italic: Boolean = false,
        val link: String? = null,
        val number: Int = 0,
        val spans: List<StoredSpan> = emptyList(),
    )

    @Serializable
    private data class StoredBlock(
        val quote: Boolean,
        val spans: List<StoredSpan>,
    )

    @Serializable
    private data class StoredComment(
        val id: String,
        val rev: String,
        val author: String,
        val text: List<StoredBlock>,
        val url: String,
        val createdAt: Long? = null,
        val language: String? = null,
        val likes: Int? = null,
        val score: Float? = null,
        val recommendation: String? = null,
        val spoiler: Boolean = false,
        val replies: Int = 0,
    )

    @Serializable
    private data class StoredPickFrom(
        val site: String,
        val series: String,
        val edition: String,
    )

    @Serializable
    private data class StoredGroup(
        val ref: String,
        val site: String,
        val name: String,
        val ofChapter: Boolean,
        val label: String,
        val count: Int? = null,
        val url: String,
        val orders: List<String>,
        val order: String,
        val items: List<StoredComment>,
        val next: String? = null,
        val stale: Boolean = false,
        val picked: StoredPickFrom? = null,
    )

    @Serializable
    private data class StoredSiteState(
        val site: String,
        val name: String,
        val result: String,
        val pick: StoredPickFrom? = null,
    )

    @Serializable
    private data class StoredRecord(
        val groups: List<StoredGroup>,
        val sites: List<StoredSiteState>,
        val freshUntilMillis: Long,
        val lastAccessedAt: Long,
    )

    @Serializable
    private data class StoredTranslation(
        val from: String,
        val text: List<StoredBlock>,
        val lastAccessedAt: Long,
    )

    @Serializable
    private data class CacheFile(
        val addressFingerprint: String? = null,
        val entries: Map<String, StoredRecord> = emptyMap(),
        val translations: Map<String, StoredTranslation> = emptyMap(),
    )

    data class CachedComments(
        val groups: List<CommentGroup>,
        val sites: List<CommentSiteState>,
        val freshUntilMillis: Long,
    )

    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Any()
    private var loaded = false
    private var storedFingerprint: String? = null
    private val entries = LinkedHashMap<String, StoredRecord>()
    private val translations = LinkedHashMap<String, StoredTranslation>()

    fun ensureServerAddress(normalizedAddress: String) {
        val fp = ScoresDiskCache.fingerprint(normalizedAddress)
        synchronized(lock) {
            ensureLoaded()
            if (storedFingerprint != null && storedFingerprint != fp) {
                entries.clear()
                translations.clear()
                storedFingerprint = fp
                persist()
            } else if (storedFingerprint == null) {
                storedFingerprint = fp
            }
        }
    }

    fun get(key: String): CachedComments? = synchronized(lock) {
        ensureLoaded()
        val record = entries[key] ?: return null
        entries[key] = record.copy(lastAccessedAt = clock())
        CachedComments(
            groups = record.groups.map { it.toDomain() },
            sites = record.sites.mapNotNull { it.toDomain() },
            freshUntilMillis = record.freshUntilMillis,
        )
    }

    fun isFresh(cached: CachedComments): Boolean = clock() < cached.freshUntilMillis

    fun put(
        key: String,
        groups: List<CommentGroup>,
        sites: List<CommentSiteState>,
        freshUntilMillis: Long,
    ) {
        synchronized(lock) {
            ensureLoaded()
            entries[key] = StoredRecord(
                groups = groups.map { it.toStored() },
                sites = sites.map { it.toStored() },
                freshUntilMillis = freshUntilMillis,
                lastAccessedAt = clock(),
            )
            evictEntries()
            persist()
        }
    }

    fun getTranslation(key: String): Translation.Done? = synchronized(lock) {
        ensureLoaded()
        val record = translations[key] ?: return null
        translations[key] = record.copy(lastAccessedAt = clock())
        Translation.Done(from = record.from, text = record.text.map { it.toDomain() })
    }

    fun putTranslation(key: String, translation: Translation.Done) {
        synchronized(lock) {
            ensureLoaded()
            translations[key] = StoredTranslation(
                from = translation.from,
                text = translation.text.map { it.toStored() },
                lastAccessedAt = clock(),
            )
            evictTranslations()
            persist()
        }
    }

    fun clear() {
        synchronized(lock) {
            loaded = true
            entries.clear()
            translations.clear()
            storedFingerprint = null
            if (file.exists()) file.delete()
        }
    }

    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        if (!file.exists()) return
        val raw = runCatching { file.readText() }.getOrNull() ?: return
        val parsed = runCatching { json.decodeFromString<CacheFile>(raw) }.getOrNull() ?: return
        storedFingerprint = parsed.addressFingerprint
        entries.putAll(parsed.entries)
        translations.putAll(parsed.translations)
        evictEntries()
        evictTranslations()
    }

    private fun evictEntries() {
        if (entries.size <= maxEntries) return
        entries.entries
            .sortedBy { it.value.lastAccessedAt }
            .take(entries.size - maxEntries)
            .map { it.key }
            .forEach { entries.remove(it) }
    }

    private fun evictTranslations() {
        if (translations.size <= maxTranslations) return
        translations.entries
            .sortedBy { it.value.lastAccessedAt }
            .take(translations.size - maxTranslations)
            .map { it.key }
            .forEach { translations.remove(it) }
    }

    private fun persist() {
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "${file.name}.tmp")
            val payload = CacheFile(
                addressFingerprint = storedFingerprint,
                entries = entries,
                translations = translations,
            )
            tmp.writeText(json.encodeToString(payload))
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
        }
    }

    private fun CommentSpan.toStored(): StoredSpan = when (this) {
        is CommentSpan.Text -> StoredSpan("text", text = text, bold = bold, italic = italic, link = link)
        CommentSpan.Picture -> StoredSpan("picture")
        is CommentSpan.Hidden -> StoredSpan("hidden", number = number, spans = spans.map { it.toStored() })
    }

    private fun StoredSpan.toDomain(): CommentSpan = when (kind) {
        "picture" -> CommentSpan.Picture
        "hidden" -> CommentSpan.Hidden(number = number, spans = spans.map { it.toDomain() })
        else -> CommentSpan.Text(text = text, bold = bold, italic = italic, link = link)
    }

    private fun CommentBlock.toStored(): StoredBlock = StoredBlock(quote = quote, spans = spans.map { it.toStored() })
    private fun StoredBlock.toDomain(): CommentBlock = CommentBlock(quote = quote, spans = spans.map { it.toDomain() })

    private fun Comment.toStored(): StoredComment = StoredComment(
        id = id,
        rev = rev,
        author = author,
        text = text.map { it.toStored() },
        url = url,
        createdAt = createdAt,
        language = language,
        likes = likes,
        score = score,
        recommendation = recommendation?.name,
        spoiler = spoiler,
        replies = replies,
    )

    private fun StoredComment.toDomain(): Comment = Comment(
        id = id,
        rev = rev,
        author = author,
        text = text.map { it.toDomain() },
        url = url,
        createdAt = createdAt,
        language = language,
        likes = likes,
        score = score,
        recommendation = recommendation?.let { runCatching { Comment.Recommendation.valueOf(it) }.getOrNull() },
        spoiler = spoiler,
        replies = replies,
    )

    private fun CommentGroup.toStored(): StoredGroup = StoredGroup(
        ref = ref,
        site = site,
        name = name,
        ofChapter = ofChapter,
        label = label,
        count = count,
        url = url,
        orders = orders.map { it.id },
        order = order.id,
        items = items.map { it.toStored() },
        next = next,
        stale = stale,
        picked = picked?.let { StoredPickFrom(it.site, it.series, it.edition) },
    )

    private fun StoredGroup.toDomain(): CommentGroup = CommentGroup(
        ref = ref,
        site = site,
        name = name,
        ofChapter = ofChapter,
        label = label,
        count = count,
        url = url,
        orders = orders.mapNotNull { id -> CommentOrder.entries.firstOrNull { it.id == id } }
            .ifEmpty { listOf(CommentOrder.BEST) },
        order = CommentOrder.entries.firstOrNull { it.id == order } ?: CommentOrder.BEST,
        items = items.map { it.toDomain() },
        next = next,
        stale = stale,
        picked = picked?.let { PickFrom(it.site, it.series, it.edition) },
    )

    private fun CommentSiteState.toStored(): StoredSiteState = StoredSiteState(
        site = site,
        name = name,
        result = result.name,
        pick = pick?.let { StoredPickFrom(it.site, it.series, it.edition) },
    )

    private fun StoredSiteState.toDomain(): CommentSiteState? {
        val r = runCatching { CommentSiteState.Result.valueOf(result) }.getOrNull() ?: return null
        return CommentSiteState(
            site = site,
            name = name,
            result = r,
            pick = pick?.let { PickFrom(it.site, it.series, it.edition) },
        )
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES = 200
        const val DEFAULT_MAX_TRANSLATIONS = 1000
    }
}
