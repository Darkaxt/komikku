package eu.kanade.tachiyomi.data.comments

import eu.kanade.tachiyomi.data.scores.ScoreKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.math.abs
import tachiyomi.domain.chapter.model.Chapter as DomainChapter

/**
 * Persists user-picked episodes per title (sourceId, mangaUrl) and site in [CommentsPreferences.pickedEpisodes].
 *
 * Each pick names the chapter it was made for by its address and the [PickMatch] it was made under. Everything else
 * about that chapter is looked up in the source's list when it is needed, as the source may number it anew. Picks of
 * another match are ignored, and pruned on write.
 */
class CommentsPickedStore(
    private val preferences: CommentsPreferences,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Any()

    @Serializable
    data class StoredPick(
        val site: String,
        val series: String,
        val edition: String,
        val episode: String,
        val chapterUrl: String,
        val match: PickMatch,
    )

    /** The picks of one title, now and whenever they change, whatever match they were made under. */
    fun observe(sourceId: Long, mangaUrl: String): Flow<Map<String, List<StoredPick>>> {
        val titleKey = ScoreKey(sourceId, mangaUrl).serialize()
        return preferences.pickedEpisodes.changes().map { parse(it)[titleKey].orEmpty() }.distinctUntilChanged()
    }

    fun pick(
        sourceId: Long,
        mangaUrl: String,
        match: PickMatch,
        from: PickFrom,
        chapter: DomainChapter,
        episode: Episode,
    ) {
        val titleKey = ScoreKey(sourceId, mangaUrl).serialize()
        update { root ->
            val bySite = root.getOrPut(titleKey) { LinkedHashMap() }
            // Drop picks made under another match for this title
            pruneOtherMatches(bySite, match)
            val list = bySite.getOrPut(from.site) { ArrayList() }
            list.removeAll { it.chapterUrl == chapter.url }
            list.add(
                StoredPick(
                    site = from.site,
                    series = from.series,
                    edition = from.edition,
                    episode = episode.id,
                    chapterUrl = chapter.url,
                    match = match,
                ),
            )
        }
    }

    fun removePick(sourceId: Long, mangaUrl: String, site: String, match: PickMatch? = null) {
        val titleKey = ScoreKey(sourceId, mangaUrl).serialize()
        update { root ->
            val bySite = root[titleKey] ?: return@update
            bySite.remove(site)
            if (match != null) pruneOtherMatches(bySite, match)
            if (bySite.isEmpty()) root.remove(titleKey)
        }
    }

    fun getForTitle(sourceId: Long, mangaUrl: String, match: PickMatch): Map<String, List<StoredPick>> {
        val titleKey = ScoreKey(sourceId, mangaUrl).serialize()
        val bySite = readMap()[titleKey].orEmpty()
        if (bySite.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, List<StoredPick>>()
        for ((site, picks) in bySite) {
            val matching = picks.filter { it.match == match }
            if (matching.isNotEmpty()) out[site] = matching
        }
        return out
    }

    /**
     * Resolves at most one [PickedChapterPayload] per site for [chapter] among [siblings], using only picks made
     * under [match]: the one for this very address, otherwise the one for the chapter with the nearest number, of two
     * equally near ones that from which the list goes on unbroken.
     */
    fun resolvePicks(
        sourceId: Long,
        mangaUrl: String,
        match: PickMatch,
        chapter: DomainChapter,
        siblings: List<DomainChapter>,
    ): List<PickedChapterPayload> {
        val bySite = getForTitle(sourceId, mangaUrl, match)
        if (bySite.isEmpty()) return emptyList()

        val siblingByUrl = siblings.associateBy { it.url }
        return bySite.values.mapNotNull { picks ->
            val exact = picks.firstOrNull { it.chapterUrl == chapter.url }
            if (exact != null) {
                exact.toPayload(chapter, exact = true, unbroken = true)
            } else {
                val nearest = nearest(picks, chapter, siblingByUrl)
                val unbroken = nearest.firstOrNull { (_, picked) ->
                    CommentsPickDistance.isUnbroken(picked, chapter, siblings)
                }
                (unbroken ?: nearest.firstOrNull())?.let { (pick, pickedChapter) ->
                    pick.toPayload(pickedChapter, exact = false, unbroken = unbroken != null)
                }
            }
        }
    }

    /**
     * All that are equally near, by the numbers the chapters have now. A pick whose chapter has left the list can't be
     * measured from.
     */
    private fun nearest(
        picks: List<StoredPick>,
        chapter: DomainChapter,
        siblingByUrl: Map<String, DomainChapter>,
    ): List<Pair<StoredPick, DomainChapter>> {
        if (!chapter.isRecognizedNumber) return emptyList()
        return picks
            .mapNotNull { pick ->
                siblingByUrl[pick.chapterUrl]?.takeIf { it.isRecognizedNumber }?.let { pick to it }
            }
            .groupBy { (_, picked) -> abs(chapter.chapterNumber - picked.chapterNumber) }
            .minByOrNull { (distance, _) -> distance }
            ?.value.orEmpty()
    }

    private fun StoredPick.toPayload(pickedChapter: DomainChapter, exact: Boolean, unbroken: Boolean) =
        PickedChapterPayload(
            site = site,
            series = series,
            edition = edition,
            episode = episode,
            number = pickedChapter.chapterNumber.takeIf { pickedChapter.isRecognizedNumber },
            exact = exact,
            unbroken = unbroken,
        )

    private fun pruneOtherMatches(
        bySite: MutableMap<String, MutableList<StoredPick>>,
        match: PickMatch,
    ) {
        val iter = bySite.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            entry.value.removeAll { it.match != match }
            if (entry.value.isEmpty()) iter.remove()
        }
    }

    private fun update(transform: (MutableMap<String, MutableMap<String, MutableList<StoredPick>>>) -> Unit) {
        synchronized(lock) {
            val current = LinkedHashMap<String, MutableMap<String, MutableList<StoredPick>>>()
            for ((title, bySite) in readMap()) {
                current[title] = bySite.mapValuesTo(LinkedHashMap()) { (_, list) -> list.toMutableList() }
            }
            transform(current)
            val encoded = if (current.isEmpty()) "" else json.encodeToString(current)
            preferences.pickedEpisodes.set(encoded)
        }
    }

    private fun readMap(): Map<String, Map<String, List<StoredPick>>> = parse(preferences.pickedEpisodes.get())

    private fun parse(raw: String): Map<String, Map<String, List<StoredPick>>> {
        if (raw.isBlank()) return emptyMap()
        return runCatching {
            json.decodeFromString<Map<String, Map<String, List<StoredPick>>>>(raw)
        }.getOrDefault(emptyMap())
    }
}
