package eu.kanade.tachiyomi.data.comments

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.net.URLDecoder

/** What an offered or used list of episodes belongs to. It travels as [PickFrom.match]. */
@Serializable
internal data class CommentsPickOffer(
    val server: String,
    val sourceId: Long,
    val mangaId: Long,
    val mangaUrl: String,
    val match: PickMatch,
) {
    fun encode(): String = Json.encodeToString(this)

    companion object {
        fun decode(match: String): CommentsPickOffer? =
            runCatching { Json.decodeFromString<CommentsPickOffer>(match) }.getOrNull()
    }
}

/**
 * Names the lists of episodes in an answer to a question that was asked with [picks], under [match]: the one a site
 * offers, and the user's choice at each site it was sent for, whatever that site's result is.
 */
internal fun CommentsState.withPicks(picks: List<PickedChapterPayload>, match: String): CommentsState = copy(
    groups = groups.map { group ->
        val ref = group.ref.split(':').map(::decodePart)
        val pick = picks.firstOrNull { ref.size >= 3 && listOf(it.site, it.edition, it.series) == ref.take(3) }
        group.copy(picked = pick?.from(match))
    },
    sites = sites.map { site ->
        site.copy(
            pick = site.pick?.copy(match = match),
            picked = picks.firstOrNull { it.site == site.site }?.from(match),
        )
    },
)

private fun PickedChapterPayload.from(match: String) = PickFrom(site, series, edition, match)

private fun decodePart(part: String): String = runCatching { URLDecoder.decode(part, "UTF-8") }.getOrDefault(part)
