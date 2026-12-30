package eu.kanade.tachiyomi.data.comments

import eu.kanade.tachiyomi.data.scores.SiteConfig
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import java.util.Locale

class CommentsPreferences(
    preferenceStore: PreferenceStore,
) {
    private val json = Json { ignoreUnknownKeys = true }

    // Normal (non-private) keys so backup and sync include them.
    val enabled: Preference<Boolean> = preferenceStore.getBoolean("comments_enabled", true)
    val showOnTitlePage: Preference<Boolean> = preferenceStore.getBoolean("comments_show_title_page", true)
    val showInReader: Preference<Boolean> = preferenceStore.getBoolean("comments_show_reader", true)
    val sitesConfig: Preference<String> = preferenceStore.getString("comments_sites_config", "")
    val translateMode: Preference<String> = preferenceStore.getString(
        "comments_translate_mode",
        CommentsTranslateMode.AUTO.id,
    )
    val targetLanguage: Preference<String> = preferenceStore.getString("comments_target_language", "")
    val knownSites: Preference<String> = preferenceStore.getString(
        Preference.appStateKey("comments_known_sites"),
        "",
    )
    val knownLanguages: Preference<String> = preferenceStore.getString(
        Preference.appStateKey("comments_known_languages"),
        "",
    )
    val pickedEpisodes: Preference<String> = preferenceStore.getString("comments_picked_episodes", "")

    fun isEnabledFor(place: CommentsPlace): Boolean {
        if (!enabled.get()) return false
        return when (place) {
            CommentsPlace.TITLE_PAGE -> showOnTitlePage.get()
            CommentsPlace.READER -> showInReader.get()
        }
    }

    fun getTranslateMode(): CommentsTranslateMode = CommentsTranslateMode.fromId(translateMode.get())

    fun getAllSiteConfigs(): List<SiteConfig> = decodeSites(sitesConfig.get())

    fun setSiteConfigs(configs: List<SiteConfig>) {
        sitesConfig.set(encodeSites(configs))
    }

    /**
     * Merges [serverSites] with the user's stored site order and switches.
     * Unknown stored sites are preserved in [sitesConfig]; new server sites are appended at the end
     * with the server's `defaultOn`.
     */
    fun mergeSites(serverSites: List<CommentSiteInfo>): List<CommentSite> {
        val byId = serverSites.associateBy { it.site.lowercase(Locale.ROOT) }
        val stored = getAllSiteConfigs()
        val seen = HashSet<String>()
        val result = ArrayList<CommentSite>(serverSites.size)

        for (cfg in stored) {
            val id = cfg.id.lowercase(Locale.ROOT)
            val info = byId[id] ?: continue
            if (seen.add(id)) {
                result.add(info.toDomain(cfg.enabled))
            }
        }
        for (info in serverSites) {
            val id = info.site.lowercase(Locale.ROOT)
            if (seen.add(id)) {
                result.add(info.toDomain(info.defaultOn))
            }
        }
        return result
    }

    /** Those the user switched off that are not among the [listed] ones: they may come back. */
    fun absentSitesOff(listed: List<CommentSite>): List<String> {
        val ids = listed.mapTo(HashSet(listed.size)) { it.id.lowercase(Locale.ROOT) }
        return getAllSiteConfigs().filter { !it.enabled && it.id !in ids }.map { it.id }
    }

    /**
     * Updates order and enabled flags for [known] sites while preserving any stored sites
     * the current server does not list.
     */
    fun updateKnownSites(known: List<CommentSite>) {
        val knownIds = known.mapTo(HashSet(known.size)) { it.id.lowercase(Locale.ROOT) }
        val unknown = getAllSiteConfigs().filter { it.id.lowercase(Locale.ROOT) !in knownIds }
        val merged = known.map { SiteConfig(it.id.lowercase(Locale.ROOT), it.enabled) } + unknown
        setSiteConfigs(merged)
    }

    fun getRememberedSites(): List<CommentSiteInfo> {
        val raw = knownSites.get()
        if (raw.isBlank()) return emptyList()
        return runCatching { json.decodeFromString<List<CommentSiteInfo>>(raw) }.getOrDefault(emptyList())
    }

    fun setRememberedSites(sites: List<CommentSiteInfo>) {
        knownSites.set(if (sites.isEmpty()) "" else json.encodeToString(sites))
    }

    @Serializable
    private data class StoredLanguages(
        val from: List<String> = emptyList(),
        val to: List<String> = emptyList(),
    )

    fun getRememberedLanguages(): TranslationLanguages {
        val raw = knownLanguages.get()
        if (raw.isBlank()) return TranslationLanguages(emptyList(), emptyList())
        return runCatching {
            val parsed = json.decodeFromString<StoredLanguages>(raw)
            TranslationLanguages(parsed.from, parsed.to)
        }.getOrDefault(TranslationLanguages(emptyList(), emptyList()))
    }

    fun setRememberedLanguages(languages: TranslationLanguages) {
        knownLanguages.set(
            if (languages.from.isEmpty() && languages.to.isEmpty()) {
                ""
            } else {
                json.encodeToString(StoredLanguages(languages.from, languages.to))
            },
        )
    }

    /**
     * Resolves the effective target language: explicit preference if set and supported by the server
     * (or while the server's list is unknown), otherwise the app's locale if the server translates
     * into it, otherwise English ("en"). Never modifies the stored setting.
     */
    fun resolveTargetLanguage(
        availableTo: List<String>,
        appLocale: Locale = Locale.getDefault(),
    ): String {
        val explicit = targetLanguage.get().trim()
        if (explicit.isNotEmpty()) {
            if (availableTo.isEmpty()) return explicit
            availableTo.firstOrNull { it.equals(explicit, ignoreCase = true) }?.let { return it }
        }
        if (availableTo.isEmpty()) return DEFAULT_LANGUAGE

        val tag = appLocale.toLanguageTag()
        availableTo.firstOrNull { it.equals(tag, ignoreCase = true) }?.let { return it }

        val lang = appLocale.language.lowercase(Locale.ROOT)
        if (lang == "zh") {
            val script = appLocale.script.lowercase(Locale.ROOT)
            val country = appLocale.country.uppercase(Locale.ROOT)
            val zhTag = if (script == "hant" || country in setOf("TW", "HK", "MO")) "zh-Hant" else "zh-Hans"
            availableTo.firstOrNull { it.equals(zhTag, ignoreCase = true) }?.let { return it }
        }
        availableTo.firstOrNull { it.equals(lang, ignoreCase = true) }?.let { return it }
        return DEFAULT_LANGUAGE
    }

    companion object {
        const val DEFAULT_LANGUAGE = "en"

        fun decodeSites(raw: String): List<SiteConfig> {
            if (raw.isBlank()) return emptyList()
            val parsed = mutableListOf<SiteConfig>()
            val seen = HashSet<String>()
            for (token in raw.split(',')) {
                val trimmed = token.trim()
                if (trimmed.isEmpty()) continue
                val sep = trimmed.lastIndexOf(':')
                val id = (if (sep > 0) trimmed.substring(0, sep) else trimmed).trim().lowercase(Locale.ROOT)
                if (id.isEmpty() || !seen.add(id)) continue
                val on = if (sep > 0) trimmed.substring(sep + 1).trim() != "0" else true
                parsed.add(SiteConfig(id, on))
            }
            return parsed
        }

        fun encodeSites(configs: List<SiteConfig>): String =
            configs.joinToString(",") { "${it.id}:${if (it.enabled) "1" else "0"}" }
    }
}
