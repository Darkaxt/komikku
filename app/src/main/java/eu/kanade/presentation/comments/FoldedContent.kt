package eu.kanade.presentation.comments

import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import tachiyomi.i18n.kmk.KMR
import tachiyomi.presentation.core.i18n.stringResource

private const val FOLDED_LINES = 12

/** A few lines more are shown at once instead of being hidden behind a button. */
private const val WORTH_FOLDING = 1.25f

private enum class FoldPart { TEXT, BUTTON }

private class Fold {
    /** For measuring, where a state would ask for another round. */
    var isLong = false

    /** For drawing. */
    var fades by mutableStateOf(false)
}

/** Shows about twelve lines of a long [content] and "Show more" below. */
@Composable
internal fun FoldedContent(
    unfolded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val lineHeight = MaterialTheme.typography.bodyMedium.lineHeight
    val fold = remember { Fold() }
    SubcomposeLayout(modifier) { constraints ->
        val textPlaceable = subcompose(FoldPart.TEXT) {
            Box(
                Modifier
                    .clipToBounds()
                    .graphicsLayer {
                        compositingStrategy =
                            if (fold.fades) CompositingStrategy.Offscreen else CompositingStrategy.Auto
                    }
                    .drawWithContent {
                        drawContent()
                        if (fold.fades) {
                            val brush = Brush.verticalGradient(
                                listOf(Color.Black, Color.Transparent),
                                startY = size.height - 2 * lineHeight.toPx(),
                                endY = size.height,
                            )
                            drawRect(brush, blendMode = BlendMode.DstIn)
                        }
                    }
                    .layout { measurable, limits ->
                        val text = measurable.measure(limits.copy(minHeight = 0, maxHeight = Constraints.Infinity))
                        val limit = (lineHeight.toPx() * FOLDED_LINES).toInt()
                        fold.isLong = text.height > limit * WORTH_FOLDING
                        fold.fades = fold.isLong && !unfolded
                        layout(text.width, if (fold.isLong && !unfolded) limit else text.height) { text.place(0, 0) }
                    },
            ) { content() }
        }.first().measure(constraints.copy(minHeight = 0))
        // Composed only for a long text, so that a screen reader finds no button that does nothing
        val buttonPlaceable = if (fold.isLong) {
            subcompose(FoldPart.BUTTON) {
                TextButton(onClick = onToggle) {
                    Text(
                        stringResource(
                            if (unfolded) KMR.strings.comments_show_less else KMR.strings.comments_show_more,
                        ),
                    )
                }
            }.first().measure(constraints.copy(minWidth = 0, minHeight = 0))
        } else {
            null
        }
        layout(textPlaceable.width, textPlaceable.height + (buttonPlaceable?.height ?: 0)) {
            textPlaceable.place(0, 0)
            buttonPlaceable?.placeRelative(0, textPlaceable.height)
        }
    }
}
