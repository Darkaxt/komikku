package eu.kanade.presentation.reader.appbars

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.MeasurePolicy
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.LayoutDirection
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * The buttons of the reader's bar, all of one size and evenly spread, as in a row. Where they don't fit, [last] stays
 * at the end and the others scroll beside it.
 */
@Composable
internal fun ReaderBarRow(
    last: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    buttons: @Composable () -> Unit,
) {
    val scrollState = rememberScrollState()
    Layout(
        contents = listOf(
            { Layout(buttons, Modifier.horizontalScroll(scrollState), scrolledButtons) },
            last,
        ),
        modifier = modifier,
    ) { (buttonRow, lastButton), constraints ->
        val width = constraints.maxWidth
        val fixed = lastButton.single().measure(constraints.copy(minWidth = 0, minHeight = 0))
        val needed = buttonRow.single().maxIntrinsicWidth(constraints.maxHeight)
        val fits = needed + fixed.width <= width
        val rowWidth = if (fits) width else (width - fixed.width).coerceAtLeast(0)
        val row = buttonRow.single()
            .measure(constraints.copy(minWidth = rowWidth, maxWidth = rowWidth, minHeight = 0))
        val height = maxOf(row.height, fixed.height, constraints.minHeight)
        layout(width, height) {
            val isRtl = layoutDirection == LayoutDirection.Rtl
            row.place(if (!fits && isRtl) fixed.width else 0, (height - row.height) / 2)
            val lastX = when {
                fits -> spreadEvenly(width, needed / fixed.width + 1, fixed.width).last()
                isRtl -> 0
                else -> width - fixed.width
            }
            fixed.place(lastX, (height - fixed.height) / 2)
        }
    }
}

/** As wide as all buttons need. With room for one more they leave its place free. */
private val scrolledButtons = MeasurePolicy { measurables, constraints ->
    val buttons = measurables.map { it.measure(Constraints()) }
    val size = buttons.firstOrNull()?.width ?: 0
    val needed = buttons.sumOf { it.width }
    val height = buttons.maxOfOrNull { it.height } ?: 0
    val visible = constraints.minWidth
    if (needed + size <= visible) {
        val places = spreadEvenly(visible, buttons.size + 1, size)
        layout(visible, height) { buttons.forEachIndexed { index, button -> button.place(places[index], 0) } }
    } else {
        // The last one in view is cut in half, so that one sees that there are more
        val step = if (visible > size * 3 / 2) visible / (floor(visible.toFloat() / size - 0.5f) + 0.5f) else size + 0f
        layout((step * buttons.size).roundToInt(), height) {
            buttons.forEachIndexed { index, button ->
                button.placeRelative((step * index + (step - size) / 2).roundToInt(), 0)
            }
        }
    }
}

private fun MeasureScope.spreadEvenly(width: Int, count: Int, size: Int): IntArray {
    val places = IntArray(count)
    with(Arrangement.SpaceEvenly) { arrange(width, IntArray(count) { size }, layoutDirection, places) }
    return places
}
