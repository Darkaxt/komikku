package eu.kanade.tachiyomi.data.comments

import eu.kanade.tachiyomi.data.scores.ScoresDiskCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Bounded on-device cache for comments and translations in two separate JSON files
 * (answers and translations), each capped by entry count and by serialized byte size (2 MB).
 * Writes are debounced and joined; server changes flush immediately.
 */
class CommentsDiskCache(
    private val commentsFile: File,
    private val translationsFile: File = File(commentsFile.parentFile, "comments_translations.json"),
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val maxTranslations: Int = DEFAULT_MAX_TRANSLATIONS,
    private val maxFileBytes: Int = DEFAULT_MAX_FILE_BYTES,
    private val persistDelayMillis: Long = DEFAULT_PERSIST_DELAY_MILLIS,
    private val clock: () -> Long = System::currentTimeMillis,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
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
    private data class StoredBlock(val quote: Boolean, val spans: List<StoredSpan>)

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

    /** Without [PickFrom.match], which is that of the question. */
    @Serializable
    private data class StoredPickFrom(val site: String, val series: String, val edition: String)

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
    private data class StoredName(val title: String, val freshUntilMillis: Long)

    @Serializable
    private data class CommentsFilePayload(
        val addressFingerprint: String? = null,
        val entries: Map<String, StoredRecord> = emptyMap(),
        val names: Map<String, StoredName> = emptyMap(),
    )

    @Serializable
    private data class TranslationsFilePayload(
        val addressFingerprint: String? = null,
        val translations: Map<String, StoredTranslation> = emptyMap(),
    )

    data class CachedComments(
        val groups: List<CommentGroup>,
        val sites: List<CommentSiteState>,
        val freshUntilMillis: Long,
    )

    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Any()
    private var commentsLoaded = false
    private var translationsLoaded = false
    private var storedFingerprint: String? = null
    private val entries = LinkedHashMap<String, StoredRecord>()
    private val translations = LinkedHashMap<String, StoredTranslation>()
    private val names = LinkedHashMap<String, StoredName>()
    private var commentsPersistJob: Job? = null
    private var translationsPersistJob: Job? = null
    private var commentsDirty = false
    private var translationsDirty = false

    fun ensureServerAddress(normalizedAddress: String) {
        val fp = ScoresDiskCache.fingerprint(normalizedAddress)
        synchronized(lock) {
            ensureCommentsLoadedLocked()
            ensureTranslationsLoadedLocked()
            if (storedFingerprint != null && storedFingerprint != fp) {
                commentsPersistJob?.cancel()
                translationsPersistJob?.cancel()
                commentsPersistJob = null
                translationsPersistJob = null
                entries.clear()
                names.clear()
                translations.clear()
                storedFingerprint = fp
                commentsDirty = false
                translationsDirty = false
                writeCommentsFileLocked()
                writeTranslationsFileLocked()
            } else if (storedFingerprint == null) {
                storedFingerprint = fp
            }
        }
    }

    fun get(key: String): CachedComments? = synchronized(lock) {
        ensureCommentsLoadedLocked()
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
            ensureCommentsLoadedLocked()
            entries[key] = StoredRecord(
                groups = groups.map { it.toStored() },
                sites = sites.map { it.toStored() },
                freshUntilMillis = freshUntilMillis,
                lastAccessedAt = clock(),
            )
            evictEntriesLocked()
            scheduleCommentsPersistLocked()
        }
    }

    /** Which of a title's two names the server knew, and until when that is taken for granted. */
    fun getMatchedName(key: String): Pair<String, Long>? = synchronized(lock) {
        ensureCommentsLoadedLocked()
        names[key]?.let { it.title to it.freshUntilMillis }
    }

    fun putMatchedName(key: String, title: String, freshUntilMillis: Long) {
        synchronized(lock) {
            ensureCommentsLoadedLocked()
            names.remove(key)
            names[key] = StoredName(title, freshUntilMillis)
            while (names.size > maxEntries) names.remove(names.keys.first())
            scheduleCommentsPersistLocked()
        }
    }

    fun getTranslation(key: String): Translation.Done? = synchronized(lock) {
        ensureTranslationsLoadedLocked()
        val record = translations[key] ?: return null
        translations[key] = record.copy(lastAccessedAt = clock())
        Translation.Done(from = record.from, text = record.text.map { it.toDomain() })
    }

    fun putTranslation(key: String, translation: Translation.Done) {
        synchronized(lock) {
            ensureTranslationsLoadedLocked()
            translations[key] = StoredTranslation(
                from = translation.from,
                text = translation.text.map { it.toStored() },
                lastAccessedAt = clock(),
            )
            evictTranslationsLocked()
            scheduleTranslationsPersistLocked()
        }
    }

    fun flush() {
        synchronized(lock) {
            commentsPersistJob?.cancel()
            commentsPersistJob = null
            translationsPersistJob?.cancel()
            translationsPersistJob = null
            if (commentsDirty) {
                commentsDirty = false
                writeCommentsFileLocked()
            }
            if (translationsDirty) {
                translationsDirty = false
                writeTranslationsFileLocked()
            }
        }
    }

    fun clear() {
        synchronized(lock) {
            commentsPersistJob?.cancel()
            translationsPersistJob?.cancel()
            commentsPersistJob = null
            translationsPersistJob = null
            commentsLoaded = true
            translationsLoaded = true
            commentsDirty = false
            translationsDirty = false
            entries.clear()
            names.clear()
            translations.clear()
            storedFingerprint = null
            if (commentsFile.exists()) commentsFile.delete()
            if (translationsFile.exists()) translationsFile.delete()
        }
    }

    private fun ensureCommentsLoadedLocked() {
        if (commentsLoaded) return
        commentsLoaded = true
        if (!commentsFile.exists()) return
        val raw = runCatching { commentsFile.readText() }.getOrNull() ?: return
        val parsed = runCatching { json.decodeFromString<CommentsFilePayload>(raw) }.getOrNull() ?: return
        if (storedFingerprint == null) storedFingerprint = parsed.addressFingerprint
        if (parsed.addressFingerprint == null || parsed.addressFingerprint == storedFingerprint) {
            entries.putAll(parsed.entries)
            names.putAll(parsed.names)
            evictEntriesLocked()
        }
    }

    private fun ensureTranslationsLoadedLocked() {
        if (translationsLoaded) return
        translationsLoaded = true
        if (!translationsFile.exists()) return
        val raw = runCatching { translationsFile.readText() }.getOrNull() ?: return
        val parsed = runCatching { json.decodeFromString<TranslationsFilePayload>(raw) }.getOrNull() ?: return
        if (storedFingerprint == null) storedFingerprint = parsed.addressFingerprint
        if (parsed.addressFingerprint == null || parsed.addressFingerprint == storedFingerprint) {
            translations.putAll(parsed.translations)
            evictTranslationsLocked()
        }
    }

    private fun evictEntriesLocked() {
        if (entries.size <= maxEntries) return
        entries.entries.sortedBy { it.value.lastAccessedAt }
            .take(entries.size - maxEntries).map { it.key }.forEach { entries.remove(it) }
    }

    private fun evictTranslationsLocked() {
        if (translations.size <= maxTranslations) return
        translations.entries.sortedBy { it.value.lastAccessedAt }
            .take(translations.size - maxTranslations).map { it.key }.forEach { translations.remove(it) }
    }

    private fun scheduleCommentsPersistLocked() {
        if (persistDelayMillis <= 0L) {
            commentsDirty = false
            writeCommentsFileLocked()
            return
        }
        commentsDirty = true
        if (commentsPersistJob?.isActive == true) return
        commentsPersistJob = scope.launch {
            delay(persistDelayMillis)
            synchronized(lock) {
                commentsPersistJob = null
                if (commentsDirty) {
                    commentsDirty = false
                    writeCommentsFileLocked()
                }
            }
        }
    }

    private fun scheduleTranslationsPersistLocked() {
        if (persistDelayMillis <= 0L) {
            translationsDirty = false
            writeTranslationsFileLocked()
            return
        }
        translationsDirty = true
        if (translationsPersistJob?.isActive == true) return
        translationsPersistJob = scope.launch {
            delay(persistDelayMillis)
            synchronized(lock) {
                translationsPersistJob = null
                if (translationsDirty) {
                    translationsDirty = false
                    writeTranslationsFileLocked()
                }
            }
        }
    }

    private fun writeCommentsFileLocked() {
        var encoded = json.encodeToString(CommentsFilePayload(storedFingerprint, entries, names))
        while (entries.isNotEmpty() && encoded.toByteArray(Charsets.UTF_8).size > maxFileBytes) {
            val oldest = entries.entries.minByOrNull { it.value.lastAccessedAt }?.key ?: break
            entries.remove(oldest)
            encoded = json.encodeToString(CommentsFilePayload(storedFingerprint, entries, names))
        }
        atomicWrite(commentsFile, encoded)
    }

    private fun writeTranslationsFileLocked() {
        var encoded = json.encodeToString(TranslationsFilePayload(storedFingerprint, translations))
        while (translations.isNotEmpty() && encoded.toByteArray(Charsets.UTF_8).size > maxFileBytes) {
            val oldest = translations.entries.minByOrNull { it.value.lastAccessedAt }?.key ?: break
            translations.remove(oldest)
            encoded = json.encodeToString(TranslationsFilePayload(storedFingerprint, translations))
        }
        atomicWrite(translationsFile, encoded)
    }

    private fun atomicWrite(target: File, content: String) {
        runCatching {
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, "${target.name}.tmp")
            tmp.writeText(content)
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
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
        id = id, rev = rev, author = author, text = text.map { it.toStored() }, url = url,
        createdAt = createdAt, language = language, likes = likes, score = score,
        recommendation = recommendation?.name, spoiler = spoiler, replies = replies,
    )

    private fun StoredComment.toDomain(): Comment = Comment(
        id = id, rev = rev, author = author, text = text.map { it.toDomain() }, url = url,
        createdAt = createdAt, language = language, likes = likes, score = score,
        recommendation = recommendation?.let { runCatching { Comment.Recommendation.valueOf(it) }.getOrNull() },
        spoiler = spoiler, replies = replies,
    )

    private fun CommentGroup.toStored(): StoredGroup = StoredGroup(
        ref = ref, site = site, name = name, ofChapter = ofChapter, label = label, count = count,
        url = url, orders = orders.map { it.id }, order = order.id, items = items.map { it.toStored() },
        next = next, stale = stale,
    )

    private fun StoredGroup.toDomain(): CommentGroup = CommentGroup(
        ref = ref, site = site, name = name, ofChapter = ofChapter, label = label, count = count,
        url = url,
        orders = orders.mapNotNull { id -> CommentOrder.entries.firstOrNull { it.id == id } }
            .ifEmpty { listOf(CommentOrder.BEST) },
        order = CommentOrder.entries.firstOrNull { it.id == order } ?: CommentOrder.BEST,
        items = items.map { it.toDomain() }, next = next, stale = stale,
    )

    private fun CommentSiteState.toStored(): StoredSiteState = StoredSiteState(
        site = site,
        name = name,
        result = result.name,
        pick = pick?.let { StoredPickFrom(it.site, it.series, it.edition) },
    )

    private fun StoredSiteState.toDomain(): CommentSiteState? {
        val r = runCatching { CommentSiteState.Result.valueOf(result) }.getOrNull() ?: return null
        return CommentSiteState(site = site, name = name, result = r, pick = pick?.let { PickFrom(it.site, it.series, it.edition) })
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES = 200
        const val DEFAULT_MAX_TRANSLATIONS = 1000
        const val DEFAULT_MAX_FILE_BYTES = 2 * 1024 * 1024
        const val DEFAULT_PERSIST_DELAY_MILLIS = 1500L
    }
}
