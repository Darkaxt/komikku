package eu.kanade.presentation.scores

import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.times
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import eu.kanade.presentation.manga.components.CoverPlaceholderColor
import eu.kanade.presentation.manga.components.RatioSwitchToPanorama
import eu.kanade.tachiyomi.data.scores.ChipPosition
import eu.kanade.tachiyomi.data.scores.ScoreRating
import eu.kanade.tachiyomi.data.scores.ScoreSite
import tachiyomi.i18n.kmk.KMR
import tachiyomi.presentation.core.i18n.stringResource

/**
 * The rated cover, drawn over the source's cover in the same box. It takes no part in the layout.
 *
 * @param ratio width divided by height of the box
 * @param scale as the source's cover has it; with [ContentScale.Fit] the picture has the shape of the source's
 * @param wide where the shape follows the source's cover, whether the box is the one for a wide cover. A source's
 * cover that is in memory loads while the tile is being composed, after the tile chose its shape: the rated cover
 * then waits until both agree, or it would be asked for twice.
 */
@Composable
internal fun BoxScope.RatedCover(
    tile: ScoredTile?,
    ratio: Float,
    chips: ChipPosition,
    alpha: Float,
    bgColor: Color?,
    shape: Shape = MaterialTheme.shapes.extraSmall,
    scale: ContentScale = ContentScale.Crop,
    wide: Boolean? = null,
) {
    if (tile == null) return
    val sourceRatio = tile.sourceRatio
    val aspect = when {
        wide == null -> ratio
        sourceRatio == null || wide != (sourceRatio <= RatioSwitchToPanorama) -> null
        scale == ContentScale.Fit -> 1 / sourceRatio
        else -> ratio
    }
    val context = LocalContext.current
    val spoken = spokenScores(tile.picture?.ratings.orEmpty())
    Spacer(
        modifier = Modifier
            .matchParentSize()
            .layout { measurable, constraints ->
                val placeable = measurable.measure(constraints)
                val place = CoverPlace.of(placeable.width, density, aspect, chips)
                Snapshot.withoutReadObservation { tile.moveTo(place, context) }
                layout(placeable.width, placeable.height) { placeable.place(0, 0) }
            }
            .clip(shape)
            .alpha(alpha)
            .drawBehind {
                val picture = tile.picture ?: return@drawBehind
                drawRect(bgColor ?: CoverPlaceholderColor)
                drawScaled(picture.painter, scale)
            }
            .semantics { if (spoken.isNotEmpty()) contentDescription = spoken },
    )
}

/** For the source's cover: it is not drawn under a rated one, which may be transparent. */
internal fun Modifier.hiddenByRatedCover(tile: ScoredTile?): Modifier {
    if (tile == null) return this
    return drawWithContent { if (tile.picture == null) drawContent() }
}

private fun DrawScope.drawScaled(painter: Painter, scale: ContentScale) {
    val source = painter.intrinsicSize
    val target = if (source.isSpecified && source.minDimension > 0f) {
        source * scale.computeScaleFactor(source, size)
    } else {
        size
    }
    translate(left = (size.width - target.width) / 2f, top = (size.height - target.height) / 2f) {
        with(painter) { draw(Size(target.width, target.height)) }
    }
}

/** Such as "MyAnimeList 87 percent, AniList 86 percent". */
@Composable
internal fun spokenScores(ratings: List<ScoreRating>): String {
    return ratings.mapNotNull { rating ->
        ScoreSite.fromId(rating.source)?.let {
            stringResource(KMR.strings.scores_spoken_percent, it.displayName, rating.score)
        }
    }.joinToString()
}
