package eu.kanade.presentation.scores

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import eu.kanade.presentation.comments.commentsSettingsGroups
import eu.kanade.presentation.more.settings.Preference
import eu.kanade.presentation.more.settings.screen.SearchableSettings
import eu.kanade.tachiyomi.data.scores.ChipPosition
import eu.kanade.tachiyomi.data.scores.CoverPicture
import eu.kanade.tachiyomi.data.scores.RatedCoverModel
import eu.kanade.tachiyomi.data.scores.RatedCoverUrlBuilder
import eu.kanade.tachiyomi.data.scores.ScoreSite
import eu.kanade.tachiyomi.data.scores.ScoreTheme
import eu.kanade.tachiyomi.data.scores.ScoresPreferences
import eu.kanade.tachiyomi.data.scores.ScoresRepository
import eu.kanade.tachiyomi.util.system.openInBrowser
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableMap
import kotlinx.coroutines.launch
import tachiyomi.i18n.kmk.KMR
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import androidx.compose.runtime.collectAsState as collectFlowAsState

object SettingsScoresScreen : SearchableSettings {
    @Suppress("unused")
    private fun readResolve(): Any = SettingsScoresScreen

    @ReadOnlyComposable
    @Composable
    override fun getTitleRes() = KMR.strings.scores_and_comments

    @Composable
    override fun getPreferences(): List<Preference> {
        val preferences = remember { Injekt.get<ScoresPreferences>() }
        val repository = remember { Injekt.get<ScoresRepository>() }
        val scoresEnabled by preferences.enabled.collectAsState()

        return buildList {
            add(getServerGroup(preferences = preferences, repository = repository))
            add(
                Preference.PreferenceItem.SwitchPreference(
                    preference = preferences.enabled,
                    title = stringResource(KMR.strings.scores_enable),
                ),
            )
            if (scoresEnabled) {
                add(getPlacesGroup(preferences = preferences, enabled = true))
                add(getSitesGroup(preferences = preferences, enabled = true))
                add(getAppearanceGroup(preferences = preferences, repository = repository, enabled = true))
            }
            addAll(commentsSettingsGroups(scoresEnabled))
            add(getCreditGroup())
        }
    }

    @Composable
    private fun getServerGroup(
        preferences: ScoresPreferences,
        repository: ScoresRepository,
    ): Preference.PreferenceGroup {
        val context = LocalContext.current
        val scope = rememberCoroutineScope()

        val address by preferences.serverAddress.collectAsState()
        val apiKey by preferences.apiKey.collectAsState()
        val server by remember(preferences) { preferences.serverChanges() }
            .collectFlowAsState(initial = preferences.server())
        // Another server, also one from a sync or a restored backup, starts anew: a test that still runs ends in the
        // state of the server it was started for
        var testResult by remember(server) { mutableStateOf<ScoresTestResult>(ScoresTestResult.Idle) }
        // Belongs to this address and key, and closes when a sync or a restored backup replaces them
        var showKeyDialog by remember(address, apiKey) { mutableStateOf(false) }

        if (showKeyDialog) {
            ScoresApiKeyDialog(
                initialValue = apiKey,
                onDismiss = { showKeyDialog = false },
                onConfirm = { newKey ->
                    preferences.replaceApiKey(expectedAddress = address, expectedKey = apiKey, newKey = newKey)
                    showKeyDialog = false
                },
            )
        }

        val showHttpWarning = remember(address) { isHttpPublicAddress(address) }
        val testSubtitle = ScoresTestResultMessage(testResult)

        val items = buildList<Preference.PreferenceItem<out Any, out Any>> {
            add(
                Preference.PreferenceItem.EditTextPreference(
                    preference = preferences.serverAddress,
                    title = stringResource(KMR.strings.scores_server_address),
                    subtitle = address.ifBlank { stringResource(KMR.strings.scores_server_address_summary) }
                        .replace("%", "%%"),
                    onValueChanged = { raw ->
                        val isValid = applyServerAddressChange(preferences, raw)
                        if (!isValid) context.toast(KMR.strings.scores_server_address_invalid)
                        isValid
                    },
                ),
            )
            if (showHttpWarning) {
                add(
                    Preference.PreferenceItem.CustomPreference(
                        title = stringResource(KMR.strings.scores_http_public_warning),
                    ) {
                        Text(
                            text = stringResource(KMR.strings.scores_http_public_warning),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(
                                horizontal = MaterialTheme.padding.medium,
                                vertical = MaterialTheme.padding.extraSmall,
                            ),
                        )
                    },
                )
            }
            add(
                Preference.PreferenceItem.TextPreference(
                    title = stringResource(KMR.strings.scores_api_key),
                    subtitle = if (server != null) {
                        stringResource(KMR.strings.scores_api_key_set)
                    } else {
                        stringResource(KMR.strings.scores_api_key_not_set)
                    },
                    onClick = { showKeyDialog = true },
                ),
            )
            add(
                Preference.PreferenceItem.TextPreference(
                    title = stringResource(KMR.strings.scores_test_connection),
                    subtitle = testSubtitle,
                    // The list hides a row that is not enabled, and a running test has to stay in sight
                    enabled = server != null,
                    onClick = {
                        val target = server ?: return@TextPreference
                        if (testResult is ScoresTestResult.Testing) return@TextPreference
                        testResult = ScoresTestResult.Testing
                        scope.launch {
                            testResult = runScoresConnectionTest(repository, target.address, target.apiKey)
                        }
                    },
                ),
            )
        }

        return Preference.PreferenceGroup(
            title = stringResource(KMR.strings.scores_group_server),
            preferenceItems = persistentListOf<Preference.PreferenceItem<out Any, out Any>>().addAll(items),
        )
    }

    @Composable
    private fun getPlacesGroup(
        preferences: ScoresPreferences,
        enabled: Boolean,
    ): Preference.PreferenceGroup {
        return Preference.PreferenceGroup(
            title = stringResource(KMR.strings.scores_group_places),
            preferenceItems = persistentListOf(
                Preference.PreferenceItem.SwitchPreference(
                    preference = preferences.showOnTitlePage,
                    title = stringResource(KMR.strings.scores_place_title_page),
                    enabled = enabled,
                ),
                Preference.PreferenceItem.SwitchPreference(
                    preference = preferences.showInBrowse,
                    title = stringResource(KMR.strings.scores_place_browse),
                    enabled = enabled,
                ),
                Preference.PreferenceItem.SwitchPreference(
                    preference = preferences.showInSearchAndFeeds,
                    title = stringResource(KMR.strings.scores_place_search_and_feeds),
                    enabled = enabled,
                ),
                Preference.PreferenceItem.SwitchPreference(
                    preference = preferences.showInRecommendations,
                    title = stringResource(KMR.strings.scores_place_recommendations),
                    enabled = enabled,
                ),
                Preference.PreferenceItem.SwitchPreference(
                    preference = preferences.showInLibrary,
                    title = stringResource(KMR.strings.scores_place_library),
                    enabled = enabled,
                ),
            ),
        )
    }

    @Composable
    private fun getSitesGroup(
        preferences: ScoresPreferences,
        enabled: Boolean,
    ): Preference.PreferenceGroup {
        val rawSites by preferences.sitesConfig.collectAsState()
        val knownSites = remember(rawSites) { preferences.getKnownSiteConfigs() }

        return Preference.PreferenceGroup(
            title = stringResource(KMR.strings.scores_group_sites),
            preferenceItems = persistentListOf(
                Preference.PreferenceItem.CustomPreference(
                    title = stringResource(KMR.strings.scores_group_sites),
                ) {
                    ScoresSitesOrderSection(
                        sites = knownSites,
                        enabled = enabled,
                        onToggleSite = { site, isOn ->
                            val updated = knownSites.map { (s, on) ->
                                if (s == site) s to isOn else s to on
                            }
                            preferences.setKnownSiteConfigs(updated)
                        },
                        onMoveSite = { fromIndex, toIndex ->
                            if (fromIndex in knownSites.indices && toIndex in knownSites.indices) {
                                val mutable = knownSites.toMutableList()
                                val item = mutable.removeAt(fromIndex)
                                mutable.add(toIndex, item)
                                preferences.setKnownSiteConfigs(mutable)
                            }
                        },
                    )
                },
            ),
        )
    }

    @Composable
    private fun getAppearanceGroup(
        preferences: ScoresPreferences,
        repository: ScoresRepository,
        enabled: Boolean,
    ): Preference.PreferenceGroup {
        val server by remember(preferences) { preferences.serverChanges() }
            .collectFlowAsState(initial = preferences.server())
        val themeId by preferences.theme.collectAsState()
        val sitesRaw by preferences.sitesConfig.collectAsState()
        val coverPictureId by preferences.coverPicture.collectAsState()
        val serverRevision by repository.configurationFlow.collectFlowAsState()

        val sampleUrl = remember(server, themeId, sitesRaw) {
            if (server == null) {
                null
            } else {
                RatedCoverUrlBuilder.buildForId(
                    mangabakaId = SAMPLE_MANGABAKA_ID,
                    aspect = 2f / 3f,
                    widthPx = 384,
                    widthDp = 120f,
                    chipPosition = ChipPosition.BOTTOM,
                    preferences = preferences,
                    requireActive = false,
                    maxRatingsOverride = 3,
                )
            }
        }

        val themeEntries = ScoreTheme.entries
            .associate { it.id to stringResource(it.titleRes()) }
            .toImmutableMap()

        val pictureEntries = mapOf(
            CoverPicture.MANGABAKA.id to stringResource(KMR.strings.scores_cover_picture_mangabaka),
            CoverPicture.SOURCE.id to stringResource(KMR.strings.scores_cover_picture_source),
        ).toImmutableMap()

        val items = buildList<Preference.PreferenceItem<out Any, out Any>> {
            add(
                Preference.PreferenceItem.ListPreference(
                    preference = preferences.theme,
                    entries = themeEntries,
                    title = stringResource(KMR.strings.scores_theme),
                    enabled = enabled,
                ),
            )
            add(
                Preference.PreferenceItem.CustomPreference(
                    title = stringResource(KMR.strings.scores_theme),
                ) {
                    ScoresSampleCoverSection(
                        sampleCoverModel = sampleUrl?.let { RatedCoverModel(it) },
                        enabled = enabled,
                        serverRevision = serverRevision,
                    )
                },
            )
            add(
                Preference.PreferenceItem.ListPreference(
                    preference = preferences.coverPicture,
                    entries = pictureEntries,
                    title = stringResource(KMR.strings.scores_cover_picture),
                    subtitle = if (coverPictureId == CoverPicture.SOURCE.id) {
                        "%s\n${stringResource(KMR.strings.scores_cover_picture_source_note)}"
                    } else {
                        "%s"
                    },
                    enabled = enabled,
                ),
            )
        }

        return Preference.PreferenceGroup(
            title = stringResource(KMR.strings.scores_group_appearance),
            preferenceItems = persistentListOf<Preference.PreferenceItem<out Any, out Any>>().addAll(items),
        )
    }

    @Composable
    private fun getCreditGroup(): Preference.PreferenceGroup {
        val context = LocalContext.current
        return Preference.PreferenceGroup(
            title = stringResource(KMR.strings.scores_group_credit),
            preferenceItems = persistentListOf(
                Preference.PreferenceItem.TextPreference(
                    title = stringResource(KMR.strings.scores_credit_mangabaka),
                    subtitle = "https://mangabaka.org",
                    onClick = { context.openInBrowser("https://mangabaka.org") },
                ),
                Preference.PreferenceItem.TextPreference(
                    title = stringResource(KMR.strings.scores_credit_rpdb),
                    subtitle = "https://ratingposterdb.com",
                    onClick = { context.openInBrowser("https://ratingposterdb.com") },
                ),
                Preference.PreferenceItem.TextPreference(
                    title = stringResource(KMR.strings.scores_credit_mdblist),
                    subtitle = "https://mdblist.com",
                    onClick = { context.openInBrowser("https://mdblist.com") },
                ),
            ),
        )
    }

    private const val SAMPLE_MANGABAKA_ID = 2060L
}
