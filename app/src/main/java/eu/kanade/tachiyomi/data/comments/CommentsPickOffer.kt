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

/**
 * The lists one visitor was last offered. He may have one open, so they stay while a site is merely asked again: until
 * it has answered for good, is switched off, or the match or the server is another one.
 */
internal class CommentsLastOffers {
    private var match = ""
    private var sites = emptyList<CommentSiteState>()

    fun addTo(
        state: CommentsState,
        picks: List<PickedChapterPayload>,
        match: String,
        isOff: (site: String) -> Boolean,
    ): CommentsState {
        val before = sites.takeIf { match == this.match }.orEmpty().filter { !isOff(it.site) }.associateBy { it.site }
        val isAnswer = state.phase == CommentsState.Phase.DONE
        val absent = before.values
            .filter { last -> !isAnswer && (last.pick ?: last.picked) != null && state.sites.none { it.site == last.site } }
            .map { CommentSiteState(it.site, it.name, CommentSiteState.Result.PENDING) }
        val marked = state.copy(sites = state.sites + absent).withPicks(picks, match)
        val shown = marked.copy(
            sites = marked.sites.map { site ->
                val last = before[site.site]
                if (last == null || (isAnswer && site.result != CommentSiteState.Result.PENDING)) {
                    site
                } else {
                    // The list of a choice that was removed is still there to choose from
                    site.copy(pick = site.pick ?: last.pick ?: last.picked?.takeIf { it != site.picked })
                }
            },
        )
        this.match = match
        sites = shown.sites
        return shown
    }
}

private fun PickedChapterPayload.from(match: String) = PickFrom(site, series, edition, match)

/** The site a group's or comment's [ref] belongs to. */
internal fun siteOf(ref: String): String = decodePart(ref.substringBefore(':'))

private fun decodePart(part: String): String = runCatching { URLDecoder.decode(part, "UTF-8") }.getOrDefault(part)
