package eu.kanade.tachiyomi.data.comments

import eu.kanade.tachiyomi.data.scores.ScoreKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.math.abs
import kotlin.math.floor
import tachiyomi.domain.chapter.model.Chapter as DomainChapter

/**
 * Persists user-picked episodes per title (sourceId, mangaUrl) and site in [CommentsPreferences.pickedEpisodes].
 *
 * Each pick stores the app chapter's number (`chapterNumber`, not the episode's number) for distance
 * calculation, and the [PickMatch] it was made under so picks from an outdated match are ignored
 * and pruned on write without needing an in-memory override history.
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
        val chapterNumber: Double? = null,
        val chapterUrl: String,
        val match: PickMatch = PickMatch(CommentQueryMode.AUTO.id),
    )

    val changes: Flow<Unit>
        get() = preferences.pickedEpisodes.changes().map { }

    fun pick(
        sourceId: Long,
        mangaUrl: String,
        match: PickMatch,
        from: PickFrom,
        chapter: DomainChapter,
        episode: Episode,
    ) {
        val titleKey = ScoreKey(sourceId, mangaUrl).serialize()
        val chNum = chapter.chapterNumber.takeIf { chapter.isRecognizedNumber }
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
                    chapterNumber = chNum,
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
     * Resolves at most one [PickedChapterPayload] per site for [chapter] among [siblings],
     * using only picks made under [match]. Exact match on `chapter.url` wins per site;
     * otherwise the nearest picked chapter with a recognized number for that site.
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
        val results = ArrayList<PickedChapterPayload>(bySite.size)

        for ((_, picks) in bySite) {
            val resolved = resolveForSite(picks, chapter, siblings, siblingByUrl)
            if (resolved != null) results.add(resolved)
        }
        return results
    }

    private fun resolveForSite(
        picks: List<StoredPick>,
        chapter: DomainChapter,
        siblings: List<DomainChapter>,
        siblingByUrl: Map<String, DomainChapter>,
    ): PickedChapterPayload? {
        val exact = picks.firstOrNull { it.chapterUrl == chapter.url }
        if (exact != null) {
            val num = exact.chapterNumber ?: chapter.chapterNumber.takeIf { chapter.isRecognizedNumber }
            return PickedChapterPayload(
                site = exact.site,
                series = exact.series,
                edition = exact.edition,
                episode = exact.episode,
                number = num,
                exact = true,
                unbroken = true,
            )
        }

        if (!chapter.isRecognizedNumber) return null
        var bestPick: StoredPick? = null
        var bestPickedChapter: DomainChapter? = null
        var bestDistance = Double.MAX_VALUE

        for (pick in picks) {
            val pickedCh = siblingByUrl[pick.chapterUrl]
            val pickedNum = pick.chapterNumber ?: pickedCh?.chapterNumber?.takeIf { pickedCh.isRecognizedNumber }
            if (pickedNum == null || pickedCh == null || !pickedCh.isRecognizedNumber) continue
            val dist = abs(chapter.chapterNumber - pickedNum)
            if (dist < bestDistance) {
                bestDistance = dist
                bestPick = pick
                bestPickedChapter = pickedCh
            }
        }
        val pick = bestPick ?: return null
        val pickedCh = bestPickedChapter ?: return null
        val pickedNum = pick.chapterNumber ?: pickedCh.chapterNumber
        val unbroken = isUnbroken(pickedCh, chapter, siblings)
        return PickedChapterPayload(
            site = pick.site,
            series = pick.series,
            edition = pick.edition,
            episode = pick.episode,
            number = pickedNum,
            exact = false,
            unbroken = unbroken,
        )
    }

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

    private fun readMap(): Map<String, Map<String, List<StoredPick>>> {
        val raw = preferences.pickedEpisodes.get()
        if (raw.isBlank()) return emptyMap()
        return runCatching {
            json.decodeFromString<Map<String, Map<String, List<StoredPick>>>>(raw)
        }.getOrDefault(emptyMap())
    }

    companion object {
        private val SEASON_REGEX = Regex("""(?i)\b(?:season|s)\s*(\d+)\b""")

        /**
         * True when the chapters in [siblings] between [picked] and [asked] (inclusive) have whole
         * numbers with no gap, no duplicate number, no half-number, and no season change.
         */
        fun isUnbroken(
            picked: DomainChapter,
            asked: DomainChapter,
            siblings: List<DomainChapter>,
        ): Boolean {
            if (!picked.isRecognizedNumber || !asked.isRecognizedNumber) return false
            val startNum = picked.chapterNumber
            val endNum = asked.chapterNumber
            if (!isWhole(startNum) || !isWhole(endNum)) return false
            val low = minOf(startNum, endNum)
            val high = maxOf(startNum, endNum)
            val lowInt = low.toInt()
            val highInt = high.toInt()

            val inRange = siblings.filter { it.isRecognizedNumber && it.chapterNumber in low..high }
            if (inRange.isEmpty()) return false

            val counts = HashMap<Int, Int>()
            for (ch in inRange) {
                if (!isWhole(ch.chapterNumber)) return false
                val n = ch.chapterNumber.toInt()
                counts[n] = (counts[n] ?: 0) + 1
                if (counts[n]!! > 1) return false
            }
            for (n in lowInt..highInt) {
                if (n !in counts) return false
            }

            val ordered = inRange.sortedBy { it.chapterNumber }
            var currentSeason: Int? = null
            for (ch in ordered) {
                val s = extractSeason(ch.name)
                if (s != null) {
                    if (currentSeason != null && s != currentSeason) return false
                    currentSeason = s
                }
            }
            return true
        }

        private fun isWhole(n: Double): Boolean = n >= 0.0 && floor(n) == n

        private fun extractSeason(name: String): Int? =
            SEASON_REGEX.find(name)?.groupValues?.get(1)?.toIntOrNull()
    }
}
