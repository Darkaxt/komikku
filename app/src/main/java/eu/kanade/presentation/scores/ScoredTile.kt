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
import coil3.Image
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
import eu.kanade.tachiyomi.data.scores.cacheKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/** A rated cover that is ready to be drawn, with the scores that are on it and what it was made for. */
internal class RatedPicture(
    val url: String,
    val painter: Painter,
    val ratings: List<ScoreRating>,
    private val entry: ScoreEntry,
    private val sourceCover: String?,
    private val place: CoverPlace,
) {
    fun isOf(entry: ScoreEntry?): Boolean = this.entry.id == entry?.id

    /** Whether it differs from what is wanted now in nothing but its size. */
    fun canReplace(entry: ScoreEntry, sourceCover: String?, place: CoverPlace): Boolean =
        this.entry == entry &&
            this.sourceCover == sourceCover &&
            this.place == place.copy(widthPx = this.place.widthPx, widthDp = this.place.widthDp)
}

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
        val image = memoryCache[MemoryCache.Key(RatedCoverModel(url).cacheKey)]?.image ?: return
        picture = ratedPicture(url, image, entry, title.manga.thumbnailUrl, newPlace, context)
    }

    /**
     * Puts the rated cover in place once it has loaded. Until then the last one of the same entry stays. When it
     * fails the source's cover comes back, unless only the size changed.
     */
    internal suspend fun load(entry: ScoreEntry?, place: CoverPlace?, context: Context) {
        if (picture?.isOf(entry) == false) picture = null
        if (entry == null || entry.ratingsOf(settings.sites).isEmpty()) {
            picture = null
            return
        }
        if (place == null) return
        val title = title
        val sourceCover = title.manga.thumbnailUrl
        try {
            val url = covers.address(title, entry, settings, place)
            if (url != null && picture?.url == url && !covers.isExpired(url)) return
            val image = url?.let { loadImage(it, context) }
            if (url != null && image != null) {
                picture = ratedPicture(url, image, entry, sourceCover, place, context)
                return
            }
            // An expired picture that is still good enough would have come back
            if (url == null || picture?.url == url) picture = null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            logScoresError("Failed to load a rated cover", e)
        }
        if (picture?.canReplace(entry, sourceCover, place) == false) picture = null
    }

    private suspend fun loadImage(url: String, context: Context): Image? {
        val request = ImageRequest.Builder(context)
            .data(RatedCoverModel(url))
            .memoryCacheKey(RatedCoverModel(url).cacheKey)
            .size(Size.ORIGINAL)
            .build()
        return (SingletonImageLoader.get(context).execute(request) as? SuccessResult)?.image
    }

    private fun ratedPicture(
        url: String,
        image: Image,
        entry: ScoreEntry,
        sourceCover: String?,
        place: CoverPlace,
        context: Context,
    ) = RatedPicture(
        url = url,
        painter = image.asPainter(context),
        ratings = entry.ratingsOf(settings.sites).take(place.maxChips),
        entry = entry,
        sourceCover = sourceCover,
        place = place,
    )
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
                // With another key a picture that failed gets another chance, one that is there stays
                combine(
                    snapshotFlow { tile.entry to tile.place },
                    covers.serverRevisions(),
                ) { wanted, _ -> wanted }.collectLatest { (entry, place) ->
                    tile.load(entry, place, context)
                }
            }
        }
    }
    return tile
}
