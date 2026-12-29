package eu.kanade.tachiyomi.data.scores

import eu.kanade.tachiyomi.network.interceptor.ByparrInterceptor
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.source.online.LoginSource
import kotlinx.coroutines.CancellationException
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.util.Locale

/**
 * Builds rated cover URLs according to the server contract and S6 rules,
 * including deciding whether a source's own cover URL may be sent as `img=`.
 */
object RatedCoverUrlBuilder {

    const val THREE_CHIPS_MIN_WIDTH_DP = 130f

    /** The server writes the scores as high as this share of the cover's width. */
    private const val TEXT_SHARE_OF_WIDTH = 0.064f
    private const val READABLE_TEXT_DP = 9.5f
    private const val MAX_FONT_SCALE = 1.5f

    private val ALLOWED_SOURCE_HEADERS = setOf(
        "user-agent",
        "accept",
        "accept-language",
    )

    private val SENSITIVE_QUERY_KEYS = setOf(
        "key",
        "apikey",
        "api_key",
        "token",
        "access_token",
        "auth",
        "sig",
        "signature",
        "pass",
        "password",
        "secret",
        "session",
        "cookie",
    )

    private val PRIVATE_HOST_SUFFIXES = listOf(
        ".local",
        ".localhost",
        ".internal",
        ".lan",
        ".home",
        ".arpa",
        ".localdomain",
        ".ts.net",
    )

    fun build(
        entry: ScoreEntry,
        aspect: Float,
        widthPx: Int,
        widthDp: Float,
        chipPosition: ChipPosition,
        preferences: ScoresPreferences,
        sourceCoverUrl: String? = null,
        source: Source? = null,
    ): String? {
        if (!preferences.isActive()) return null
        val id = entry.id ?: return null
        val enabledSites = preferences.getEnabledSites()
        if (!entry.hasAnyRatingFor(enabledSites)) return null
        return buildForId(
            mangabakaId = id,
            coverVersion = entry.cover,
            aspect = aspect,
            widthPx = widthPx,
            widthDp = widthDp,
            chipPosition = chipPosition,
            preferences = preferences,
            sourceCoverUrl = sourceCoverUrl,
            source = source,
            requireActive = true,
        )
    }

    /**
     * Builds a rated cover URL for a known MangaBaka ID (used by covers, the Scores dialog,
     * and the Settings sample cover). When [requireActive] is false, works whenever a server
     * is configured even if the main switch is off.
     */
    fun buildForId(
        mangabakaId: Long,
        coverVersion: String? = null,
        aspect: Float = 2f / 3f,
        widthPx: Int = 384,
        widthDp: Float = 96f,
        chipPosition: ChipPosition = ChipPosition.BOTTOM,
        preferences: ScoresPreferences,
        sourceCoverUrl: String? = null,
        source: Source? = null,
        requireActive: Boolean = false,
        maxRatingsOverride: Int? = null,
    ): String? {
        if (requireActive) {
            if (!preferences.isActive()) return null
        } else {
            if (!preferences.isConfigured()) return null
        }
        val baseHttp = preferences.server()?.address?.toHttpUrlOrNull() ?: return null
        val enabledSites = preferences.getEnabledSites().ifEmpty { ScoreSite.defaultOrder }
        val maxRatings = maxRatingsOverride ?: if (widthDp >= THREE_CHIPS_MIN_WIDTH_DP) 3 else 2
        val safeAspect = aspect.takeIf { it.isFinite() && it > 0f } ?: (2f / 3f)
        val safeWidth = widthPx.coerceAtLeast(1)

        val builder = baseHttp.newBuilder()
            .addPathSegment("-")
            .addPathSegment("mangabaka")
            .addPathSegment("rating-order")
            .addPathSegment("$mangabakaId.jpg")
            .addQueryParameter("order", enabledSites.joinToString(",") { it.id })
            .addQueryParameter("maxRatings", maxRatings.toString())
            .addQueryParameter("theme", preferences.getTheme().id)
            .addQueryParameter("ratingBarPos", chipPosition.paramValue)
            .addQueryParameter("aspect", String.format(Locale.US, "%.3f", safeAspect))
            .addQueryParameter("width", safeWidth.toString())
            .addQueryParameter("fallback", "true")

        fontScale(widthDp)?.let { builder.addQueryParameter("fontScale", it) }

        coverVersion?.takeIf { it.isNotBlank() }?.let {
            builder.addQueryParameter("v", it)
        }

        if (preferences.getCoverPicture() == CoverPicture.SOURCE &&
            sourceCoverUrl != null &&
            isSourceCoverEligible(sourceCoverUrl, source)
        ) {
            builder.addQueryParameter("img", sourceCoverUrl)
        }

        return builder.build().toString()
    }

    /**
     * Larger text for small covers, null where it is large enough. The server takes steps of 0.1 up to 1.5 and refuses
     * anything else. It makes chips that don't fit smaller by itself.
     */
    internal fun fontScale(widthDp: Float): String? {
        if (!widthDp.isFinite() || widthDp <= 0f) return null
        val scale = (READABLE_TEXT_DP / (TEXT_SHARE_OF_WIDTH * widthDp)).coerceIn(1f, MAX_FONT_SCALE)
        return String.format(Locale.US, "%.1f", scale).takeIf { it != "1.0" }
    }

    /**
     * S6: The source's own cover address may be sent only when it is an ordinary public http(s)
     * address without login/key, and not from a source that needs headers of its own, cookies,
     * login, or Byparr. Refuses when in doubt, also when the source, which is an extension's code, fails to answer.
     */
    fun isSourceCoverEligible(coverUrl: String, source: Source?): Boolean {
        return try {
            isOrdinaryCover(coverUrl, source)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            false
        }
    }

    private fun isOrdinaryCover(coverUrl: String, source: Source?): Boolean {
        if (source == null || source !is HttpSource) return false
        if (source is LoginSource) return false

        val parsed = coverUrl.toHttpUrlOrNull() ?: return false
        if (parsed.scheme != "http" && parsed.scheme != "https") return false
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return false
        if (hasSensitiveQueryParam(parsed)) return false
        if (isPrivateOrLocalHost(parsed.host)) return false

        // Refuse if the source sets custom headers (e.g. Referer, Authorization, Cookie, X-Api-Key)
        val headerNames = source.headers.names()
        if (headerNames.any { it.lowercase(Locale.US) !in ALLOWED_SOURCE_HEADERS }) {
            return false
        }

        // Refuse if the source has cookies for this cover URL or its base URL
        val client = source.client
        if (client.cookieJar.loadForRequest(parsed).isNotEmpty()) return false
        val baseHttp = source.baseUrl.toHttpUrlOrNull()
        if (baseHttp != null && client.cookieJar.loadForRequest(baseHttp).isNotEmpty()) return false

        // Refuse if Byparr is active for the cover host or the source's base host
        val byparrInterceptors = client.interceptors.filterIsInstance<ByparrInterceptor>()
        if (byparrInterceptors.any { it.usesByparr(parsed.host) || (baseHttp != null && it.usesByparr(baseHttp.host)) }) {
            return false
        }

        return true
    }

    private fun hasSensitiveQueryParam(url: HttpUrl): Boolean {
        for (name in url.queryParameterNames) {
            if (name.lowercase(Locale.US) in SENSITIVE_QUERY_KEYS) return true
        }
        return false
    }

    internal fun isPrivateOrLocalHost(rawHost: String): Boolean {
        val host = rawHost.trim().lowercase(Locale.US).trim('[', ']').trimEnd('.')
        if (host.isEmpty() || host == "localhost") return true
        if (PRIVATE_HOST_SUFFIXES.any { host.endsWith(it) }) return true

        val isIpLiteral = host.all { it.isDigit() || it == '.' } || host.contains(':')
        if (!isIpLiteral) {
            // Single-label hostname (e.g. "nas", "server") is local/intranet
            return '.' !in host
        }

        val addr = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return true
        if (addr.isAnyLocalAddress ||
            addr.isLoopbackAddress ||
            addr.isLinkLocalAddress ||
            addr.isSiteLocalAddress ||
            addr.isMulticastAddress
        ) {
            return true
        }
        if (addr is Inet4Address) {
            val b = addr.address
            val b0 = b[0].toInt() and 0xFF
            val b1 = b[1].toInt() and 0xFF
            // CGNAT 100.64.0.0/10, benchmark 198.18.0.0/15, 0.0.0.0/8
            if (b0 == 0 || (b0 == 100 && b1 in 64..127) || (b0 == 198 && (b1 == 18 || b1 == 19))) {
                return true
            }
        }
        if (addr is Inet6Address) {
            val b0 = addr.address[0].toInt() and 0xFF
            // Unique local fc00::/7
            if ((b0 and 0xFE) == 0xFC) return true
        }
        return false
    }
}
