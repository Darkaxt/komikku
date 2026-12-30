package eu.kanade.tachiyomi.data.comments

import tachiyomi.domain.chapter.model.Chapter
import kotlin.math.abs
import kotlin.math.floor

/** Whether an episode picked for one chapter tells the episode of another, by the distance of the two (K3). */
internal object CommentsPickDistance {
    // Also "S2E5"
    private val SEASON = Regex("""(?i)\b(?:season|s)\s*(\d+)(?=\b|ep?\d)""")

    /**
     * True when the source's own list goes from [picked] to [asked], in either direction, in steps of one whole number:
     * without a gap, a double, a half number, a chapter without a number or another season.
     *
     * @param siblings the source's list, in any order: [Chapter.sourceOrder] counts
     */
    fun isUnbroken(picked: Chapter, asked: Chapter, siblings: List<Chapter>): Boolean {
        val list = siblings.sortedBy { it.sourceOrder }
        val pickedAt = list.indexOfFirst { it.url == picked.url }
        val askedAt = list.indexOfFirst { it.url == asked.url }
        if (pickedAt < 0 || askedAt < 0) return false

        val between = list.subList(minOf(pickedAt, askedAt), maxOf(pickedAt, askedAt) + 1)
        if (between.any { !it.isRecognizedNumber || floor(it.chapterNumber) != it.chapterNumber }) return false
        val steps = between.zipWithNext { a, b -> b.chapterNumber - a.chapterNumber }.distinct()
        if (steps.size > 1 || steps.any { abs(it) != 1.0 }) return false

        // The same numbers elsewhere in the list
        val numbers = between.minOf { it.chapterNumber }..between.maxOf { it.chapterNumber }
        if (list.count { it.isRecognizedNumber && it.chapterNumber in numbers } != between.size) return false

        val isNewestFirst = steps.firstOrNull() == -1.0
        return isOneSeason(
            chapters = if (isNewestFirst) between.asReversed() else between,
            before = if (isNewestFirst) list.drop(maxOf(pickedAt, askedAt) + 1) else list.take(minOf(pickedAt, askedAt)).asReversed(),
        )
    }

    /**
     * Often only the first chapter of a season names it.
     *
     * @param chapters from the first to the last
     * @param before those before them, the nearest first
     */
    private fun isOneSeason(chapters: List<Chapter>, before: List<Chapter>): Boolean {
        val first = seasonOf(chapters.first()) ?: before.firstNotNullOfOrNull(::seasonOf)
        return chapters.drop(1).mapNotNull(::seasonOf).all { it == first }
    }

    private fun seasonOf(chapter: Chapter): Int? =
        SEASON.find(chapter.name)?.groupValues?.get(1)?.toIntOrNull()
}
