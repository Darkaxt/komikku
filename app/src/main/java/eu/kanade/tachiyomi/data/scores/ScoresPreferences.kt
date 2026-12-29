package eu.kanade.tachiyomi.data.scores

import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore

class ScoresPreferences(
    preferenceStore: PreferenceStore,
) {
    val serverAddress: Preference<String> = preferenceStore.getString(
        Preference.privateKey("scores_server_address"),
        "",
    )

    val apiKey: Preference<String> = preferenceStore.getString(
        Preference.privateKey("scores_api_key"),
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

    fun isConfigured(): Boolean =
        ScoresClient.normalizeAddress(serverAddress.get()) != null && apiKey.get().isNotBlank()

    fun isActive(): Boolean = isConfigured() && enabled.get()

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
