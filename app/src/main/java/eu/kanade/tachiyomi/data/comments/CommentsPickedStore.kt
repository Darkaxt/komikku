package eu.kanade.tachiyomi.data.comments

import eu.kanade.tachiyomi.data.scores.ScoreKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import tachiyomi.domain.chapter.model.Chapter as DomainChapter
import kotlin.math.abs
import kotlin.math.floor

/**
 * Persists user-picked episodes per title (sourceId, mangaUrl) and site in [CommentsPreferences.pickedEpisodes].
 * Keeps one pick per chapter URL and uses the nearest picked chapter with a number for other chapters,
 * computing `unbroken` from the title's sibling chapters.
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
        val number: Double? = null,
        val chapterUrl: String,
    )

    val changes: Flow<Unit>
        get() = preferences.pickedEpisodes.changes().map { }

    fun pick(
        sourceId: Long,
        mangaUrl: String,
        from: PickFrom,
        chapterUrl: String,
        episode: Episode,
    ) {
        val titleKey = ScoreKey(sourceId, mangaUrl).serialize()
        update { root ->
            val bySite = root.getOrPut(titleKey) { LinkedHashMap() }
            val list = bySite.getOrPut(from.site) { ArrayList() }
            list.removeAll { it.chapterUrl == chapterUrl }
            list.add(
                StoredPick(
                    site = from.site,
                    series = from.series,
                    edition = from.edition,
                    episode = episode.id,
                    number = episode.number,
                    chapterUrl = chapterUrl,
                ),
            )
        }
    }

    fun removePick(sourceId: Long, mangaUrl: String, site: String) {
        val titleKey = ScoreKey(sourceId, mangaUrl).serialize()
        update { root ->
            val bySite = root[titleKey] ?: return@update
            bySite.remove(site)
            if (bySite.isEmpty()) root.remove(titleKey)
        }
    }

    fun removeAllForTitle(sourceId: Long, mangaUrl: String) {
        val titleKey = ScoreKey(sourceId, mangaUrl).serialize()
        update { root ->
            root.remove(titleKey)
        }
    }

    fun getForTitle(sourceId: Long, mangaUrl: String): Map<String, List<StoredPick>> {
        val titleKey = ScoreKey(sourceId, mangaUrl).serialize()
        return readMap()[titleKey].orEmpty()
    }

    /**
     * Resolves the best picked episode for [chapter] among [siblings] (all chapters of the title).
     * Exact match on `chapter.url` wins; otherwise the nearest picked chapter with a recognized number.
     */
    fun resolvePick(
        sourceId: Long,
        mangaUrl: String,
        chapter: DomainChapter,
        siblings: List<DomainChapter>,
    ): PickedChapterPayload? {
        val bySite = getForTitle(sourceId, mangaUrl)
        if (bySite.isEmpty()) return null

        // 1. Exact pick for this very chapter
        for ((_, picks) in bySite) {
            val exact = picks.firstOrNull { it.chapterUrl == chapter.url }
            if (exact != null) {
                return PickedChapterPayload(
                    site = exact.site,
                    series = exact.series,
                    edition = exact.edition,
                    episode = exact.episode,
                    number = exact.number,
                    exact = true,
                    unbroken = true,
                )
            }
        }

        // 2. Nearest pick with a recognized chapter number
        if (!chapter.isRecognizedNumber) return null
        val siblingByUrl = siblings.associateBy { it.url }
        var bestPick: StoredPick? = null
        var bestPickedChapter: DomainChapter? = null
        var bestDistance = Double.MAX_VALUE

        for ((_, picks) in bySite) {
            for (pick in picks) {
                val pickedCh = siblingByUrl[pick.chapterUrl] ?: continue
                if (!pickedCh.isRecognizedNumber) continue
                val dist = abs(chapter.chapterNumber - pickedCh.chapterNumber)
                if (dist < bestDistance) {
                    bestDistance = dist
                    bestPick = pick
                    bestPickedChapter = pickedCh
                }
            }
        }
        val pick = bestPick ?: return null
        val pickedCh = bestPickedChapter ?: return null
        val unbroken = isUnbroken(pickedCh, chapter, siblings)
        return PickedChapterPayload(
            site = pick.site,
            series = pick.series,
            edition = pick.edition,
            episode = pick.episode,
            number = pick.number,
            exact = false,
            unbroken = unbroken,
        )
    }

    private fun update(transform: (MutableMap<String, MutableMap<String, MutableList<StoredPick>>>) -> Unit) {
        synchronized(lock) {
            val current = readMap().mapValuesTo(LinkedHashMap()) { (_, bySite) ->
                bySite.mapValuesTo(LinkedHashMap()) { (_, list) -> list.toMutableList() }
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

            // Check no half-numbers and no duplicate numbers
            val counts = HashMap<Int, Int>()
            for (ch in inRange) {
                if (!isWhole(ch.chapterNumber)) return false
                val n = ch.chapterNumber.toInt()
                counts[n] = (counts[n] ?: 0) + 1
                if (counts[n]!! > 1) return false
            }

            // Check no gaps from lowInt to highInt
            for (n in lowInt..highInt) {
                if (n !in counts) return false
            }

            // Check no season change in range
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
