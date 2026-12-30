package eu.kanade.presentation.comments

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import eu.kanade.tachiyomi.data.comments.Translation
import eu.kanade.tachiyomi.data.comments.TranslationLanguages
import eu.kanade.tachiyomi.util.system.LocaleHelper
import kotlinx.coroutines.flow.StateFlow
import tachiyomi.i18n.MR
import tachiyomi.i18n.kmk.KMR
import tachiyomi.presentation.core.i18n.stringResource

internal fun hasLine(translation: Translation?): Boolean = when (translation) {
    null, Translation.None, Translation.Unsupported -> false
    else -> true
}

/** Where a comment's translation stands, always one row high. Nothing when there is nothing to say or to do. */
@Composable
internal fun TranslationLine(
    translation: Translation?,
    original: Boolean,
    languages: StateFlow<TranslationLanguages>,
    onToggleOriginal: () -> Unit,
    onTranslate: (from: String?) -> Unit,
    onLoadAgain: () -> Unit,
) {
    var choosing by rememberSaveable { mutableStateOf(false) }
    when (translation) {
        null, Translation.None, Translation.Unsupported -> Unit
        is Translation.Offered -> LineButton(stringResource(KMR.strings.comments_translate)) {
            if (translation.chooseLanguage) choosing = true else onTranslate(null)
        }
        Translation.Running -> LineText(stringResource(KMR.strings.comments_translating))
        is Translation.Done -> if (translation.text.isEmpty()) {
            LineText(stringResource(KMR.strings.comments_translating))
        } else {
            LineButton(
                if (original) {
                    stringResource(KMR.strings.comments_show_translation)
                } else {
                    stringResource(KMR.strings.comments_translated_from, LocaleHelper.getDisplayName(translation.from))
                },
                onToggleOriginal,
            )
        }
        Translation.Failed ->
            LineButton(stringResource(KMR.strings.comments_translation_failed)) { onTranslate(null) }
        Translation.Outdated -> LineButton(stringResource(KMR.strings.comments_changed), onLoadAgain)
    }

    if (choosing) {
        val from by languages.collectAsState()
        LanguageDialog(
            languages = from.from,
            onDismiss = { choosing = false },
            onChoose = {
                choosing = false
                onTranslate(it)
            },
        )
    }
}

@Composable
private fun LineButton(text: String, onClick: () -> Unit) = TextButton(onClick, Modifier.heightIn(min = 48.dp)) {
    Text(text)
}

@Composable
private fun LineText(text: String) = Row(
    modifier = Modifier.heightIn(min = 48.dp).padding(horizontal = 12.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun LanguageDialog(languages: List<String>, onDismiss: () -> Unit, onChoose: (String) -> Unit) {
    val named = remember(languages) { languages.map { it to LocaleHelper.getDisplayName(it) }.sortedBy { it.second } }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(KMR.strings.comments_choose_language)) },
        text = {
            LazyColumn {
                items(named, key = { it.first }) { (tag, name) ->
                    Text(
                        text = name,
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(role = Role.Button) { onChoose(tag) }
                            .heightIn(min = 48.dp)
                            .padding(vertical = 12.dp),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(MR.strings.action_cancel)) }
        },
    )
}
