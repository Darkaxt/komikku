package eu.kanade.presentation.scores

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import eu.kanade.tachiyomi.data.scores.ScoreEntry
import eu.kanade.tachiyomi.data.scores.ScoreRating
import eu.kanade.tachiyomi.data.scores.ScoreSite
import eu.kanade.tachiyomi.data.scores.ScoreStatus
import tachiyomi.i18n.kmk.KMR
import tachiyomi.presentation.core.i18n.stringResource
import java.util.Locale

fun orderedTitlePageRatings(
    entry: ScoreEntry?,
    enabledSites: List<ScoreSite>,
): List<Pair<ScoreSite, ScoreRating>> {
    if (entry == null || entry.status != ScoreStatus.MATCHED || entry.ratings.isEmpty()) {
        return emptyList()
    }
    val bySource = entry.ratings.associateBy { it.source.lowercase(Locale.ROOT) }
    return enabledSites.mapNotNull { site ->
        bySource[site.id]?.let { rating -> site to rating }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TitlePageScoresRow(
    entry: ScoreEntry?,
    enabledSites: List<ScoreSite>,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    centerAlign: Boolean = false,
) {
    val items = remember(entry, enabledSites) {
        orderedTitlePageRatings(entry, enabledSites)
    }
    if (items.isEmpty()) return

    val scoresLabel = stringResource(KMR.strings.scores_title)
    val accessibilitySummary = remember(items, scoresLabel) {
        val parts = items.joinToString(", ") { (site, rating) ->
            "${site.displayName} ${rating.formatOwnScale()}"
        }
        "$scoresLabel: $parts"
    }
    val fontScale = LocalDensity.current.fontScale
    val logoSize = (18f * fontScale).coerceIn(16f, 30f).dp

    Box(
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 48.dp)
            .clickable(
                role = Role.Button,
                onClickLabel = scoresLabel,
                onClick = onClick,
            )
            .clearAndSetSemantics {
                role = Role.Button
                contentDescription = accessibilitySummary
            }
            .padding(vertical = 6.dp),
        contentAlignment = if (centerAlign) Alignment.Center else Alignment.CenterStart,
    ) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(
                space = 12.dp,
                alignment = if (centerAlign) Alignment.CenterHorizontally else Alignment.Start,
            ),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            for ((site, rating) in items) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ScoreSiteLogo(
                        site = site,
                        modifier = Modifier.size(logoSize),
                    )
                    Text(
                        text = rating.formatOwnScale(),
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontWeight = FontWeight.SemiBold,
                        ),
                        maxLines = 1,
                    )
                }
            }
        }
    }
}
