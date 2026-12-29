package eu.kanade.presentation.scores

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import coil3.SingletonImageLoader
import coil3.compose.AsyncImagePainter
import coil3.compose.asPainter
import coil3.memory.MemoryCache
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.size.Size
import eu.kanade.tachiyomi.data.scores.RatedCoverModel
import eu.kanade.tachiyomi.data.scores.ScoreEntry
import eu.kanade.tachiyomi.data.scores.ScoreRating
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/** A rated cover that is ready to be drawn, with the scores that are on it. */
internal class RatedPicture(
    val url: String,
    val painter: Painter,
    val ratings: List<ScoreRating>,
)

/** The scores of one title in one tile. A tile that is reused for another title gets a new one. */
@Stable
class ScoredTile internal constructor(
    private val covers: ScoreCovers,
    private val settings: ScoreDisplaySettings,
    internal var title: ScoredTitle,
    withPicture: Boolean,
) {
    internal var entry by mutableStateOf(covers.recall(title, withPicture))
    internal var place by mutableStateOf<CoverPlace?>(null)
        private set

    /** Only read while drawing, so that a picture that arrives never causes a new layout. */
    internal var picture by mutableStateOf<RatedPicture?>(null)
        private set

    /** Height divided by width of the source's cover, as the tiles calculate it, once it has loaded. */
    internal var sourceRatio by mutableStateOf<Float?>(null)
        private set

    internal val ratings: List<ScoreRating>
        get() = entry?.ratingsOf(settings.sites).orEmpty()

    fun onSourceCoverLoaded(state: AsyncImagePainter.State.Success) {
        val image = state.result.image
        if (image.width > 0 && image.height > 0) sourceRatio = image.height.toFloat() / image.width
    }

    /** Called during layout. A picture that is still in memory is there for the same frame. */
    internal fun moveTo(newPlace: CoverPlace?, context: Context) {
        if (newPlace == null || newPlace == place) return
        place = newPlace
        val entry = entry
        if (picture != null || entry == null) return
        val url = covers.recallAddress(title, entry, settings, newPlace) ?: return
        val memoryCache = SingletonImageLoader.get(context).memoryCache ?: return
        val image = memoryCache[MemoryCache.Key(memoryKey(url))]?.image ?: return
        picture = RatedPicture(url, image.asPainter(context), ratings.take(newPlace.maxChips))
    }

    /** Puts the rated cover in place once it has loaded. Until then, and when it fails, nothing changes. */
    internal suspend fun load(entry: ScoreEntry?, place: CoverPlace?, context: Context) {
        val ratings = entry?.ratingsOf(settings.sites).orEmpty()
        if (entry == null || ratings.isEmpty()) {
            picture = null
            return
        }
        if (place == null) return
        val url = covers.address(title, entry, settings, place)
        if (url == null) {
            picture = null
            return
        }
        if (picture?.url == url) return
        val request = ImageRequest.Builder(context)
            .data(RatedCoverModel(url))
            .memoryCacheKey(memoryKey(url))
            .size(Size.ORIGINAL)
            .build()
        val result = SingletonImageLoader.get(context).execute(request) as? SuccessResult ?: return
        picture = RatedPicture(url, result.image.asPainter(context), ratings.take(place.maxChips))
    }

    private fun memoryKey(url: String) = "rated:$url"
}

/**
 * Null when the title has no place for scores, or that place is switched off: the tile is then exactly the one
 * without scores.
 *
 * @param withPicture false for layouts that write the scores as text and keep the source's cover
 */
@Composable
internal fun rememberScoredTile(title: ScoredTitle?, withPicture: Boolean = true): ScoredTile? {
    if (title == null) return null
    val covers = LocalScoreCovers.current
    val currentSettings by covers.settings.collectAsState()
    val settings = currentSettings ?: return null
    if (title.placement !in settings.placements || !title.manga.mayHaveScores(withPicture)) return null

    val tile = remember(covers, title.key, settings, withPicture) {
        ScoredTile(covers, settings, title, withPicture)
    }
    SideEffect { tile.title = title }

    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(tile, title, lifecycle, withPicture) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            launch { covers.observe(title, withPicture).collect { tile.entry = it } }
            if (withPicture) {
                snapshotFlow { tile.entry to tile.place }.collectLatest { (entry, place) ->
                    tile.load(entry, place, context)
                }
            }
        }
    }
    return tile
}
