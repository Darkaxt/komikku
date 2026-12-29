package eu.kanade.presentation.reader

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.SavedStateHandle
import eu.kanade.domain.base.BasePreferences
import eu.kanade.presentation.manga.components.MangaToolbar
import eu.kanade.presentation.reader.appbars.ReaderBottomBar
import eu.kanade.presentation.scores.ScoreTestSetup
import eu.kanade.tachiyomi.data.comments.CommentsSubject
import eu.kanade.tachiyomi.ui.reader.ReaderViewModel
import eu.kanade.tachiyomi.ui.reader.setting.ReaderBottomButton
import eu.kanade.tachiyomi.ui.reader.setting.ReaderOrientation
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.reader.setting.ReadingMode
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.collections.immutable.toImmutableSet
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.manga.model.Manga
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/** The reader's bar, the title page's menu and the sheet's place in the reader's state. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "w800dp-h800dp")
class CommentsPlacesTest {

    private val composeRule = createAndroidComposeRule<ComponentActivity>()

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(ScoreTestSetup()).around(composeRule)

    @Test
    fun `the bar has the button only where comments are shown and it was not removed`() {
        var opened = 0
        var onClick: (() -> Unit)? by mutableStateOf(null)
        var buttons: ImmutableSet<String> by mutableStateOf(ReaderBottomButton.BUTTONS_DEFAULTS.toImmutableSet())
        composeRule.setContent {
            ReaderBottomBar(
                enabledButtons = buttons,
                readingMode = ReadingMode.LEFT_TO_RIGHT,
                onClickReadingMode = {},
                orientation = ReaderOrientation.FREE,
                onClickOrientation = {},
                cropEnabled = false,
                onClickCropBorder = {},
                onClickSettings = {},
                currentReadingMode = ReadingMode.LEFT_TO_RIGHT,
                dualPageSplitEnabled = false,
                doublePages = false,
                onClickChapterList = {},
                onClickWebView = null,
                onClickBrowser = null,
                onClickShare = null,
                onClickPageLayout = {},
                onClickShiftPage = {},
                onClickComments = onClick,
            )
        }
        fun count() = composeRule.onAllNodesWithContentDescription("Comments").fetchSemanticsNodes().size
        count() shouldBe 0
        onClick = { opened++ }
        composeRule.onNodeWithContentDescription("Comments").performClick()
        opened shouldBe 1
        buttons = persistentSetOf()
        composeRule.waitForIdle()
        count() shouldBe 0
    }

    @Test
    fun `the title page's menu has the entry only where comments are shown`() {
        var opened = 0
        var onClick: (() -> Unit)? by mutableStateOf(null)
        composeRule.setContent {
            MangaToolbar(
                title = "Title",
                hasFilters = false,
                navigateUp = {},
                onClickFilter = {},
                onClickShare = null,
                onClickDownload = null,
                onClickEditCategory = null,
                onClickRefresh = {},
                onClickMigrate = null,
                onClickEditNotes = {},
                onClickEditInfo = null,
                onClickRelatedMangas = null,
                onClickSourceSettings = null,
                onClearManga = {},
                onOpenMangaFolder = null,
                onClickRecommend = null,
                onClickMerge = null,
                onClickMergedSettings = null,
                actionModeCounter = 0,
                onCancelActionMode = {},
                onSelectAll = {},
                onInvertSelection = {},
                titleAlphaProvider = { 1f },
                backgroundAlphaProvider = { 1f },
                onPaletteScreenClick = {},
                onClickComments = onClick,
            )
        }
        composeRule.onNodeWithContentDescription("More options").performClick()
        composeRule.onAllNodesWithText("Comments").fetchSemanticsNodes().size shouldBe 0
        onClick = { opened++ }
        composeRule.onNodeWithText("Comments").performClick()
        opened shouldBe 1
    }

    @Test
    fun `opening and closing the comments changes nothing else in the reader`() {
        val store = Injekt.get<PreferenceStore>()
        val reader = ReaderViewModel(
            SavedStateHandle(),
            sourceManager = mockk(relaxed = true),
            downloadManager = mockk(relaxed = true),
            downloadProvider = mockk(relaxed = true),
            tempFileManager = mockk(relaxed = true),
            imageSaver = mockk(relaxed = true),
            readerPreferences = ReaderPreferences(store),
            basePreferences = BasePreferences(composeRule.activity, store),
            downloadPreferences = DownloadPreferences(store),
            trackPreferences = mockk(relaxed = true),
            trackChapter = mockk(relaxed = true),
            getManga = mockk(relaxed = true),
            getChaptersByMangaId = mockk(relaxed = true),
            getNextChapters = mockk(relaxed = true),
            upsertHistory = mockk(relaxed = true),
            updateChapter = mockk(relaxed = true),
            setMangaViewerFlags = mockk(relaxed = true),
            getIncognitoState = mockk(relaxed = true),
            libraryPreferences = mockk(relaxed = true),
            syncPreferences = mockk(relaxed = true),
            uiPreferences = mockk(relaxed = true),
            getFlatMetadataById = mockk(relaxed = true),
            getMergedMangaById = mockk(relaxed = true),
            getMergedReferencesById = mockk(relaxed = true),
            getMergedChaptersByMangaId = mockk(relaxed = true),
        )
        val before = reader.state.value
        val subject = CommentsSubject.Chapter(Manga.create(), Chapter.create(), emptyList())

        reader.openCommentsDialog(subject)
        reader.state.value shouldBe before.copy(dialog = ReaderViewModel.Dialog.Comments(subject))
        reader.closeDialog()
        reader.state.value shouldBe before

        // An answer that comes late doesn't replace what the user opened meanwhile
        reader.openSettingsDialog()
        reader.openCommentsDialog(subject)
        reader.state.value.dialog shouldBe ReaderViewModel.Dialog.Settings
    }
}
