package eu.kanade.presentation.scores

import eu.kanade.tachiyomi.data.scores.ScoreEntry
import eu.kanade.tachiyomi.data.scores.ScorePlacement
import eu.kanade.tachiyomi.data.scores.ScoresTestBed
import kotlinx.coroutines.launch
import tachiyomi.domain.manga.model.Manga

internal fun coversOf(bed: ScoresTestBed) = ScoreCovers(
    preferences = bed.preferences,
    observeScores = bed.repository::observe,
    recallScores = bed.repository::rememberedEntry,
    getSource = { null },
    hasCustomCover = { false },
    serverRevision = { bed.repository.configurationFlow },
    dispatcher = bed.dispatcher,
)

/** What a tile of a list or a grid shows, from its first frame until it is detached. */
internal class RepositoryTile(
    bed: ScoresTestBed,
    covers: ScoreCovers,
    val manga: Manga,
    val withPicture: Boolean,
) {
    private val title = manga.scoredIn(ScorePlacement.LIBRARY)!!
    var shown: ScoreEntry? = bed.uncounted { covers.recall(title, withPicture) }
        private set
    val history = mutableListOf(shown)
    private val job = bed.scope.launch {
        covers.observe(title, withPicture).collect {
            shown = it
            history += it
        }
    }

    fun detach() = job.cancel()
}
