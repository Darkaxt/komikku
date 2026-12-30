package eu.kanade.tachiyomi.data.comments

import eu.kanade.tachiyomi.data.scores.ScoreIds
import eu.kanade.tachiyomi.data.scores.ScoreOverride
import eu.kanade.tachiyomi.data.scores.ScoreQueryResolver

/** Builds [CommentsRequest] and its cache key from an explicit snapshot of inputs, never from shared state. */
internal class CommentsRequestBuilder(
    private val queryResolver: ScoreQueryResolver,
    private val pickedStore: CommentsPickedStore,
    private val sourceBaseUrl: (Long) -> String?,
) {
    /** @param names set when the server may know the title by either of two names */
    data class BuiltRequest(
        val request: CommentsRequest,
        val cacheKey: String,
        val names: TitleNames?,
    )

    /**
     * @param absentSitesOff sites the user switched off that the server doesn't list now
     * @param matchedName which of two names the server knows, null while that is not known
     */
    suspend fun build(
        subject: CommentsSubject,
        override: ScoreOverride?,
        trackIds: ScoreIds,
        sites: List<CommentSite>,
        target: String,
        absentSitesOff: List<String> = emptyList(),
        matchedName: (TitleNames) -> String? = { null },
    ): BuiltRequest? {
        val manga = subject.manga
        val chapter = (subject as? CommentsSubject.Chapter)?.chapter
        val source = CommentsSourceParser.parse(manga.url, chapter?.url, sourceBaseUrl(manga.source))
        if (override is ScoreOverride.Suppress && source == null) return null

        val query = queryResolver.resolve(manga, knownTrackIds = trackIds)
        val mode = when {
            override is ScoreOverride.Suppress -> CommentQueryMode.SOURCE_ONLY
            override is ScoreOverride.Link || !trackIds.isEmpty() -> CommentQueryMode.LINKED
            else -> CommentQueryMode.AUTO
        }
        // As for the scores: by hand the entry is certain, but ids can lead to several, and then the name decides
        val names = query.fallbackTitle
            ?.takeIf { mode != CommentQueryMode.SOURCE_ONLY && query.ids?.mangabaka == null }
            ?.let { TitleNames(original = query.title, renamed = it, author = query.author, ids = query.ids) }

        val request = CommentsRequest(
            mode = mode,
            id = (override as? ScoreOverride.Link)?.mangabakaId,
            title = names?.let(matchedName) ?: query.title,
            author = query.author,
            ids = query.ids.takeUnless { mode == CommentQueryMode.SOURCE_ONLY },
            source = source,
            scope = if (chapter != null) "chapter" else "title",
            chapter = (subject as? CommentsSubject.Chapter)?.let { payloadOf(it, PickMatch.of(override, trackIds)) },
            off = (sites.filter { !it.enabled }.map { it.id } + absentSitesOff).take(MAX_SITES_OFF),
            order = sites.filter { it.enabled }.map { it.id },
            target = target,
        )
        return BuiltRequest(request, buildCacheKey(request), names)
    }

    private fun payloadOf(subject: CommentsSubject.Chapter, match: PickMatch) = ChapterQueryPayload(
        name = subject.chapter.name,
        number = subject.chapter.chapterNumber.takeIf { subject.chapter.isRecognizedNumber },
        picked = pickedStore.resolvePicks(
            sourceId = subject.manga.source,
            mangaUrl = subject.manga.url,
            match = match,
            chapter = subject.chapter,
            siblings = subject.siblings,
        ),
    )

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

    private companion object {
        /** More the server refuses. */
        const val MAX_SITES_OFF = 50
    }
}
