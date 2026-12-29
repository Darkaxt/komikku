package eu.kanade.tachiyomi.data.comments

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.Locale

/**
 * Resilient JSON decoder for K7 comments responses.
 * Unknown fields and enum values are ignored, broken comments are dropped while keeping the rest,
 * sizes are bounded, and links are restricted to http and https.
 */
internal object CommentsDecoder {
    private const val MAX_ITEMS = 200
    private const val MAX_BLOCKS = 200
    private const val MAX_SPANS = 200
    private const val MAX_DEPTH = 4
    private const val MAX_TEXT_LENGTH = 50_000
    private const val MAX_AUTHOR_LENGTH = 200
    private const val MAX_URL_LENGTH = 2_000

    fun decodeSites(root: JsonElement): List<CommentSiteInfo> {
        val arr = root as? JsonArray ?: throw CommentsException("Unexpected sites response")
        return arr.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val site = obj.str("site")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val name = obj.str("name")?.takeIf { it.isNotBlank() } ?: site
            val scopes = obj.strList("scopes")
            val official = obj.bool("official") ?: false
            val orders = obj.strList("orders")
            val defaultOn = obj.bool("default_on") ?: true
            CommentSiteInfo(
                site = site,
                name = name,
                scopes = scopes,
                official = official,
                orders = orders,
                defaultOn = defaultOn,
            )
        }
    }

    fun decodeLanguages(root: JsonElement): TranslationLanguages {
        val obj = root as? JsonObject ?: throw CommentsException("Unexpected languages response")
        return TranslationLanguages(
            from = obj.strList("from"),
            to = obj.strList("to"),
        )
    }

    fun decodeComments(root: JsonElement, nowMillis: Long): CommentsFetchResult {
        val obj = root as? JsonObject ?: throw CommentsException("Unexpected comments response")
        val groupsArr = obj["groups"] as? JsonArray ?: JsonArray(emptyList())
        val sitesArr = obj["sites"] as? JsonArray ?: JsonArray(emptyList())

        var minFreshUntil = Long.MAX_VALUE
        val groups = groupsArr.mapNotNull { el ->
            val g = el as? JsonObject ?: return@mapNotNull null
            val decoded = decodeGroup(g) ?: return@mapNotNull null
            g.secondsToMillis("fresh_until")?.let { fu ->
                if (fu < minFreshUntil) minFreshUntil = fu
            }
            decoded
        }
        val sites = sitesArr.mapNotNull { el ->
            val s = el as? JsonObject ?: return@mapNotNull null
            decodeSiteStatus(s)
        }
        val freshUntil = if (minFreshUntil == Long.MAX_VALUE) {
            nowMillis + DEFAULT_FRESH_MILLIS
        } else {
            minFreshUntil
        }
        return CommentsFetchResult(groups = groups, sites = sites, freshUntilMillis = freshUntil)
    }

    fun decodePage(root: JsonElement): CommentPage.Loaded {
        val obj = root as? JsonObject ?: throw CommentsException("Unexpected page response")
        val itemsArr = obj["items"] as? JsonArray ?: throw CommentsException("Missing page items")
        val items = decodeCommentList(itemsArr)
        val next = obj.str("next")?.takeIf { it.isNotBlank() }
        return CommentPage.Loaded(items = items, next = next)
    }

    fun decodeEpisodes(root: JsonElement): EpisodeWindow {
        val obj = root as? JsonObject ?: throw CommentsException("Unexpected episodes response")
        val episodesArr = obj["episodes"] as? JsonArray ?: JsonArray(emptyList())
        val episodes = episodesArr.mapNotNull { el ->
            val e = el as? JsonObject ?: return@mapNotNull null
            val id = e.str("id")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val name = e.str("name")?.take(MAX_AUTHOR_LENGTH) ?: ""
            Episode(
                id = id,
                number = e.dbl("number"),
                name = name,
                releasedAt = e.secondsToMillis("date"),
                release = e.str("release")?.take(MAX_AUTHOR_LENGTH) ?: "",
            )
        }
        val releasesArr = obj["releases"] as? JsonArray ?: JsonArray(emptyList())
        val releases = releasesArr.mapNotNull { el ->
            val r = el as? JsonObject ?: return@mapNotNull null
            val name = r.str("release")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val count = r.int("count") ?: 0
            Release(name = name, count = count)
        }
        return EpisodeWindow(
            episodes = episodes,
            start = obj.int("start") ?: 0,
            total = obj.int("total") ?: episodes.size,
            releases = releases,
        )
    }

    fun decodeTranslate(root: JsonElement): List<TranslateResultItem> {
        val obj = root as? JsonObject ?: throw CommentsException("Unexpected translate response")
        val itemsArr = obj["items"] as? JsonArray ?: throw CommentsException("Missing translate items")
        return itemsArr.mapNotNull { el ->
            val item = el as? JsonObject ?: return@mapNotNull null
            val id = item.str("id")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val state = when (item.str("state")?.lowercase(Locale.ROOT)) {
                "ok" -> TranslateResultState.OK
                "same" -> TranslateResultState.SAME
                "unsure" -> TranslateResultState.UNSURE
                "unsupported" -> TranslateResultState.UNSUPPORTED
                "pending" -> TranslateResultState.PENDING
                "failed" -> TranslateResultState.FAILED
                "gone" -> TranslateResultState.GONE
                else -> return@mapNotNull null
            }
            val text = (item["text"] as? JsonArray)?.let { decodeBlocks(it) }
            val passages = (item["passages"] as? JsonArray)?.mapNotNull { p ->
                val po = p as? JsonObject ?: return@mapNotNull null
                val n = po.int("n") ?: return@mapNotNull null
                val pText = (po["text"] as? JsonArray)?.let { decodeBlocks(it) } ?: return@mapNotNull null
                TranslatedPassage(number = n, text = pText)
            } ?: emptyList()
            TranslateResultItem(
                id = id,
                state = state,
                from = item.str("from")?.takeIf { it.isNotBlank() },
                text = text,
                passages = passages,
                retryAfter = item.int("retry_after"),
            )
        }
    }

    private fun decodeGroup(obj: JsonObject): CommentGroup? {
        val ref = obj.str("ref")?.takeIf { it.isNotBlank() } ?: return null
        val site = obj.str("site")?.takeIf { it.isNotBlank() } ?: return null
        val name = obj.str("name")?.takeIf { it.isNotBlank() } ?: site
        val scope = obj.str("scope") ?: "title"
        val label = obj.str("label") ?: ""
        val url = sanitizeHttpUrl(obj.str("url")) ?: ""
        val orders = obj.strList("orders").mapNotNull { id ->
            CommentOrder.entries.firstOrNull { it.id == id }
        }.ifEmpty { listOf(CommentOrder.BEST) }
        val order = obj.str("order")?.let { id ->
            CommentOrder.entries.firstOrNull { it.id == id }
        } ?: orders.first()
        val items = (obj["items"] as? JsonArray)?.let { decodeCommentList(it) } ?: emptyList()
        if (items.isEmpty()) return null
        return CommentGroup(
            ref = ref,
            site = site,
            name = name,
            ofChapter = scope == "chapter",
            label = label,
            count = obj.int("count"),
            url = url,
            orders = orders,
            order = order,
            items = items,
            next = obj.str("next")?.takeIf { it.isNotBlank() },
            stale = obj.bool("stale") ?: false,
        )
    }

    private fun decodeSiteStatus(obj: JsonObject): SiteStatus? {
        val site = obj.str("site")?.takeIf { it.isNotBlank() } ?: return null
        val result = when (obj.str("state")?.lowercase(Locale.ROOT)) {
            "ok" -> CommentSiteState.Result.OK
            "empty" -> CommentSiteState.Result.EMPTY
            "no_chapter" -> CommentSiteState.Result.NO_CHAPTER
            "failed" -> CommentSiteState.Result.FAILED
            "pending" -> CommentSiteState.Result.PENDING
            else -> return null
        }
        val pickObj = obj["pick"] as? JsonObject
        val pick = if (pickObj != null) {
            val series = pickObj.str("series")?.takeIf { it.isNotBlank() }
            val edition = pickObj.str("edition") ?: ""
            if (series != null) PickFrom(site = site, series = series, edition = edition) else null
        } else {
            null
        }
        return SiteStatus(
            site = site,
            result = result,
            retryAfter = obj.int("retry_after"),
            pick = pick,
        )
    }

    private fun decodeCommentList(arr: JsonArray): List<Comment> {
        val out = ArrayList<Comment>(minOf(arr.size, MAX_ITEMS))
        for (el in arr) {
            if (out.size >= MAX_ITEMS) break
            val obj = el as? JsonObject ?: continue
            decodeComment(obj)?.let { out.add(it) }
        }
        return out
    }

    private fun decodeComment(obj: JsonObject): Comment? {
        val id = obj.str("id")?.takeIf { it.isNotBlank() } ?: return null
        val rev = obj.str("rev")?.takeIf { it.isNotBlank() } ?: return null
        val author = obj.str("author")?.take(MAX_AUTHOR_LENGTH) ?: return null
        val textArr = obj["text"] as? JsonArray ?: return null
        val blocks = decodeBlocks(textArr)
        if (blocks.isEmpty()) return null
        val url = sanitizeHttpUrl(obj.str("url")) ?: ""
        val recommendation = when (obj.str("recommendation")?.lowercase(Locale.ROOT)) {
            "yes", "recommended" -> Comment.Recommendation.YES
            "mixed", "mixed_feelings" -> Comment.Recommendation.MIXED
            "no", "not_recommended" -> Comment.Recommendation.NO
            else -> null
        }
        val rawScore = obj.dbl("score")?.toFloat()
        val score = rawScore?.takeIf { it in 0f..100f }
        return Comment(
            id = id,
            rev = rev,
            author = author,
            text = blocks,
            url = url,
            createdAt = obj.secondsToMillis("created"),
            language = obj.str("language")?.takeIf { it.isNotBlank() },
            likes = obj.int("likes"),
            score = score,
            recommendation = recommendation,
            spoiler = obj.bool("spoiler") ?: false,
            replies = (obj.int("replies") ?: 0).coerceAtLeast(0),
        )
    }

    private fun decodeBlocks(arr: JsonArray): List<CommentBlock> {
        val out = ArrayList<CommentBlock>(minOf(arr.size, MAX_BLOCKS))
        for (el in arr) {
            if (out.size >= MAX_BLOCKS) break
            val obj = el as? JsonObject ?: continue
            val kind = obj.str("kind")?.lowercase(Locale.ROOT) ?: "text"
            val spansArr = obj["spans"] as? JsonArray ?: continue
            val spans = decodeSpans(spansArr, depth = 0)
            if (spans.isNotEmpty()) {
                out.add(CommentBlock(quote = kind == "quote", spans = spans))
            }
        }
        return out
    }

    private fun decodeSpans(arr: JsonArray, depth: Int): List<CommentSpan> {
        if (depth > MAX_DEPTH) return emptyList()
        val out = ArrayList<CommentSpan>(minOf(arr.size, MAX_SPANS))
        for (el in arr) {
            if (out.size >= MAX_SPANS) break
            val obj = el as? JsonObject ?: continue
            when {
                obj.bool("image") == true -> out.add(CommentSpan.Picture)
                obj.int("hidden") != null -> {
                    val number = obj.int("hidden")!!
                    val inner = (obj["spans"] as? JsonArray)?.let { decodeSpans(it, depth + 1) } ?: emptyList()
                    out.add(CommentSpan.Hidden(number = number, spans = inner))
                }
                obj.str("text") != null -> {
                    val text = obj.str("text")!!.take(MAX_TEXT_LENGTH)
                    out.add(
                        CommentSpan.Text(
                            text = text,
                            bold = obj.bool("bold") ?: false,
                            italic = obj.bool("italic") ?: false,
                            link = sanitizeHttpUrl(obj.str("link")),
                        ),
                    )
                }
            }
        }
        return out
    }

    internal fun sanitizeHttpUrl(raw: String?): String? {
        val trimmed = raw?.trim()?.take(MAX_URL_LENGTH) ?: return null
        if (trimmed.isEmpty()) return null
        val url = trimmed.toHttpUrlOrNull() ?: return null
        return if (url.scheme == "http" || url.scheme == "https") trimmed else null
    }

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull
    private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
    private fun JsonObject.dbl(key: String): Double? = (this[key] as? JsonPrimitive)?.doubleOrNull
    private fun JsonObject.secondsToMillis(key: String): Long? {
        val p = this[key] as? JsonPrimitive ?: return null
        val d = p.doubleOrNull ?: return p.longOrNull?.times(1000L)
        return (d * 1000.0).toLong()
    }
    private fun JsonObject.strList(key: String): List<String> =
        (this[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } ?: emptyList()

    private const val DEFAULT_FRESH_MILLIS = 60L * 60L * 1000L
}
