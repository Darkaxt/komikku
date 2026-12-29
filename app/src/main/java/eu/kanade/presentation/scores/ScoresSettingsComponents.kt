package eu.kanade.presentation.scores

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DragHandle
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import dev.icerock.moko.resources.StringResource
import eu.kanade.tachiyomi.data.scores.RatedCoverUrlBuilder
import eu.kanade.tachiyomi.data.scores.ScoreSite
import eu.kanade.tachiyomi.data.scores.ScoreTheme
import eu.kanade.tachiyomi.data.scores.ScoresClient
import eu.kanade.tachiyomi.data.scores.ScoresException
import eu.kanade.tachiyomi.data.scores.ScoresPreferences
import eu.kanade.tachiyomi.data.scores.ScoresRepository
import kotlinx.coroutines.CancellationException
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import sh.calvin.reorderable.ReorderableColumn
import tachiyomi.i18n.MR
import tachiyomi.i18n.kmk.KMR
import tachiyomi.presentation.core.components.material.DISABLED_ALPHA
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource

sealed interface ScoresTestResult {
    data object Idle : ScoresTestResult
    data object Testing : ScoresTestResult
    data object Success : ScoresTestResult
    data object WrongKey : ScoresTestResult
    data object Unreachable : ScoresTestResult
    data object NotConfigured : ScoresTestResult
}

suspend fun runScoresConnectionTest(
    repository: ScoresRepository,
    address: String,
    apiKey: String,
): ScoresTestResult {
    val normalized = ScoresClient.normalizeAddress(address)
    if (normalized == null || apiKey.isBlank()) {
        return ScoresTestResult.NotConfigured
    }
    return try {
        if (repository.testConnection(normalized, apiKey.trim())) {
            ScoresTestResult.Success
        } else {
            ScoresTestResult.WrongKey
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: ScoresException) {
        if (e.isAuthError) ScoresTestResult.WrongKey else ScoresTestResult.Unreachable
    } catch (_: Throwable) {
        ScoresTestResult.Unreachable
    }
}

fun isHttpPublicAddress(address: String): Boolean {
    val normalized = ScoresClient.normalizeAddress(address) ?: return false
    val url = normalized.toHttpUrlOrNull() ?: return false
    if (!url.scheme.equals("http", ignoreCase = true)) return false
    return !RatedCoverUrlBuilder.isPrivateOrLocalHost(url.host)
}

/**
 * Applies a server address edit atomically via [ScoresPreferences.setServer].
 * - Clearing the address clears the key.
 * - Changing to a different server clears the key so the old key is never sent to the new host.
 * - Changing only the notation of the same server (same normalized address) keeps the key.
 *
 * The key that stays is the one confirmed for that very address: the stored one may just have been replaced by that of
 * another server, for example by a sync.
 * Returns false if [rawAddress] is non-blank and invalid.
 */
fun applyServerAddressChange(
    preferences: ScoresPreferences,
    rawAddress: String,
): Boolean {
    val trimmed = rawAddress.trim()
    if (trimmed.isEmpty()) {
        preferences.setServer("", "")
        return true
    }
    val normalized = ScoresClient.normalizeAddress(trimmed) ?: return false
    val nextKey = preferences.server()?.takeIf { it.address == normalized }?.apiKey.orEmpty()
    preferences.setServer(normalized, nextKey)
    return true
}

fun ScoreTheme.titleRes(): StringResource = when (this) {
    ScoreTheme.ROUNDED_BLOCKS -> KMR.strings.scores_theme_rounded_blocks
    ScoreTheme.BLOCKS -> KMR.strings.scores_theme_blocks
    ScoreTheme.BAR -> KMR.strings.scores_theme_bar
    ScoreTheme.BOXES -> KMR.strings.scores_theme_boxes
    ScoreTheme.SHARP_BLOCKS -> KMR.strings.scores_theme_sharp_blocks
    ScoreTheme.STRIPES -> KMR.strings.scores_theme_stripes
    ScoreTheme.ROUNDED_BLOCKS_LIGHT -> KMR.strings.scores_theme_rounded_blocks_light
    ScoreTheme.BLOCKS_LIGHT -> KMR.strings.scores_theme_blocks_light
    ScoreTheme.BAR_LIGHT -> KMR.strings.scores_theme_bar_light
    ScoreTheme.BOXES_LIGHT -> KMR.strings.scores_theme_boxes_light
    ScoreTheme.SHARP_BLOCKS_LIGHT -> KMR.strings.scores_theme_sharp_blocks_light
    ScoreTheme.STRIPES_LIGHT -> KMR.strings.scores_theme_stripes_light
}

@Composable
fun ScoresTestResultMessage(result: ScoresTestResult): String? = when (result) {
    ScoresTestResult.Idle -> null
    ScoresTestResult.Testing -> stringResource(KMR.strings.scores_test_testing)
    ScoresTestResult.Success -> stringResource(KMR.strings.scores_test_success)
    ScoresTestResult.WrongKey -> stringResource(KMR.strings.scores_test_wrong_key)
    ScoresTestResult.Unreachable -> stringResource(KMR.strings.scores_test_unreachable)
    ScoresTestResult.NotConfigured -> stringResource(KMR.strings.scores_test_not_configured)
}

@Composable
fun ScoresApiKeyDialog(
    initialValue: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var value by remember { mutableStateOf(initialValue) }
    var visible by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = stringResource(KMR.strings.scores_api_key)) },
        text = {
            OutlinedTextField(
                value = value,
                onValueChange = { value = it },
                singleLine = true,
                visualTransformation = if (visible) {
                    VisualTransformation.None
                } else {
                    PasswordVisualTransformation()
                },
                trailingIcon = {
                    IconButton(onClick = { visible = !visible }) {
                        Icon(
                            imageVector = if (visible) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                            contentDescription = stringResource(
                                if (visible) KMR.strings.scores_hide_api_key else KMR.strings.scores_show_api_key,
                            ),
                        )
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(value.trim()) }) {
                Text(text = stringResource(MR.strings.action_ok))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(MR.strings.action_cancel))
            }
        },
    )
}

@Composable
fun ScoresSitesOrderSection(
    sites: List<Pair<ScoreSite, Boolean>>,
    enabled: Boolean,
    onToggleSite: (ScoreSite, Boolean) -> Unit,
    onMoveSite: (fromIndex: Int, toIndex: Int) -> Unit,
    modifier: Modifier = Modifier,
) = SitesOrderSection(
    sites = sites,
    id = { it.id },
    name = { it.displayName },
    enabled = enabled,
    onToggleSite = onToggleSite,
    onMoveSite = onMoveSite,
    modifier = modifier,
    logo = { ScoreSiteLogo(site = it, modifier = Modifier.size(20.dp)) },
)

/** Sites with a switch each, in an order the user can change. For the scores and the comments. */
@Composable
fun <T> SitesOrderSection(
    sites: List<Pair<T, Boolean>>,
    id: (T) -> String,
    name: (T) -> String,
    enabled: Boolean,
    onToggleSite: (T, Boolean) -> Unit,
    onMoveSite: (fromIndex: Int, toIndex: Int) -> Unit,
    modifier: Modifier = Modifier,
    logo: @Composable (T) -> Unit,
) {
    ReorderableColumn(
        list = sites,
        onSettle = { fromIndex, toIndex ->
            if (enabled && fromIndex != toIndex) {
                onMoveSite(fromIndex, toIndex)
            }
        },
        modifier = modifier
            .fillMaxWidth()
            .alpha(if (enabled) 1f else DISABLED_ALPHA)
            .padding(horizontal = MaterialTheme.padding.medium, vertical = MaterialTheme.padding.small),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) { index, (site, siteEnabled), _ ->
        key(id(site)) {
            ReorderableItem {
                val moveUpLabel = stringResource(KMR.strings.scores_site_move_up, name(site))
                val moveDownLabel = stringResource(KMR.strings.scores_site_move_down, name(site))
                val dragLabel = stringResource(KMR.strings.scores_site_drag_handle, name(site))

                val accessibilityActions = buildList {
                    if (enabled && index > 0) {
                        add(
                            CustomAccessibilityAction(moveUpLabel) {
                                onMoveSite(index, index - 1)
                                true
                            },
                        )
                    }
                    if (enabled && index < sites.lastIndex) {
                        add(
                            CustomAccessibilityAction(moveDownLabel) {
                                onMoveSite(index, index + 1)
                                true
                            },
                        )
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics {
                            if (accessibilityActions.isNotEmpty()) {
                                customActions = accessibilityActions
                            }
                        }
                        .clickable(enabled = enabled) { onToggleSite(site, !siteEnabled) }
                        .padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("site-drag-${id(site)}")
                            .draggableHandle(enabled = enabled),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.DragHandle,
                            contentDescription = dragLabel,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    Box(Modifier.size(20.dp)) { logo(site) }
                    Text(
                        text = name(site),
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.weight(1f),
                    )
                    Switch(
                        checked = siteEnabled,
                        onCheckedChange = { onToggleSite(site, it) },
                        enabled = enabled,
                    )
                }
            }
        }
    }
}

/** @param serverRevision another one loads the same cover again, which an equal [sampleCoverModel] does not */
@Composable
fun ScoresSampleCoverSection(
    sampleCoverModel: Any?,
    enabled: Boolean,
    serverRevision: Long,
    modifier: Modifier = Modifier,
) = key(serverRevision) {
    var loadFailed by remember(sampleCoverModel) { mutableStateOf(false) }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .alpha(if (enabled) 1f else DISABLED_ALPHA)
            .padding(horizontal = MaterialTheme.padding.medium, vertical = MaterialTheme.padding.small),
        contentAlignment = Alignment.CenterStart,
    ) {
        if (sampleCoverModel == null) {
            Text(
                text = stringResource(KMR.strings.scores_sample_no_server),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else if (loadFailed) {
            Text(
                text = stringResource(KMR.strings.scores_sample_load_failed),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            AsyncImage(
                model = sampleCoverModel,
                contentDescription = stringResource(KMR.strings.scores_group_appearance),
                contentScale = ContentScale.Crop,
                onError = { loadFailed = true },
                modifier = Modifier
                    .width(120.dp)
                    .aspectRatio(2f / 3f)
                    .clip(RoundedCornerShape(8.dp)),
            )
        }
    }
}
