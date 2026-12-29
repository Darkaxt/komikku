package eu.kanade.presentation.comments

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.more.settings.Preference
import eu.kanade.presentation.scores.ScoreSiteLogo
import eu.kanade.presentation.scores.SitesOrderSection
import eu.kanade.tachiyomi.data.comments.CommentSite
import eu.kanade.tachiyomi.data.comments.CommentsPreferences
import eu.kanade.tachiyomi.data.comments.CommentsRepository
import eu.kanade.tachiyomi.data.comments.CommentsTranslateMode
import eu.kanade.tachiyomi.data.scores.ScoreSite
import eu.kanade.tachiyomi.util.system.LocaleHelper
import eu.kanade.tachiyomi.util.system.openInBrowser
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import tachiyomi.i18n.kmk.KMR
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import androidx.compose.runtime.collectAsState as collectFlowAsState

/**
 * The groups of the comments for the page "Scores and comments".
 *
 * @param scoresEnabled not used: the comments need the server of the scores, not their main switch
 */
@Suppress("UNUSED_PARAMETER")
@Composable
fun commentsSettingsGroups(scoresEnabled: Boolean): List<Preference.PreferenceGroup> {
    val preferences = remember { Injekt.get<CommentsPreferences>() }
    val repository = remember { Injekt.get<CommentsRepository>() }
    val enabled by preferences.enabled.collectAsState()
    val sites by repository.sites.collectFlowAsState()

    return buildList {
        add(placesGroup(preferences, enabled))
        if (enabled) {
            add(sitesGroup(preferences, repository, sites))
            add(translationGroup(preferences, repository))
        }
        add(creditGroup(sites))
    }
}

@Composable
private fun placesGroup(preferences: CommentsPreferences, enabled: Boolean): Preference.PreferenceGroup {
    val main = Preference.PreferenceItem.SwitchPreference(
        preference = preferences.enabled,
        title = stringResource(KMR.strings.comments_enable),
        subtitle = stringResource(KMR.strings.comments_enable_summary),
    )
    return Preference.PreferenceGroup(
        title = stringResource(KMR.strings.comments_title),
        preferenceItems = if (enabled) {
            persistentListOf(
                main,
                Preference.PreferenceItem.SwitchPreference(
                    preference = preferences.showOnTitlePage,
                    title = stringResource(KMR.strings.comments_place_title_page),
                ),
                Preference.PreferenceItem.SwitchPreference(
                    preference = preferences.showInReader,
                    title = stringResource(KMR.strings.comments_place_reader),
                ),
            )
        } else {
            persistentListOf(main)
        },
    )
}

@Composable
private fun sitesGroup(
    preferences: CommentsPreferences,
    repository: CommentsRepository,
    sites: List<CommentSite>,
): Preference.PreferenceGroup {
    val title = stringResource(KMR.strings.comments_group_sites)
    return Preference.PreferenceGroup(
        title = title,
        preferenceItems = persistentListOf(
            Preference.PreferenceItem.CustomPreference(title = title) {
                // Here and not in the group, which the settings search builds too without showing it
                LaunchedEffect(repository) {
                    try {
                        withContext(Dispatchers.IO) { repository.refreshSites() }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // The remembered sites stay
                    }
                }
                CommentSites(sites, preferences::updateKnownSites)
            },
        ),
    )
}

@Composable
internal fun CommentSites(sites: List<CommentSite>, onChange: (List<CommentSite>) -> Unit) {
    if (sites.isEmpty()) {
        Column(Modifier.padding(horizontal = MaterialTheme.padding.medium, vertical = MaterialTheme.padding.small)) {
            Text(
                text = stringResource(KMR.strings.comments_no_sites_yet),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }
    SitesOrderSection(
        sites = sites.map { it to it.enabled },
        id = { it.id },
        name = { it.name },
        enabled = true,
        onToggleSite = { site, isOn -> onChange(sites.map { if (it.id == site.id) it.copy(enabled = isOn) else it }) },
        onMoveSite = { from, to ->
            if (from in sites.indices && to in sites.indices) {
                onChange(sites.toMutableList().apply { add(to, removeAt(from)) })
            }
        },
        logo = { site -> ScoreSite.fromId(site.id)?.let { ScoreSiteLogo(site = it, modifier = Modifier.size(20.dp)) } },
    )
}

@Composable
private fun translationGroup(
    preferences: CommentsPreferences,
    repository: CommentsRepository,
): Preference.PreferenceGroup {
    val languages by repository.languages.collectFlowAsState()
    val target by preferences.targetLanguage.collectAsState()
    val appLanguage = stringResource(KMR.strings.comments_language_of_app)
    // One that was chosen stays in the list, also when this server doesn't have it
    val entries = remember(languages, target, appLanguage) {
        val named = (languages.to + target).filter { it.isNotEmpty() }.distinct()
            .map { it to LocaleHelper.getDisplayName(it) }
            .sortedBy { it.second }
        (listOf("" to appLanguage) + named).toMap().toImmutableMap()
    }
    val modes = mapOf(
        CommentsTranslateMode.AUTO.id to stringResource(KMR.strings.comments_translate_auto),
        CommentsTranslateMode.ON_TAP.id to stringResource(KMR.strings.comments_translate_on_tap),
        CommentsTranslateMode.NEVER.id to stringResource(KMR.strings.comments_translate_never),
    ).toImmutableMap()
    return Preference.PreferenceGroup(
        title = stringResource(KMR.strings.comments_group_translation),
        preferenceItems = persistentListOf(
            Preference.PreferenceItem.ListPreference(
                preference = preferences.translateMode,
                entries = modes,
                title = stringResource(KMR.strings.comments_translate_setting),
            ),
            Preference.PreferenceItem.ListPreference(
                preference = preferences.targetLanguage,
                entries = entries,
                title = stringResource(KMR.strings.comments_translate_into),
            ),
        ),
    )
}

@Composable
private fun creditGroup(sites: List<CommentSite>): Preference.PreferenceGroup {
    val context = LocalContext.current

    @Composable
    fun link(title: String, url: String) =
        Preference.PreferenceItem.TextPreference(title, subtitle = url, onClick = { context.openInBrowser(url) })

    val models = persistentListOf<Preference.PreferenceItem<out Any, out Any>>(
        link(stringResource(KMR.strings.comments_credit_hymt), "https://huggingface.co/tencent"),
        link(stringResource(KMR.strings.comments_credit_firefox), "https://github.com/mozilla/translations"),
        link(stringResource(KMR.strings.comments_credit_mtran), "https://github.com/xxnuo/MTranServer"),
    )
    return Preference.PreferenceGroup(
        title = stringResource(KMR.strings.comments_group_credit),
        preferenceItems = if (sites.isEmpty()) {
            models
        } else {
            models.add(
                0,
                Preference.PreferenceItem.TextPreference(
                    title = stringResource(KMR.strings.comments_credit_sites),
                    subtitle = sites.joinToString { it.name },
                ),
            )
        },
    )
}
