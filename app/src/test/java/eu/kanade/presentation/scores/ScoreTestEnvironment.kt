package eu.kanade.presentation.scores

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.asImage
import coil3.decode.DataSource
import coil3.fetch.Fetcher
import coil3.fetch.ImageFetchResult
import coil3.memory.MemoryCache
import eu.kanade.domain.ui.UiPreferences
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.scores.RatedCoverFreshness
import eu.kanade.tachiyomi.data.scores.RatedCoverInterceptor
import eu.kanade.tachiyomi.data.scores.RatedCoverModel
import eu.kanade.tachiyomi.data.scores.ScoreEntry
import eu.kanade.tachiyomi.data.scores.ScoreOverride
import eu.kanade.tachiyomi.data.scores.ScoreRating
import eu.kanade.tachiyomi.data.scores.ScoreSite
import eu.kanade.tachiyomi.data.scores.ScoreStatus
import eu.kanade.tachiyomi.data.scores.ScoresPreferences
import eu.kanade.tachiyomi.source.Source
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.rules.ExternalResource
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import tachiyomi.core.common.preference.AndroidPreferenceStore
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.domain.manga.interactor.GetCustomMangaInfo
import tachiyomi.domain.manga.model.CustomMangaInfo
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaCover
import tachiyomi.domain.manga.repository.CustomMangaRepository
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.addSingleton
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Lets the compose rule start its activity, which is in no manifest, and gives models what they read from Injekt. */
internal class ScoreTestSetup : ExternalResource() {
    override fun before() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app.packageManager)
            .addActivityIfNotPresent(ComponentName(app.packageName, ComponentActivity::class.java.name))
        val store = AndroidPreferenceStore(app, app.getSharedPreferences("app", Context.MODE_PRIVATE))
        Injekt.addSingleton<Application>(app)
        Injekt.addSingleton<PreferenceStore>(store)
        Injekt.addSingleton(UiPreferences(store))
        Injekt.addSingleton(
            GetCustomMangaInfo(
                object : CustomMangaRepository {
                    override fun get(mangaId: Long): CustomMangaInfo? = null
                    override fun set(mangaInfo: CustomMangaInfo) = Unit
                },
            ),
        )
    }
}

internal enum class RatedAnswer { LOADS, WAITS, FAILS }

/** A server and an image loader that answer from memory and remember what they were asked. */
internal class ScoreTestEnvironment(private val context: Context = RuntimeEnvironment.getApplication()) {
    val preferences: ScoresPreferences
    val overrides = mutableMapOf<String, ScoreOverride>()
    val customCovers = mutableSetOf<Long>()
    val askedTitles = mutableListOf<String>()
    val askedCovers = mutableListOf<HttpUrl>()
    var ratedAnswer = RatedAnswer.LOADS
    var getSource: (Long) -> Source? = { null }
    var observeFailure: Throwable? = null
    val serverRevision = MutableStateFlow(0L)

    /** The time, and until when the server says that its covers are good. */
    var now = 0L
    var expiresAt = Long.MAX_VALUE
    private val freshness = RatedCoverFreshness { now }
    private var gate = CompletableDeferred<Unit>()
    private val answers = mutableMapOf<String, MutableStateFlow<ScoreEntry?>>()

    init {
        val file = context.getSharedPreferences("scores", Context.MODE_PRIVATE)
        file.edit(commit = true) { clear() }
        preferences = ScoresPreferences(AndroidPreferenceStore(context, file))
        preferences.setServer("https://scores.example.org", "key")
        SingletonImageLoader.setUnsafe(imageLoader())
    }

    val covers by lazy {
        ScoreCovers(
            preferences = preferences,
            observeScores = {
                askedTitles += it.url
                observeFailure?.let { failure -> flow<ScoreEntry?> { throw failure } } ?: answer(it.url)
            },
            getOverride = { overrides[it.url] },
            getSource = { getSource(it) },
            hasCustomCover = { it.id in customCovers },
            serverRevision = { serverRevision },
            freshness = freshness,
            dispatcher = Dispatchers.Main.immediate,
        )
    }

    /** What the server says about a title, by default that it has scores on three sites. */
    fun answer(url: String) = answers.getOrPut(url) { MutableStateFlow(rated(url.filter(Char::isDigit).toLong())) }

    fun letCoversThrough() {
        ratedAnswer = RatedAnswer.LOADS
        gate.complete(Unit)
        gate = CompletableDeferred()
    }

    private fun imageLoader() = ImageLoader.Builder(context)
        .components {
            add(RatedCoverInterceptor(freshness))
            add(
                Fetcher.Factory<MangaCover> { data, _, _ ->
                    Fetcher { ImageFetchResult(sourceCover(data.url.orEmpty()).asImage(), false, DataSource.MEMORY) }
                },
            )
            add(
                Fetcher.Factory<RatedCoverModel> { data, _, _ ->
                    Fetcher {
                        val url = data.ratedUrl.toHttpUrl()
                        askedCovers += url
                        if (ratedAnswer == RatedAnswer.WAITS) gate.await()
                        check(ratedAnswer != RatedAnswer.FAILS) { "No answer" }
                        freshness.loaded(data.ratedUrl, expiresAt)
                        ImageFetchResult(ratedCover(context, url).asImage(), false, DataSource.NETWORK)
                    }
                },
            )
        }
        .memoryCache { MemoryCache.Builder().maxSizeBytes(256L * 1024 * 1024).build() }
        .coroutineContext(Dispatchers.Main.immediate)
        .build()

    companion object {
        fun rated(id: Long, version: String = "a") = ScoreEntry(
            status = ScoreStatus.MATCHED,
            id = id,
            ratings = listOf(
                // MyAnimeList has no score for every fourth title
                ScoreRating("myanimelist", 8.67, 87).takeIf { id % 4 != 0L },
                ScoreRating("anilist", 86.0, 86),
                ScoreRating("mangaupdates", 8.5, 85),
            ).filterNotNull(),
            cover = version,
        )

        fun manga(id: Long, title: String = "Title $id", wide: Boolean = false, favorite: Boolean = false) =
            Manga.create().copy(
                id = id,
                source = 1,
                url = "/title/$id",
                ogTitle = title,
                ogThumbnailUrl = "https://covers.example.org/${if (wide) "wide" else "upright"}/$id.jpg",
                favorite = favorite,
            )
    }
}

/** Dark, with a light edge that shows whether the whole picture is visible. */
private fun sourceCover(url: String): Bitmap {
    val wide = "/wide/" in url
    val bitmap = Bitmap.createBitmap(if (wide) 600 else 400, if (wide) 400 else 600, Bitmap.Config.ARGB_8888)
    bitmap.drawCover("SOURCE", background = Color.rgb(30, 30, 30), foreground = Color.rgb(210, 210, 210))
    return bitmap
}

/** Light, with the chips as the server draws them. */
private fun ratedCover(context: Context, url: HttpUrl): Bitmap {
    val width = url.queryParameter("width")!!.toInt()
    val height = (width / url.queryParameter("aspect")!!.toFloat()).roundToInt()
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    bitmap.drawCover("RATED", background = Color.rgb(225, 225, 225), foreground = Color.rgb(90, 90, 90))

    val id = url.pathSegments.last().removeSuffix(".jpg").toLong()
    val ratings = ScoreTestEnvironment.rated(id).ratings.associateBy { it.source }
    val chips = url.queryParameter("order")!!.split(",")
        .mapNotNull { ratings[it] }
        .take(url.queryParameter("maxRatings")!!.toInt())

    val column = url.queryParameter("ratingBarPos") == "left-center"
    val fontScale = url.queryParameter("fontScale")?.toFloat() ?: 1f
    val layout = layoutChips(width, height, chips.map { it.formatPercent() }, column, fontScale) ?: return bitmap

    val canvas = Canvas(bitmap)
    val chip = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(204, 15, 17, 22) }
    val text = chipText(layout.fontPx)
    layout.boxes.zip(chips).forEach { (box, rating) ->
        val radius = box.height() * 0.3f
        canvas.drawRoundRect(box, radius, radius, chip)
        val left = box.left + layout.padX
        val top = box.centerY() - layout.logo / 2f
        ContextCompat.getDrawable(context, logoOf(ScoreSite.fromId(rating.source)!!))!!.apply {
            setBounds(left.toInt(), top.toInt(), (left + layout.logo).toInt(), (top + layout.logo).toInt())
            draw(canvas)
        }
        val baseline = box.centerY() - (text.ascent() + text.descent()) / 2
        canvas.drawText(rating.formatPercent(), left + layout.logo + layout.inner, baseline, text)
    }
    return bitmap
}

private class ChipLayout(val boxes: List<RectF>, val fontPx: Int, val logo: Int, val inner: Int, val padX: Int)

private fun chipText(size: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    color = Color.WHITE
    textSize = size.toFloat()
    typeface = Typeface.DEFAULT_BOLD
}

/** The same steps as the server's `layout_chips`: chips that don't fit get smaller, then the last ones go. */
private fun layoutChips(w: Int, h: Int, texts: List<String>, column: Boolean, fontScale: Float): ChipLayout? {
    val margin = min(max(4, (w * 0.028f).roundToInt()), max(2, min(w, h) / 10))
    val availableWidth = w - 2 * margin
    val availableHeight = h - 2 * margin
    for (count in texts.size downTo 1) {
        var font = max(11, (w * 0.064f * fontScale).roundToInt())
        var padX = max(4, (w * 0.022f).roundToInt())
        var padY = max(3, (w * 0.015f).roundToInt())
        var gap = max(3, (w * 0.018f).roundToInt())
        repeat(28) {
            val logo = max(8, (font * 1.15f).roundToInt())
            val inner = max(2, (font * 0.28f).roundToInt())
            val paint = chipText(font)
            val widths = texts.take(count).map { padX * 2 + logo + inner + paint.measureText(it).roundToInt() }
            val chipHeight = logo + padY * 2
            val gaps = gap * (count - 1)
            val totalWidth = if (column) widths.max() else widths.sum() + gaps
            val totalHeight = if (column) chipHeight * count + gaps else chipHeight
            if (totalWidth <= availableWidth && totalHeight <= availableHeight) {
                var x = if (column) margin else margin + (availableWidth - totalWidth) / 2
                var y = if (column) margin + (availableHeight - totalHeight) / 2 else h - margin - chipHeight
                val boxes = widths.map { width ->
                    val boxWidth = if (column) totalWidth else width
                    val box = RectF(x.toFloat(), y.toFloat(), (x + boxWidth).toFloat(), (y + chipHeight).toFloat())
                    if (column) y += chipHeight + gap else x += width + gap
                    box
                }
                return ChipLayout(boxes, font, logo, inner, padX)
            }
            if (font > 8) font = max(8, if (font > 11) (font * 0.88f).toInt() else font - 1)
            padX = max(1, (padX * 0.85f).toInt())
            padY = max(1, (padY * 0.88f).toInt())
            gap = max(1, (gap * 0.85f).toInt())
        }
    }
    return null
}

private fun logoOf(site: ScoreSite) = when (site) {
    ScoreSite.MYANIMELIST -> R.drawable.brand_myanimelist
    ScoreSite.ANILIST -> R.drawable.brand_anilist
    else -> R.drawable.brand_mangaupdates
}

private fun Bitmap.drawCover(name: String, background: Int, foreground: Int) {
    val canvas = Canvas(this)
    canvas.drawColor(background)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = foreground
        style = Paint.Style.STROKE
        strokeWidth = width * 0.02f
    }
    val inset = width * 0.03f
    canvas.drawRect(inset, inset, width - inset, height - inset, paint)
    paint.style = Paint.Style.FILL
    paint.textAlign = Paint.Align.CENTER
    paint.textSize = width * 0.13f
    canvas.drawText(name, width / 2f, height * 0.32f, paint)
}
