package eu.kanade.tachiyomi.data.scores

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore

class ScoresPreferences(
    preferenceStore: PreferenceStore,
) {
    private val serverLock = Any()

    val serverAddress: Preference<String> = preferenceStore.getString(
        Preference.privateKey("scores_server_address"),
        "",
    )

    val apiKey: Preference<String> = preferenceStore.getString(
        Preference.privateKey("scores_api_key"),
        "",
    )

    val apiKeyServerAddress: Preference<String> = preferenceStore.getString(
        Preference.privateKey("scores_api_key_server_address"),
        "",
    )

    val enabled: Preference<Boolean> = preferenceStore.getBoolean("scores_enabled", true)

    val showOnTitlePage: Preference<Boolean> = preferenceStore.getBoolean("scores_show_title_page", true)
    val showInBrowse: Preference<Boolean> = preferenceStore.getBoolean("scores_show_browse", true)
    val showInSearchAndFeeds: Preference<Boolean> = preferenceStore.getBoolean("scores_show_search_feeds", true)
    val showInRecommendations: Preference<Boolean> = preferenceStore.getBoolean("scores_show_recommendations", true)
    val showInLibrary: Preference<Boolean> = preferenceStore.getBoolean("scores_show_library", true)

    val sitesConfig: Preference<String> = preferenceStore.getString(
        "scores_sites_config",
        encodeSites(ScoreSite.defaultOrder.map { SiteConfig(it.id, true) }),
    )

    val theme: Preference<String> = preferenceStore.getString("scores_theme", ScoreTheme.ROUNDED_BLOCKS.id)

    val coverPicture: Preference<String> = preferenceStore.getString("scores_cover_picture", CoverPicture.MANGABAKA.id)

    // Non-private preference so user links and "no scores" choices are included in normal backups.
    val overrides: Preference<String> = preferenceStore.getString("scores_overrides", "")

    fun setServer(address: String, apiKey: String) {
        synchronized(serverLock) {
            val normalized = ScoresClient.normalizeAddress(address)
            val trimmedKey = apiKey.trim()
            val currentNormalized = ScoresClient.normalizeAddress(serverAddress.get())
            val currentKeyAddress = ScoresClient.normalizeAddress(apiKeyServerAddress.get())
            if (normalized != null &&
                trimmedKey.isNotEmpty() &&
                currentNormalized == normalized &&
                currentKeyAddress == normalized
            ) {
                this.apiKey.set(trimmedKey)
                return
            }
            // Invalidate the address-key binding first so no intermediate state pairs an old key with a new server.
            apiKeyServerAddress.set("")
            serverAddress.set(normalized ?: address.trim())
            this.apiKey.set(trimmedKey)
            if (normalized != null && trimmedKey.isNotEmpty()) {
                apiKeyServerAddress.set(normalized)
            }
        }
    }

    fun server(): ScoreServer? = synchronized(serverLock) {
        serverFrom(serverAddress.get(), apiKey.get(), apiKeyServerAddress.get())
    }

    fun serverChanges(): Flow<ScoreServer?> = combine(
        serverAddress.changes(),
        apiKey.changes(),
        apiKeyServerAddress.changes(),
    ) { address, key, keyAddress ->
        serverFrom(address, key, keyAddress)
    }.distinctUntilChanged()

    fun isConfigured(): Boolean = server() != null

    fun isActive(): Boolean = isConfigured() && enabled.get()

    private fun serverFrom(address: String, key: String, keyAddress: String): ScoreServer? {
        val normalized = ScoresClient.normalizeAddress(address) ?: return null
        val trimmedKey = key.trim()
        if (trimmedKey.isEmpty()) return null
        val normalizedKeyAddress = ScoresClient.normalizeAddress(keyAddress) ?: return null
        if (normalizedKeyAddress != normalized) return null
        return ScoreServer(address = normalized, apiKey = trimmedKey)
    }

    fun isEnabledFor(placement: ScorePlacement): Boolean {
        if (!isActive()) return false
        return when (placement) {
            ScorePlacement.TITLE_PAGE -> showOnTitlePage.get()
            ScorePlacement.BROWSE -> showInBrowse.get()
            ScorePlacement.SEARCH_AND_FEEDS -> showInSearchAndFeeds.get()
            ScorePlacement.RECOMMENDATIONS -> showInRecommendations.get()
            ScorePlacement.LIBRARY -> showInLibrary.get()
        }
    }

    fun getAllSiteConfigs(): List<SiteConfig> = decodeSites(sitesConfig.get())

    fun getKnownSiteConfigs(): List<Pair<ScoreSite, Boolean>> =
        getAllSiteConfigs().mapNotNull { cfg ->
            ScoreSite.fromId(cfg.id)?.let { it to cfg.enabled }
        }

    fun getEnabledSites(): List<ScoreSite> =
        getKnownSiteConfigs().filter { it.second }.map { it.first }

    /**
     * Updates known sites' order and enabled state while preserving any unknown site entries
     * from the stored value so future/older versions don't lose them.
     */
    fun setKnownSiteConfigs(known: List<Pair<ScoreSite, Boolean>>) {
        val unknown = getAllSiteConfigs().filter { ScoreSite.fromId(it.id) == null }
        val merged = known.map { (site, on) -> SiteConfig(site.id, on) } + unknown
        sitesConfig.set(encodeSites(merged))
    }

    fun getTheme(): ScoreTheme = ScoreTheme.fromId(theme.get())

    fun getCoverPicture(): CoverPicture = CoverPicture.fromId(coverPicture.get())

    companion object {
        fun decodeSites(raw: String): List<SiteConfig> {
            val parsed = mutableListOf<SiteConfig>()
            val seen = HashSet<String>()
            if (raw.isNotBlank()) {
                for (token in raw.split(',')) {
                    val trimmed = token.trim()
                    if (trimmed.isEmpty()) continue
                    val sep = trimmed.lastIndexOf(':')
                    val id = (if (sep > 0) trimmed.substring(0, sep) else trimmed).trim().lowercase()
                    if (id.isEmpty() || !seen.add(id)) continue
                    val on = if (sep > 0) trimmed.substring(sep + 1).trim() != "0" else true
                    parsed.add(SiteConfig(id, on))
                }
            }
            for (site in ScoreSite.defaultOrder) {
                if (seen.add(site.id)) {
                    parsed.add(SiteConfig(site.id, true))
                }
            }
            return parsed
        }

        fun encodeSites(configs: List<SiteConfig>): String =
            configs.joinToString(",") { "${it.id}:${if (it.enabled) "1" else "0"}" }
    }
}
