package eu.kanade.tachiyomi.data.comments

import eu.kanade.tachiyomi.data.scores.ScoreIds
import kotlinx.serialization.Serializable

enum class CommentQueryMode(val id: String) {
    AUTO("auto"),
    LINKED("linked"),
    SOURCE_ONLY("source_only"),
}

enum class CommentsTranslateMode(val id: String) {
    AUTO("auto"),
    ON_TAP("on_tap"),
    NEVER("never"),
    ;

    companion object {
        fun fromId(id: String): CommentsTranslateMode =
            entries.firstOrNull { it.id == id } ?: AUTO
    }
}

@Serializable
data class CommentSource(
    val site: String,
    val series: String,
    val edition: String = "",
    val chapter: String? = null,
)

@Serializable
data class CommentSiteInfo(
    val site: String,
    val name: String,
    val scopes: List<String>,
    val official: Boolean,
    val orders: List<String>,
    val defaultOn: Boolean,
) {
    fun toDomain(enabled: Boolean): CommentSite = CommentSite(
        id = site,
        name = name,
        perTitle = "title" in scopes,
        perChapter = "chapter" in scopes,
        official = official,
        orders = orders.mapNotNull { id -> CommentOrder.entries.firstOrNull { it.id == id } }
            .ifEmpty { listOf(CommentOrder.BEST) },
        enabled = enabled,
    )
}

@Serializable
data class PickedChapterPayload(
    val site: String,
    val series: String,
    val edition: String,
    val episode: String,
    val number: Double? = null,
    val exact: Boolean,
    val unbroken: Boolean,
)

data class ChapterQueryPayload(
    val name: String,
    val number: Double? = null,
    val picked: PickedChapterPayload? = null,
)

data class CommentsRequest(
    val mode: CommentQueryMode,
    val id: Long? = null,
    val title: String,
    val author: String? = null,
    val ids: ScoreIds? = null,
    val source: CommentSource? = null,
    val scope: String,
    val chapter: ChapterQueryPayload? = null,
    val off: List<String>,
    val order: List<String>,
    val target: String,
)

data class SiteStatus(
    val site: String,
    val result: CommentSiteState.Result,
    val retryAfter: Int? = null,
    val pick: PickFrom? = null,
)

data class CommentsFetchResult(
    val groups: List<CommentGroup>,
    val sites: List<SiteStatus>,
    val freshUntilMillis: Long,
)

data class TranslateRequestItem(
    val id: String,
    val rev: String,
    val reveal: List<Int> = emptyList(),
)

enum class TranslateResultState {
    OK,
    SAME,
    UNSURE,
    UNSUPPORTED,
    PENDING,
    FAILED,
    GONE,
}

data class TranslatedPassage(
    val number: Int,
    val text: List<CommentBlock>,
)

data class TranslateResultItem(
    val id: String,
    val state: TranslateResultState,
    val from: String? = null,
    val text: List<CommentBlock>? = null,
    val passages: List<TranslatedPassage> = emptyList(),
    val retryAfter: Int? = null,
)

open class CommentsException(
    message: String,
    val httpCode: Int? = null,
    val retryAfter: Int? = null,
    val wasSent: Boolean = true,
    cause: Throwable? = null,
) : Exception(message, cause)

class CommentsNotSupportedException(message: String = "Comments not supported by server") :
    CommentsException(message = message, httpCode = 404, wasSent = true)
