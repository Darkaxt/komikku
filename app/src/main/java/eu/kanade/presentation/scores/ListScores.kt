package eu.kanade.presentation.scores

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import eu.kanade.tachiyomi.data.scores.ScoreRating
import eu.kanade.tachiyomi.data.scores.ScoreSite

private const val MAX_LIST_CHIPS = 2

private val ChipPadding = 2.dp
private val ChipLogoSize = 13.dp
private val ChipLogoSpacing = 2.dp
private val ChipSpacing = 4.dp
private val ChipsEndSpacing = 6.dp

/** The cover in a list row: as wide as it is high, in a row of 56 dp with 8 dp above and below. */
private val ListCoverWidth = 40.dp

/** The space on both sides of the title in a list row. */
private val ListTitlePadding = 32.dp

/**
 * How many of the chips fit into a list row while the title keeps half of it.
 *
 * @param rowWidth the row without its outer padding
 * @param freeWidth what is left for the title and the chips
 * @param chipWidths the width of each chip
 */
internal fun listChipCount(
    rowWidth: Int,
    freeWidth: Int,
    chipWidths: List<Int>,
    spacing: Int,
    endSpacing: Int,
): Int {
    for (count in chipWidths.size downTo 1) {
        val chips = chipWidths.take(count).sum() + spacing * (count - 1) + endSpacing
        if ((freeWidth - chips) * 2 >= rowWidth) return count
    }
    return 0
}

/** The end of a list row: the scores as text, then [content] with what the row had there before. */
@Composable
internal fun RowScope.ListScores(
    tile: ScoredTile?,
    content: @Composable RowScope.() -> Unit,
) {
    if (tile == null) {
        content()
        return
    }

    val ratings = tile.ratings.take(MAX_LIST_CHIPS)
    val style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium, letterSpacing = 0.sp)
    val textMeasurer = rememberTextMeasurer()
    val textWidths = remember(ratings, style, textMeasurer) {
        ratings.map { textMeasurer.measure(it.formatPercent(), style, maxLines = 1).size.width }
    }

    SubcomposeLayout { constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val end = subcompose("end") {
            Row(verticalAlignment = Alignment.CenterVertically, content = content)
        }.map { it.measure(loose) }
        val endWidth = end.maxOfOrNull { it.width } ?: 0

        val chipExtra = (ChipPadding * 2 + ChipLogoSize + ChipLogoSpacing).roundToPx()
        val endSpacing = if (endWidth > 0) ChipsEndSpacing.roundToPx() else 0
        val count = listChipCount(
            rowWidth = constraints.maxWidth + ListCoverWidth.roundToPx(),
            freeWidth = constraints.maxWidth - endWidth - ListTitlePadding.roundToPx(),
            chipWidths = textWidths.map { it + chipExtra },
            spacing = ChipSpacing.roundToPx(),
            endSpacing = endSpacing,
        )
        val chips = if (count > 0) {
            subcompose("chips") { ListChips(ratings.take(count), style) }
                .map { it.measure(loose.copy(maxWidth = constraints.maxWidth - endWidth)) }
        } else {
            emptyList()
        }
        val chipsWidth = chips.maxOfOrNull { it.width }?.plus(endSpacing) ?: 0

        val height = (end + chips).maxOfOrNull { it.height } ?: 0
        layout(chipsWidth + endWidth, height) {
            chips.forEach { it.placeRelative(0, (height - it.height) / 2) }
            end.forEach { it.placeRelative(chipsWidth, (height - it.height) / 2) }
        }
    }
}

@Composable
private fun ListChips(ratings: List<ScoreRating>, style: TextStyle) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        ratings.forEachIndexed { index, rating ->
            val site = ScoreSite.fromId(rating.source) ?: return@forEachIndexed
            if (index > 0) Spacer(Modifier.width(ChipSpacing))
            val spoken = spokenScores(listOf(rating))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .clip(MaterialTheme.shapes.extraSmall)
                    .background(MaterialTheme.colorScheme.secondaryContainer)
                    .padding(horizontal = ChipPadding, vertical = 1.dp)
                    .clearAndSetSemantics { contentDescription = spoken },
            ) {
                ScoreSiteLogo(site = site, modifier = Modifier.size(ChipLogoSize))
                Spacer(Modifier.width(ChipLogoSpacing))
                Text(
                    text = rating.formatPercent(),
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    style = style,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}
