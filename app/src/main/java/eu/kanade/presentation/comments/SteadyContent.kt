package eu.kanade.presentation.comments

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Constraints
import kotlinx.coroutines.flow.first
import kotlin.math.roundToInt

private data class Measured<T>(val value: T, val oldHeight: Int, val newHeight: Int)

/**
 * An item of a list whose content changes its height without moving what the user looks at. The new content is measured
 * out of sight first; then content and scroll position change in the same frame. An item that begins above the view
 * keeps its lower edge, or the same part of itself when it fills the view.
 *
 * While the list moves an item that begins above the view waits, as moving the list would stop the finger's scroll.
 *
 * @param keepsTop for a change the user asked for at the item's end, where the new content belongs below his finger
 */
@Composable
internal fun <T : Any> SteadyContent(
    target: T,
    listState: LazyListState,
    itemKey: Any,
    modifier: Modifier = Modifier,
    keepsTop: (old: T, new: T) -> Boolean = { _, _ -> false },
    content: @Composable (T) -> Unit,
) {
    var shown by remember { mutableStateOf(target) }
    var measured by remember { mutableStateOf<Measured<T>?>(null) }
    val next = target.takeIf { it != shown }

    if (next != null) {
        LaunchedEffect(next) {
            val sizes = snapshotFlow {
                measured?.takeIf {
                    it.value == next && !(listState.beginsAbove(itemKey) && listState.isScrollInProgress)
                }
            }.first { it != null }!!
            if (!keepsTop(shown, next)) listState.keepPlace(itemKey, sizes.oldHeight, sizes.newHeight)
            shown = next
        }
    }

    Layout(
        content = {
            Box { content(shown) }
            if (next != null) Box(Modifier.clearAndSetSemantics {}) { content(next) }
        },
        modifier = modifier,
    ) { measurables, constraints ->
        val free = constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity)
        val current = measurables.first().measure(free)
        measurables.getOrNull(1)?.let { hidden ->
            measured = Measured(next!!, current.height, hidden.measure(free).height)
        }
        layout(current.width, current.height) { current.place(0, 0) }
    }
}

private fun LazyListState.beginsAbove(itemKey: Any): Boolean {
    val item = layoutInfo.visibleItemsInfo.firstOrNull { it.key == itemKey } ?: return false
    return item.index == firstVisibleItemIndex && firstVisibleItemScrollOffset > 0
}

private fun LazyListState.keepPlace(itemKey: Any, oldHeight: Int, newHeight: Int) {
    if (oldHeight == newHeight || !beginsAbove(itemKey)) return
    val offset = firstVisibleItemScrollOffset
    val fillsView = oldHeight - offset > layoutInfo.viewportEndOffset
    val newOffset = if (fillsView && oldHeight > 0) {
        (offset.toFloat() / oldHeight * newHeight).roundToInt()
    } else {
        offset + newHeight - oldHeight
    }
    requestScrollToItem(firstVisibleItemIndex, newOffset)
}
