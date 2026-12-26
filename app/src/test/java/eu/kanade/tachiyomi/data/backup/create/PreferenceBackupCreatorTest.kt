package eu.kanade.tachiyomi.data.backup.create

import eu.kanade.tachiyomi.data.backup.create.creators.PreferenceBackupCreator
import io.kotest.matchers.collections.shouldContainExactly
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.PreferenceStore

class PreferenceBackupCreatorTest {

    @Test
    fun `sync credentials are left out with the private settings`() {
        val preferenceStore = mockk<PreferenceStore> {
            every { getAll() } returns mapOf(
                "connection_sync_client_api_key" to "key",
                "connection_webdav_password" to "password",
                "connection_webdav_url" to "https://example.org",
            )
        }

        PreferenceBackupCreator(mockk(), preferenceStore).createApp(includePrivatePreferences = false)
            .map { it.key } shouldContainExactly listOf("connection_webdav_url")
    }
}
