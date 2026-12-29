package eu.kanade.tachiyomi.data.scores

import eu.kanade.tachiyomi.data.backup.create.creators.PreferenceBackupCreator
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import java.util.Locale

class InMemoryPreferenceStore : PreferenceStore {
    private val values = LinkedHashMap<String, Any>()
    private val flows = LinkedHashMap<String, MutableStateFlow<Any?>>()

    private fun <T : Any> pref(key: String, defaultValue: T): Preference<T> {
        val state = flows.getOrPut(key) { MutableStateFlow(values[key] ?: defaultValue) }
        return object : Preference<T> {
            override fun key(): String = key

            @Suppress("UNCHECKED_CAST")
            override fun get(): T = (values[key] as? T) ?: defaultValue

            override fun isSet(): Boolean = values.containsKey(key)

            override fun delete() {
                values.remove(key)
                state.value = defaultValue
            }

            override fun defaultValue(): T = defaultValue

            override fun set(value: T) {
                values[key] = value
                state.value = value
            }

            @Suppress("UNCHECKED_CAST")
            override fun changes(): Flow<T> = state.asStateFlow() as Flow<T>

            override fun stateIn(scope: kotlinx.coroutines.CoroutineScope): kotlinx.coroutines.flow.StateFlow<T> {
                @Suppress("UNCHECKED_CAST")
                return state.asStateFlow() as kotlinx.coroutines.flow.StateFlow<T>
            }
        }
    }

    override fun getString(key: String, defaultValue: String): Preference<String> = pref(key, defaultValue)
    override fun getLong(key: String, defaultValue: Long): Preference<Long> = pref(key, defaultValue)
    override fun getInt(key: String, defaultValue: Int): Preference<Int> = pref(key, defaultValue)
    override fun getFloat(key: String, defaultValue: Float): Preference<Float> = pref(key, defaultValue)
    override fun getBoolean(key: String, defaultValue: Boolean): Preference<Boolean> = pref(key, defaultValue)
    override fun getStringSet(key: String, defaultValue: Set<String>): Preference<Set<String>> = pref(key, defaultValue)

    override fun <T> getObjectFromString(
        key: String,
        defaultValue: T,
        serializer: (T) -> String,
        deserializer: (String) -> T,
    ): Preference<T> = throw UnsupportedOperationException()

    override fun <T> getObjectFromInt(
        key: String,
        defaultValue: T,
        serializer: (T) -> Int,
        deserializer: (Int) -> T,
    ): Preference<T> = throw UnsupportedOperationException()

    override fun getAll(): Map<String, *> = values.toMap()
}

class ScoresPreferencesAndOverridesTest {

    @Test
    fun `turning main switch off keeps per-place settings`() {
        val store = InMemoryPreferenceStore()
        val prefs = ScoresPreferences(store)
        prefs.setServer("https://scores.example.com", "secret-key")
        prefs.showInLibrary.set(false)
        prefs.showInBrowse.set(true)

        prefs.enabled.set(false)
        prefs.isActive() shouldBe false
        prefs.isEnabledFor(ScorePlacement.BROWSE) shouldBe false
        prefs.showInLibrary.get() shouldBe false
        prefs.showInBrowse.get() shouldBe true

        prefs.enabled.set(true)
        prefs.isEnabledFor(ScorePlacement.BROWSE) shouldBe true
        prefs.isEnabledFor(ScorePlacement.LIBRARY) shouldBe false
    }

    @Test
    fun `sites config survives unknown and missing sites`() {
        val store = InMemoryPreferenceStore()
        val prefs = ScoresPreferences(store)
        // Stored value has an unknown future site and is missing animeplanet & animenewsnetwork
        prefs.sitesConfig.set("kitsu:1,future_site:1,myanimelist:0")

        val known = prefs.getKnownSiteConfigs()
        known.map { it.first } shouldContainExactly listOf(
            ScoreSite.KITSU,
            ScoreSite.MYANIMELIST,
            ScoreSite.ANILIST,
            ScoreSite.MANGAUPDATES,
            ScoreSite.ANIMEPLANET,
            ScoreSite.ANIMENEWSNETWORK,
        )
        known[0].second shouldBe true
        known[1].second shouldBe false
        known[2].second shouldBe true // missing sites default to enabled

        // Saving updated known order preserves unknown site
        prefs.setKnownSiteConfigs(known.reversed())
        val allAfterSave = prefs.getAllSiteConfigs()
        allAfterSave.any { it.id == "future_site" && it.enabled } shouldBe true
    }

    @Test
    fun `backup and sync exclude address and key without private settings but keep overrides`() {
        val store = InMemoryPreferenceStore()
        val prefs = ScoresPreferences(store)
        val overrides = ScoreOverridesStore(prefs)
        prefs.setServer("https://scores.example.com", "secret-key")
        prefs.enabled.set(true)
        overrides.link(sourceId = 42L, url = "/manga/abc", mangabakaId = 2060L)

        val creator = PreferenceBackupCreator(mockk(), store)
        val publicKeys = creator.createApp(includePrivatePreferences = false).map { it.key }
        publicKeys shouldNotContain prefs.serverAddress.key()
        publicKeys shouldNotContain prefs.apiKey.key()
        publicKeys shouldNotContain prefs.confirmedServer.key()
        publicKeys shouldContain prefs.enabled.key()
        publicKeys shouldContain prefs.overrides.key()

        val privateKeys = creator.createApp(includePrivatePreferences = true).map { it.key }
        privateKeys shouldContain prefs.serverAddress.key()
        privateKeys shouldContain prefs.apiKey.key()
        privateKeys shouldContain prefs.confirmedServer.key()
        privateKeys shouldContain prefs.overrides.key()
    }

    @Test
    fun `links and suppressions survive restore with different internal manga ids`() {
        val store = InMemoryPreferenceStore()
        val prefs = ScoresPreferences(store)
        val overrides = ScoreOverridesStore(prefs)

        overrides.link(sourceId = 100L, url = "/series/one", mangabakaId = 777L)
        overrides.suppress(sourceId = 100L, url = "/series/two")

        // Simulate restore into a fresh store with the backed-up overrides string
        val restoredStore = InMemoryPreferenceStore()
        val restoredPrefs = ScoresPreferences(restoredStore)
        restoredPrefs.overrides.set(prefs.overrides.get())
        val restoredOverrides = ScoreOverridesStore(restoredPrefs)

        restoredOverrides.get(100L, "/series/one") shouldBe ScoreOverride.Link(777L)
        restoredOverrides.get(100L, "/series/two") shouldBe ScoreOverride.Suppress

        restoredOverrides.automatic(100L, "/series/one")
        restoredOverrides.get(100L, "/series/one") shouldBe null
    }

    @Test
    fun `score rating formats own scale with locale decimal separator and percent`() {
        ScoreRating("myanimelist", 8.67, 87).formatOwnScale(Locale.US) shouldBe "8.7"
        ScoreRating("myanimelist", 8.67, 87).formatOwnScale(Locale.FRANCE) shouldBe "8,7"
        ScoreRating("mangaupdates", 9.0, 90).formatOwnScale(Locale.US) shouldBe "9.0"
        ScoreRating("animenewsnetwork", 7.45, 75).formatOwnScale(Locale.US) shouldBe "7.5"
        ScoreRating("animeplanet", 4.32, 86).formatOwnScale(Locale.US) shouldBe "4.3"
        ScoreRating("animeplanet", 4.32, 86).formatOwnScale(Locale.GERMANY) shouldBe "4,3"
        ScoreRating("anilist", 86.0, 86).formatOwnScale(Locale.US) shouldBe "86%"
        ScoreRating("kitsu", 82.4, 82).formatOwnScale(Locale.US) shouldBe "82%"
        ScoreRating("myanimelist", 8.67, 87).formatPercent() shouldBe "87%"
        ScoreSite.MYANIMELIST.displayName shouldBe "MyAnimeList"
        ScoreSite.ANIMEPLANET.displayName shouldBe "Anime-Planet"
        ScoreSite.ANIMENEWSNETWORK.displayName shouldBe "Anime News Network"
    }

    @Test
    fun `confirmedServer binds address and key across every write order from A to B`() {
        val pairA = ScoreServer("https://scores-a.example.com", "secret-a")
        val pairB = ScoreServer("https://scores-b.example.com", "secret-b")
        val confirmedB = "${pairB.address}\n${pairB.apiKey}"

        // Test every permutation of writing the 3 preferences when restoring/syncing from A to B.
        val permutations = listOf(
            listOf("addr", "key", "confirmed"),
            listOf("addr", "confirmed", "key"),
            listOf("key", "addr", "confirmed"),
            listOf("key", "confirmed", "addr"),
            listOf("confirmed", "addr", "key"),
            listOf("confirmed", "key", "addr"),
        )
        for (order in permutations) {
            val prefs = ScoresPreferences(InMemoryPreferenceStore())
            prefs.setServer("https://scores-a.example.com/", "secret-a")
            val initial = prefs.server()
            initial shouldBe pairA
            initial.toString().contains("secret-a") shouldBe false

            for (step in order) {
                when (step) {
                    "addr" -> prefs.serverAddress.set(pairB.address)
                    "key" -> prefs.apiKey.set(pairB.apiKey)
                    "confirmed" -> prefs.confirmedServer.set(confirmedB)
                }
                val current = prefs.server()
                // Must NEVER be a mixed pair (e.g. A's address with B's key or B's address with A's key)
                (current == null || current == pairA || current == pairB) shouldBe true
                if (current == null) {
                    prefs.isConfigured() shouldBe false
                    prefs.isActive() shouldBe false
                    ScoresClient(prefs).isConfigured shouldBe false
                }
            }
            prefs.server() shouldBe pairB
            prefs.isConfigured() shouldBe true
        }

        // Clearing via setServer invalidates cleanly
        val prefs = ScoresPreferences(InMemoryPreferenceStore())
        prefs.setServer(pairB.address, pairB.apiKey)
        prefs.setServer(pairB.address, "")
        prefs.server() shouldBe null
        prefs.isConfigured() shouldBe false
    }
}
