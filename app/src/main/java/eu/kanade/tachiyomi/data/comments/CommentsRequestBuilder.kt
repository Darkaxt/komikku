package eu.kanade.tachiyomi.data.comments

import eu.kanade.tachiyomi.data.scores.ScoreIds
import eu.kanade.tachiyomi.data.scores.ScoreOverride
import eu.kanade.tachiyomi.data.scores.ScoreQueryResolver
import java.net.URLDecoder

/**
 * Builds [CommentsRequest] and its cache key from an explicit snapshot of inputs
 * (never reading mutable shared state), and annotates returned groups with [CommentGroup.picked].
 */
internal class CommentsRequestBuilder(
    private val queryResolver: ScoreQueryResolver,
    private val pickedStore: CommentsPickedStore,
    private val sourceBaseUrl: (Long) -> String?,
) {
    data class BuiltRequest(
        val request: CommentsRequest,
        val cacheKey: String,
    )

    suspend fun build(
        subject: CommentsSubject,
        override: ScoreOverride?,
        trackIds: ScoreIds,
        sites: List<CommentSite>,
        target: String,
    ): BuiltRequest? {
        val manga = subject.manga
        val chapter = (subject as? CommentsSubject.Chapter)?.chapter
        val baseUrl = sourceBaseUrl(manga.source)
        val source = CommentsSourceParser.parse(manga.url, chapter?.url, baseUrl)

        val query = queryResolver.resolve(manga, knownTrackIds = trackIds)
        val mode: CommentQueryMode
        val id: Long?
        val ids = query.ids

        when (override) {
            is ScoreOverride.Suppress -> {
                if (source == null) return null
                mode = CommentQueryMode.SOURCE_ONLY
                id = null
            }
            is ScoreOverride.Link -> {
                mode = CommentQueryMode.LINKED
                id = override.mangabakaId
            }
            null -> {
                mode = if (!trackIds.isEmpty()) CommentQueryMode.LINKED else CommentQueryMode.AUTO
                id = null
            }
        }

        val off = sites.filter { !it.enabled }.map { it.id }
        val order = sites.filter { it.enabled }.map { it.id }

        val chapterPayload = if (subject is CommentsSubject.Chapter) {
            val match = PickMatch.fromOverride(override)
            val picks = pickedStore.resolvePicks(
                sourceId = manga.source,
                mangaUrl = manga.url,
                match = match,
                chapter = subject.chapter,
                siblings = subject.siblings,
            )
            ChapterQueryPayload(
                name = subject.chapter.name,
                number = subject.chapter.chapterNumber.takeIf { subject.chapter.isRecognizedNumber },
                picked = picks,
            )
        } else {
            null
        }

        val scopeStr = if (subject is CommentsSubject.Chapter) "chapter" else "title"
        val req = CommentsRequest(
            mode = mode,
            id = id,
            title = query.title,
            author = if (mode == CommentQueryMode.LINKED) null else query.author,
            ids = if (mode == CommentQueryMode.SOURCE_ONLY) null else ids,
            source = source,
            scope = scopeStr,
            chapter = chapterPayload,
            off = off,
            order = order,
            target = target,
        )
        return BuiltRequest(request = req, cacheKey = buildCacheKey(req))
    }

    private fun buildCacheKey(req: CommentsRequest): String = buildString {
        append(req.mode.id).append('|')
        append(req.id ?: "").append('|')
        append(req.title).append('|')
        append(req.author ?: "").append('|')
        append(req.ids ?: "").append('|')
        append(req.source ?: "").append('|')
        append(req.scope).append('|')
        append(req.chapter?.name ?: "").append('|')
        append(req.chapter?.number ?: "").append('|')
        append(req.chapter?.picked?.joinToString(";") ?: "").append('|')
        append(req.off.joinToString(",")).append('|')
        append(req.order.joinToString(",")).append('|')
        append(req.target)
    }

    companion object {
        /**
         * Sets [CommentGroup.picked] when the group's `ref` (`site:edition:series[:episode]`)
         * matches one of the picks sent in [req].
         */
        fun annotatePickedGroups(
            groups: List<CommentGroup>,
            req: CommentsRequest,
        ): List<CommentGroup> {
            val picks = req.chapter?.picked.orEmpty()
            if (picks.isEmpty()) return groups
            return groups.map { group ->
                val refParts = parseRef(group.ref) ?: return@map group
                val matched = picks.firstOrNull { p ->
                    p.site == refParts.site &&
                        p.edition == refParts.edition &&
                        p.series == refParts.series
                }
                if (matched != null) {
                    group.copy(picked = PickFrom(matched.site, matched.series, matched.edition))
                } else {
                    group
                }
            }
        }

        private data class RefParts(val site: String, val edition: String, val series: String)

        private fun parseRef(ref: String): RefParts? {
            val parts = ref.split(':')
            if (parts.size < 3) return null
            return RefParts(
                site = decodePart(parts[0]),
                edition = decodePart(parts[1]),
                series = decodePart(parts[2]),
            )
        }

        private fun decodePart(part: String): String =
            runCatching { URLDecoder.decode(part, "UTF-8") }.getOrDefault(part)
    }
}
