package eu.kanade.tachiyomi.data.sync

import eu.kanade.tachiyomi.data.backup.create.creators.PreferenceBackupCreator
import eu.kanade.tachiyomi.data.backup.models.BackupPreference
import eu.kanade.tachiyomi.data.backup.models.StringPreferenceValue
import eu.kanade.tachiyomi.data.scores.InMemoryPreferenceStore
import eu.kanade.tachiyomi.data.scores.ScoreOverridesStore
import eu.kanade.tachiyomi.data.scores.ScoresPreferences
import eu.kanade.tachiyomi.data.sync.models.SyncSettings
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.Preference

/**
 * Exercises the sync path (SyncManager's BackupOptions mapping and inbound remote-backup filtering)
 * for score preferences with sensitive settings on and off (#107).
 */
class ScoresSyncPathTest {

    private fun storeWithScores(): Pair<InMemoryPreferenceStore, ScoresPreferences> {
        val store = InMemoryPreferenceStore()
        val prefs = ScoresPreferences(store)
        prefs.setServer("https://scores.example.com", "secret-key")
        ScoreOverridesStore(prefs).link(sourceId = 10L, url = "/manga/1", mangabakaId = 2060L)
        return store to prefs
    }

    @Test
    fun `outbound sync options follow privateSettings switch while always keeping corrections`() {
        val (store, prefs) = storeWithScores()
        val handler = mockk<tachiyomi.core.common.preference.AndroidPreferenceStore> {
            every { getAll() } returns store.getAll()
        }
        val creator = PreferenceBackupCreator(handler = handler)
        val privateKeys = store.getAll().keys.filter { Preference.isPrivate(it) }

        val withoutPrivateOpts = syncBackupOptions(SyncSettings(appSettings = true, privateSettings = false))
        val withoutPrivateKeys = creator.createApp(includePrivatePreferences = withoutPrivateOpts.privateSettings)
            .map { it.key }
        for (privateKey in privateKeys) {
            withoutPrivateKeys shouldNotContain privateKey
        }
        withoutPrivateKeys shouldNotContain prefs.serverAddress.key()
        withoutPrivateKeys shouldNotContain prefs.apiKey.key()
        withoutPrivateKeys shouldContain prefs.overrides.key()

        val withPrivateOpts = syncBackupOptions(SyncSettings(appSettings = true, privateSettings = true))
        val withPrivateKeys = creator.createApp(includePrivatePreferences = withPrivateOpts.privateSettings)
            .map { it.key }
        for (privateKey in privateKeys) {
            withPrivateKeys shouldContain privateKey
        }
        withPrivateKeys shouldContain prefs.serverAddress.key()
        withPrivateKeys shouldContain prefs.apiKey.key()
        withPrivateKeys shouldContain prefs.overrides.key()
    }

    @Test
    fun `inbound remote backup filtering strips private score prefs when privateSettings is off`() {
        val (store, prefs) = storeWithScores()
        val remotePrefs = store.getAll().map { (k, v) ->
            BackupPreference(k, StringPreferenceValue(v.toString()))
        }
        val privateKeys = store.getAll().keys.filter { Preference.isPrivate(it) }

        val filteredOff = filterRemotePreferencesForSync(
            preferences = remotePrefs,
            syncOptions = SyncSettings(appSettings = true, privateSettings = false),
        ).map { it.key }
        for (privateKey in privateKeys) {
            filteredOff shouldNotContain privateKey
        }
        filteredOff shouldNotContain prefs.serverAddress.key()
        filteredOff shouldNotContain prefs.apiKey.key()
        filteredOff shouldContain prefs.overrides.key()

        val filteredOn = filterRemotePreferencesForSync(
            preferences = remotePrefs,
            syncOptions = SyncSettings(appSettings = true, privateSettings = true),
        ).map { it.key }
        for (privateKey in privateKeys) {
            filteredOn shouldContain privateKey
        }
        filteredOn shouldContain prefs.serverAddress.key()
        filteredOn shouldContain prefs.apiKey.key()
        filteredOn shouldContain prefs.overrides.key()
    }
}
