package eu.kanade.tachiyomi.data.comments

import eu.kanade.domain.sync.models.SyncSettings
import eu.kanade.tachiyomi.data.backup.create.creators.PreferenceBackupCreator
import eu.kanade.tachiyomi.data.backup.models.BackupPreference
import eu.kanade.tachiyomi.data.backup.models.StringPreferenceValue
import eu.kanade.tachiyomi.data.scores.InMemoryPreferenceStore
import eu.kanade.tachiyomi.data.scores.ScoreIds
import eu.kanade.tachiyomi.data.scores.ScoreOverridesStore
import eu.kanade.tachiyomi.data.scores.ScoreQueryResolver
import eu.kanade.tachiyomi.data.scores.ScoresClient
import eu.kanade.tachiyomi.data.scores.ScoresPreferences
import eu.kanade.tachiyomi.data.sync.filterRemotePreferencesForSync
import eu.kanade.tachiyomi.data.sync.syncBackupOptions
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.io.File
import java.util.Locale

class CommentsPreferencesAndSyncTest {

    @Test
    fun `comment preferences use normal keys included in backup and sync`() {
        val store = InMemoryPreferenceStore()
        val prefs = CommentsPreferences(store)
        prefs.enabled.set(true)
        prefs.showOnTitlePage.set(false)
        prefs.sitesConfig.set("toons:1,reviews:0")
        prefs.translateMode.set(CommentsTranslateMode.ON_TAP.id)
        prefs.targetLanguage.set("fr")
        CommentsPickedStore(prefs).pick(
            sourceId = 10L,
            mangaUrl = "/manga/1",
            match = PickMatch.of(null, ScoreIds()),
            from = PickFrom("toons", "95", "en"),
            chapter = tachiyomi.domain.chapter.model.Chapter.create().copy(url = "/ch/1", chapterNumber = 1.0),
            episode = Episode("e1", 1.0, "Ep 1", null),
        )

        val creator = PreferenceBackupCreator(mockk(), store)
        val withoutPrivate = creator.createApp(
            includePrivatePreferences = syncBackupOptions(
                SyncSettings(appSettings = true, privateSettings = false),
            ).privateSettings,
        ).map { it.key }

        withoutPrivate shouldContain prefs.enabled.key()
        withoutPrivate shouldContain prefs.showOnTitlePage.key()
        withoutPrivate shouldContain prefs.sitesConfig.key()
        withoutPrivate shouldContain prefs.translateMode.key()
        withoutPrivate shouldContain prefs.targetLanguage.key()
        withoutPrivate shouldContain prefs.pickedEpisodes.key()
        withoutPrivate shouldNotContain prefs.knownSites.key()
        withoutPrivate shouldNotContain prefs.knownLanguages.key()

        // Changing knownSites changes nothing that is backed up
        val before = creator.createApp(includePrivatePreferences = true)
        prefs.setRememberedSites(
            listOf(CommentSiteInfo("toons", "Toons", listOf("chapter"), true, listOf("best"), true)),
        )
        prefs.setRememberedLanguages(TranslationLanguages(listOf("en"), listOf("en", "fr")))
        val after = creator.createApp(includePrivatePreferences = true)
        after shouldBe before

        val remotePrefs = store.getAll().map { (k, v) ->
            BackupPreference(k, StringPreferenceValue(v.toString()))
        }
        val filtered = filterRemotePreferencesForSync(
            preferences = remotePrefs,
            syncOptions = SyncSettings(appSettings = true, privateSettings = false),
        ).map { it.key }
        filtered shouldContain prefs.sitesConfig.key()
        filtered shouldContain prefs.pickedEpisodes.key()
    }

    @Test
    fun `site first seen, switched off, moved, unknown preserved, and restored`() {
        val store = InMemoryPreferenceStore()
        val prefs = CommentsPreferences(store)

        val serverV1 = listOf(
            CommentSiteInfo("toons", "Toons", listOf("chapter"), true, listOf("best"), defaultOn = true),
            CommentSiteInfo("reviews", "Reviews", listOf("title"), false, listOf("best"), defaultOn = false),
        )
        val firstSeen = prefs.mergeSites(serverV1)
        firstSeen.map { it.id to it.enabled } shouldBe listOf("toons" to true, "reviews" to false)

        // Switch off toons, enable reviews, move reviews before toons
        val reordered = listOf(
            firstSeen[1].copy(enabled = true),
            firstSeen[0].copy(enabled = false),
        )
        prefs.updateKnownSites(reordered)
        prefs.mergeSites(serverV1).map { it.id to it.enabled } shouldBe listOf("reviews" to true, "toons" to false)

        // Server removes reviews temporarily and adds newsite
        val serverV2 = listOf(
            serverV1[0],
            CommentSiteInfo("newsite", "New Site", listOf("title"), false, listOf("best"), defaultOn = true),
        )
        val mergedV2 = prefs.mergeSites(serverV2)
        mergedV2.map { it.id to it.enabled } shouldBe listOf("toons" to false, "newsite" to true)
        prefs.updateKnownSites(mergedV2)

        // Server restores reviews: its previous enabled=true choice was preserved
        val serverV3 = serverV1 + serverV2[1]
        val mergedV3 = prefs.mergeSites(serverV3)
        mergedV3.first { it.id == "reviews" }.enabled shouldBe true
    }

    @Test
    fun `resolves target language from explicit setting, app locale, or English fallback`() {
        val prefs = CommentsPreferences(InMemoryPreferenceStore())
        val available = listOf("en", "fr", "zh-Hans", "zh-Hant")

        prefs.resolveTargetLanguage(available, Locale.FRANCE) shouldBe "fr"
        prefs.resolveTargetLanguage(available, Locale.TAIWAN) shouldBe "zh-Hant"
        prefs.resolveTargetLanguage(available, Locale.SIMPLIFIED_CHINESE) shouldBe "zh-Hans"
        prefs.resolveTargetLanguage(available, Locale("pl", "PL")) shouldBe "en"

        prefs.targetLanguage.set("fr")
        prefs.resolveTargetLanguage(available, Locale.US) shouldBe "fr"

        // Stored language not supported by current server falls back without changing stored value
        prefs.targetLanguage.set("de")
        prefs.resolveTargetLanguage(available, Locale.FRANCE) shouldBe "fr"
        prefs.resolveTargetLanguage(available, Locale("pl", "PL")) shouldBe "en"
        prefs.targetLanguage.get() shouldBe "de"
    }

    @Test
    fun `comments stay shown when scores main switch is off`() = runTest {
        val store = InMemoryPreferenceStore()
        val scoresPrefs = ScoresPreferences(store)
        val commentsPrefs = CommentsPreferences(store)
        scoresPrefs.setServer("https://scores.example.test", "key")
        scoresPrefs.enabled.set(false)
        commentsPrefs.enabled.set(true)

        val overrides = ScoreOverridesStore(scoresPrefs)
        val repo = CommentsRepositoryImpl(
            scoresPreferences = scoresPrefs,
            preferences = commentsPrefs,
            client = CommentsClient(scoresPrefs),
            diskCache = CommentsDiskCache(File.createTempFile("comments-test", ".json").apply { deleteOnExit() }),
            queryResolver = ScoreQueryResolver(overrides, { emptyList() }, { null }),
            overrides = overrides,
            pickedStore = CommentsPickedStore(commentsPrefs),
            scoresClient = ScoresClient(scoresPrefs),
            dispatcher = StandardTestDispatcher(testScheduler),
        )

        repo.isShown(CommentsPlace.TITLE_PAGE).first() shouldBe true
        repo.isShown(CommentsPlace.READER).first() shouldBe true
    }
}
