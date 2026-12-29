package eu.kanade.presentation.comments

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cafe.adriel.voyager.core.model.rememberScreenModel
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.components.NavigatorAdaptiveSheet
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.data.comments.CommentsSubject
import eu.kanade.tachiyomi.util.system.openInBrowser
import tachiyomi.i18n.MR
import tachiyomi.i18n.kmk.KMR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource

/** All comments on a title. */
class CommentsScreen(private val mangaId: Long) : Screen() {
    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val mangaId = mangaId
        val model = rememberScreenModel { CommentsScreenModel(load = { loadTitlePage(mangaId) }) }
        CommentsScreenContent(model, navigateUp = navigator::pop)
    }
}

/** The page over the reader. [onDismiss] hides it; the sheet itself stays as long as it is composed. */
@Composable
fun CommentsSheet(subject: CommentsSubject.Chapter, onDismiss: () -> Unit) {
    key(subject.chapter.id) {
        CompositionLocalProvider(LocalDismiss provides onDismiss) {
            NavigatorAdaptiveSheet(
                screen = CommentsSheetScreen(subject.manga.id, subject.chapter.id),
                onDismissRequest = onDismiss,
            )
        }
    }
}

/** Not a part of the screen, which outlives the activity when the device is turned. */
private val LocalDismiss = staticCompositionLocalOf<() -> Unit> { {} }

/** Holds ids only, as Android stores the screens of a navigator when the app is left. */
private class CommentsSheetScreen(
    private val mangaId: Long,
    private val chapterId: Long,
) : Screen() {
    @Composable
    override fun Content() {
        val mangaId = mangaId
        val chapterId = chapterId
        val model = rememberScreenModel { CommentsScreenModel(load = { loadChapterPage(mangaId, chapterId) }) }
        CommentsSheetContent(model, LocalDismiss.current)
    }
}

@Composable
internal fun CommentsScreenContent(model: CommentsScreenModel, navigateUp: () -> Unit) {
    val context = LocalContext.current
    val state by model.state.collectAsStateWithLifecycle()
    val inside = state.view != CommentsView.COMMENTS
    BackHandler(enabled = inside, onBack = model::back)
    Scaffold(
        topBar = { scrollBehavior ->
            AppBar(
                title = viewTitle(state.view),
                subtitle = state.title?.manga?.title,
                navigateUp = if (inside) model::back else navigateUp,
                scrollBehavior = scrollBehavior,
            )
        },
    ) { contentPadding ->
        CommentsPage(
            state = state,
            sites = rememberSites(model),
            model = model,
            onOpenUrl = { context.openInBrowser(it) },
            contentPadding = contentPadding,
            pullToRefresh = true,
        )
    }
}

@Composable
internal fun CommentsSheetContent(model: CommentsScreenModel, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val state by model.state.collectAsStateWithLifecycle()
    val inside = state.view != CommentsView.COMMENTS
    BackHandler(enabled = inside, onBack = model::back)
    // Always the same height: an answer that arrives doesn't move the sheet
    Column(Modifier.fillMaxWidth().fillMaxHeight(SHEET_HEIGHT)) {
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (inside) {
                IconButton(onClick = model::back) {
                    Icon(Icons.AutoMirrored.Outlined.ArrowBack, stringResource(MR.strings.action_webview_back))
                }
            }
            Text(
                text = viewTitle(state.view),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.weight(1f).padding(horizontal = 16.dp).semantics { heading() },
            )
            IconButton(onClick = onDismiss) {
                Icon(Icons.Outlined.Close, stringResource(MR.strings.action_close))
            }
        }
        CommentsPage(
            state = state,
            sites = rememberSites(model),
            model = model,
            onOpenUrl = { context.openInBrowser(it) },
            contentPadding = PaddingValues(),
            // Pulling down closes the sheet
            pullToRefresh = false,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun viewTitle(view: CommentsView): String = stringResource(
    when (view) {
        CommentsView.COMMENTS -> KMR.strings.comments_title
        CommentsView.CHAPTERS -> KMR.strings.comments_choose_chapter
        CommentsView.EPISODES -> KMR.strings.comments_choose_episode
    },
)

private const val SHEET_HEIGHT = 0.9f
