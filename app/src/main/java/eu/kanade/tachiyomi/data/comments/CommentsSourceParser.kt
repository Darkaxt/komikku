package eu.kanade.tachiyomi.data.comments

import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.online.HttpSource
import exh.source.DelegatedHttpSource
import exh.source.EnhancedHttpSource
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import tachiyomi.domain.source.service.SourceManager
import java.util.Locale

/**
 * Extracts validated [CommentSource] ids from stored manga and chapter URLs (relative or full)
 * for WEBTOON, Tapas, and MangaDex.
 *
 * Relative addresses only count when [sourceBaseUrl] belongs to that site's host, so unrelated
 * sources using paths like `/series/...` are never mistaken for Tapas or WEBTOON.
 */
object CommentsSourceParser {
    private val WEBTOON_HOSTS = setOf("www.webtoons.com", "m.webtoons.com")
    private val WEBTOON_LANGUAGES = setOf("en", "zh-hant", "th", "id", "es", "fr", "de")
    private val WEBTOON_NUMBER = Regex("""[1-9][0-9]{0,8}""")

    private val TAPAS_HOSTS = setOf("tapas.io", "www.tapas.io", "m.tapas.io")
    private val TAPAS_NAME = Regex("""[A-Za-z0-9][A-Za-z0-9_-]{0,149}""")
    private val TAPAS_NUMBER = Regex("""[1-9][0-9]{0,9}""")

    private val MANGADEX_HOSTS = setOf("mangadex.org", "www.mangadex.org", "api.mangadex.org")
    private val UUID_REGEX = Regex("""[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}""")

    fun sourceBaseUrl(sourceManager: SourceManager, sourceId: Long): String? {
        val source = sourceManager.get(sourceId) ?: return null
        return extractBaseUrl(source)
    }

    internal fun extractBaseUrl(source: Source): String? = when (source) {
        is EnhancedHttpSource -> runCatching { source.baseUrl }.getOrNull() ?: extractBaseUrl(source.originalSource)
        is DelegatedHttpSource -> extractBaseUrl(source.delegate)
        is HttpSource -> runCatching { source.baseUrl }.getOrNull()
        else -> null
    }

    fun parse(
        mangaUrl: String,
        chapterUrl: String? = null,
        sourceBaseUrl: String? = null,
    ): CommentSource? {
        val trimmedManga = mangaUrl.trim()
        if (trimmedManga.isEmpty()) return null
        val sourceHost = sourceBaseUrl?.trim()?.toHttpUrlOrNull()?.host?.lowercase(Locale.ROOT)

        parseWebtoon(trimmedManga, chapterUrl?.trim(), sourceHost)?.let { return it }
        parseTapas(trimmedManga, chapterUrl?.trim(), sourceHost)?.let { return it }
        parseMangaDex(trimmedManga, chapterUrl?.trim(), sourceHost)?.let { return it }
        return null
    }

    private fun parseWebtoon(mangaUrl: String, chapterUrl: String?, sourceHost: String?): CommentSource? {
        val parsed = parseUrlParts(mangaUrl, WEBTOON_HOSTS, sourceHost) ?: return null
        val segments = parsed.pathSegments
        if (segments.size < 3) return null
        val last = segments.last().lowercase(Locale.ROOT)
        if (last != "list" && last != "viewer") return null

        val lang = segments[0].lowercase(Locale.ROOT)
        if (lang !in WEBTOON_LANGUAGES) return null
        val section = segments[1].lowercase(Locale.ROOT)
        val edition = if (section == "canvas" || section == "challenge") "$lang-canvas" else lang

        val titleNo = parsed.queryParams["title_no"] ?: return null
        if (!WEBTOON_NUMBER.matches(titleNo)) return null

        val episodeNo = if (chapterUrl != null) {
            extractWebtoonEpisode(chapterUrl, titleNo, sourceHost)
        } else {
            null
        }
        return CommentSource(
            site = "webtoon",
            series = titleNo,
            edition = edition,
            chapter = episodeNo,
        )
    }

    private fun extractWebtoonEpisode(chapterUrl: String, expectedTitleNo: String, sourceHost: String?): String? {
        val parsed = parseUrlParts(chapterUrl, WEBTOON_HOSTS, sourceHost, allowRelativeIfHostVerified = true)
            ?: return null
        val titleNo = parsed.queryParams["title_no"]
        if (titleNo != null && titleNo != expectedTitleNo) return null
        val ep = parsed.queryParams["episode_no"] ?: return null
        return ep.takeIf { WEBTOON_NUMBER.matches(it) }
    }

    private fun parseTapas(mangaUrl: String, chapterUrl: String?, sourceHost: String?): CommentSource? {
        val parsed = parseUrlParts(mangaUrl, TAPAS_HOSTS, sourceHost) ?: return null
        val segments = parsed.pathSegments
        if (segments.size !in 2..3) return null
        if (!segments[0].equals("series", ignoreCase = true)) return null
        if (
            segments.size == 3 &&
            !segments[2].equals("info", ignoreCase = true) &&
            !segments[2].equals("episodes", ignoreCase = true)
        ) {
            return null
        }
        val series = segments[1]
        if (!TAPAS_NAME.matches(series)) return null

        val episodeId = if (chapterUrl != null) {
            extractTapasEpisode(chapterUrl, sourceHost)
        } else {
            null
        }
        return CommentSource(
            site = "tapas",
            series = series,
            edition = "",
            chapter = episodeId,
        )
    }

    private fun extractTapasEpisode(chapterUrl: String, sourceHost: String?): String? {
        val parsed = parseUrlParts(chapterUrl, TAPAS_HOSTS, sourceHost, allowRelativeIfHostVerified = true)
            ?: return null
        val segments = parsed.pathSegments
        val epIndex = segments.indexOfFirst { it.equals("episode", ignoreCase = true) }
        if (epIndex < 0 || epIndex + 1 >= segments.size) return null
        val id = segments[epIndex + 1]
        return id.takeIf { TAPAS_NUMBER.matches(it) }
    }

    private fun parseMangaDex(mangaUrl: String, chapterUrl: String?, sourceHost: String?): CommentSource? {
        val parsed = parseUrlParts(mangaUrl, MANGADEX_HOSTS, sourceHost) ?: return null
        val segments = parsed.pathSegments
        if (segments.size < 2) return null
        val kind = segments[0].lowercase(Locale.ROOT)
        if (kind != "manga" && kind != "title") return null
        val uuid = segments[1]
        if (!UUID_REGEX.matches(uuid)) return null

        val chapterUuid = if (chapterUrl != null) {
            extractMangaDexChapter(chapterUrl, sourceHost)
        } else {
            null
        }
        return CommentSource(
            site = "mangadex",
            series = uuid.lowercase(Locale.ROOT),
            edition = "",
            chapter = chapterUuid,
        )
    }

    private fun extractMangaDexChapter(chapterUrl: String, sourceHost: String?): String? {
        val parsed = parseUrlParts(chapterUrl, MANGADEX_HOSTS, sourceHost, allowRelativeIfHostVerified = true)
            ?: return null
        val segments = parsed.pathSegments
        if (segments.size < 2 || !segments[0].equals("chapter", ignoreCase = true)) return null
        val uuid = segments[1]
        return uuid.takeIf { UUID_REGEX.matches(it) }?.lowercase(Locale.ROOT)
    }

    private data class UrlParts(
        val pathSegments: List<String>,
        val queryParams: Map<String, String>,
    )

    private fun parseUrlParts(
        raw: String,
        allowedHosts: Set<String>,
        sourceHost: String?,
        allowRelativeIfHostVerified: Boolean = false,
    ): UrlParts? {
        val isAbsolute = raw.startsWith("http://", ignoreCase = true) ||
            raw.startsWith("https://", ignoreCase = true)
        val httpUrl = if (isAbsolute) {
            val u = raw.toHttpUrlOrNull() ?: return null
            if (u.host.lowercase(Locale.ROOT) !in allowedHosts) return null
            u
        } else {
            if (raw.contains("://") || raw.startsWith("//")) return null
            if (!allowRelativeIfHostVerified && (sourceHost == null || sourceHost !in allowedHosts)) {
                return null
            }
            val path = if (raw.startsWith("/")) raw else "/$raw"
            "https://placeholder.invalid$path".toHttpUrlOrNull() ?: return null
        }
        val segments = httpUrl.pathSegments.filter { it.isNotEmpty() }
        val params = LinkedHashMap<String, String>()
        for (i in 0 until httpUrl.querySize) {
            val name = httpUrl.queryParameterName(i)
            val value = httpUrl.queryParameterValue(i) ?: continue
            if (name !in params) params[name] = value
        }
        return UrlParts(segments, params)
    }
}
