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
import eu.kanade.tachiyomi.data.scores.RatedCoverModel
import eu.kanade.tachiyomi.data.scores.ScoreEntry
import eu.kanade.tachiyomi.data.scores.ScoreOverride
import eu.kanade.tachiyomi.data.scores.ScoreRating
import eu.kanade.tachiyomi.data.scores.ScoreSite
import eu.kanade.tachiyomi.data.scores.ScoreStatus
import eu.kanade.tachiyomi.data.scores.ScoresPreferences
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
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
    private var gate = CompletableDeferred<Unit>()
    private val answers = mutableMapOf<String, MutableStateFlow<ScoreEntry?>>()

    init {
        val file = context.getSharedPreferences("scores", Context.MODE_PRIVATE)
        file.edit(commit = true) { clear() }
        preferences = ScoresPreferences(AndroidPreferenceStore(context, file))
        preferences.serverAddress.set("https://scores.example.org")
        preferences.apiKey.set("key")
        SingletonImageLoader.setUnsafe(imageLoader())
    }

    val covers by lazy {
        ScoreCovers(
            preferences = preferences,
            observeScores = {
                askedTitles += it.url
                answer(it.url)
            },
            getOverride = { overrides[it.url] },
            getSource = { null },
            hasCustomCover = { it.id in customCovers },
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

    val canvas = Canvas(bitmap)
    val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = maxOf(11f, width * 0.064f)
        typeface = Typeface.DEFAULT_BOLD
    }
    val chip = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(204, 15, 17, 22) }
    val logo = text.textSize * 1.15f
    val inner = text.textSize * 0.28f
    val padX = width * 0.022f
    val chipHeight = logo + width * 0.03f
    val gap = width * 0.018f
    val margin = width * 0.028f
    val widths = chips.map { padX * 2 + logo + inner + text.measureText(it.formatPercent()) }

    val column = url.queryParameter("ratingBarPos") == "left-center"
    var x = if (column) margin else (width - widths.sum() - gap * (chips.size - 1)) / 2
    var y = if (column) {
        (height - chipHeight * chips.size - gap * (chips.size - 1)) / 2
    } else {
        height - margin - chipHeight
    }
    chips.forEachIndexed { index, rating ->
        canvas.drawRoundRect(RectF(x, y, x + widths[index], y + chipHeight), chipHeight * 0.3f, chipHeight * 0.3f, chip)
        val top = y + (chipHeight - logo) / 2
        ContextCompat.getDrawable(context, logoOf(ScoreSite.fromId(rating.source)!!))!!.apply {
            setBounds((x + padX).toInt(), top.toInt(), (x + padX + logo).toInt(), (top + logo).toInt())
            draw(canvas)
        }
        val baseline = y + chipHeight / 2 - (text.ascent() + text.descent()) / 2
        canvas.drawText(rating.formatPercent(), x + padX + logo + inner, baseline, text)
        if (column) y += chipHeight + gap else x += widths[index] + gap
    }
    return bitmap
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
