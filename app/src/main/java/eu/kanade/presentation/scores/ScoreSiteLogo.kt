package eu.kanade.presentation.scores

import androidx.compose.foundation.Image
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.scores.ScoreSite

@Composable
fun ScoreSiteLogo(
    site: ScoreSite,
    modifier: Modifier = Modifier,
) {
    val resId = when (site) {
        ScoreSite.MYANIMELIST -> R.drawable.brand_myanimelist
        ScoreSite.ANILIST -> R.drawable.brand_anilist
        ScoreSite.MANGAUPDATES -> R.drawable.brand_mangaupdates
        ScoreSite.KITSU -> R.drawable.brand_kitsu
        ScoreSite.ANIMEPLANET -> R.drawable.brand_animeplanet
        ScoreSite.ANIMENEWSNETWORK -> R.drawable.brand_animenewsnetwork
    }
    Image(
        painter = painterResource(resId),
        contentDescription = site.displayName,
        contentScale = ContentScale.Fit,
        modifier = modifier.clip(RoundedCornerShape(4.dp)),
    )
}
