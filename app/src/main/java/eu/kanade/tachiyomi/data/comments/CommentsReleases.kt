package eu.kanade.tachiyomi.data.comments

import java.util.Locale

/** The order in which the releases of a site that has a chapter several times are offered. */
internal object CommentsReleases {
    /** Those in [target] first; within both groups those with most chapters first. */
    fun sorted(releases: List<Release>, target: String): List<Release> = releases.sortedWith(
        compareByDescending<Release> { isIn(target, languageOf(it.name)) }.thenByDescending { it.count },
    )

    /** A release is named "language · group". */
    private fun languageOf(release: String): String = release.substringBefore('·').trim()

    /** A region doesn't matter ("pt-br" is Portuguese), but simplified and traditional Chinese are two languages. */
    private fun isIn(target: String, language: String): Boolean {
        val wanted = partsOf(target)
        val offered = partsOf(language)
        if (wanted.first() != offered.first()) return false
        return wanted.first() != "zh" || isTraditional(wanted) == isTraditional(offered)
    }

    private fun partsOf(language: String): List<String> = language.lowercase(Locale.ROOT).split('-', '_')

    private fun isTraditional(chinese: List<String>): Boolean =
        "hant" in chinese || ("hans" !in chinese && chinese.any { it == "tw" || it == "hk" || it == "mo" })
}
