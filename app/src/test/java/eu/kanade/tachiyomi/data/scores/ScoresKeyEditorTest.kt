package eu.kanade.tachiyomi.data.scores

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class ScoresKeyEditorTest {

    private val preferences = ScoresPreferences(InMemoryPreferenceStore())
        .apply { setServer("https://first.example.org", "first-key") }

    @Test
    fun `a new key is written for the server it was meant for`() {
        preferences.replaceApiKey("https://first.example.org", "first-key", " new-key ") shouldBe true
        preferences.server() shouldBe ScoreServer("https://first.example.org", "new-key")
    }

    @Test
    fun `a new key is not written when the address or the key has changed since`() {
        val second = ScoreServer("https://second.example.org", "second-key")
        preferences.setServer(second.address, second.apiKey)
        preferences.replaceApiKey("https://first.example.org", "first-key", "draft") shouldBe false
        preferences.replaceApiKey("https://second.example.org", "first-key", "draft") shouldBe false
        preferences.server() shouldBe second
    }
}
