package eu.kanade.presentation.comments

import androidx.compose.runtime.Immutable
import eu.kanade.tachiyomi.data.comments.CommentsRepository
import eu.kanade.tachiyomi.data.comments.Episode
import eu.kanade.tachiyomi.data.comments.EpisodeWindow
import eu.kanade.tachiyomi.data.comments.PickFrom
import eu.kanade.tachiyomi.data.comments.Release
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

/** Which part of a site's list is asked for. */
internal enum class EpisodePart { FIRST, EARLIER, LATER }

@Immutable
internal data class EpisodePickerState(
    val from: PickFrom,
    val siteName: String,
    /** The number of the chapter that is read, if it has one. */
    val near: Double?,
    val releases: List<Release> = emptyList(),
    val release: String? = null,
    val episodes: List<Episode> = emptyList(),
    /** Position of the first of [episodes] in the site's list of [total]. */
    val start: Int = 0,
    val total: Int = 0,
    val loading: EpisodePart? = null,
    val failed: EpisodePart? = null,
) {
    val choosesRelease: Boolean get() = releases.isNotEmpty() && release == null
    val hasEarlier: Boolean get() = start > 0
    val hasLater: Boolean get() = start + episodes.size < total

    /** Index in [episodes] of the one with the nearest number. */
    val nearest: Int
        get() = if (near == null) {
            0
        } else {
            episodes.withIndex()
                .filter { it.value.number != null }
                .minByOrNull { abs(it.value.number!! - near) }?.index ?: 0
        }
}

/** The list behind "Choose the episode". Used on the main thread only. */
internal class EpisodePicker(
    private val scope: CoroutineScope,
    private val repository: CommentsRepository,
    private val ioDispatcher: CoroutineDispatcher,
) {
    private val mutableState = MutableStateFlow<EpisodePickerState?>(null)
    val state: StateFlow<EpisodePickerState?> = mutableState.asStateFlow()

    private var question: Job? = null

    fun open(from: PickFrom, siteName: String, near: Double?) {
        mutableState.value = EpisodePickerState(from, siteName, near)
        load(EpisodePart.FIRST)
    }

    fun close() {
        question?.cancel()
        mutableState.value = null
    }

    fun chooseRelease(release: Release) {
        val now = state.value ?: return
        mutableState.value = now.copy(release = release.name, episodes = emptyList(), start = 0, total = 0)
        load(EpisodePart.FIRST)
    }

    /** False when there is no choice of releases to go back to. */
    fun backToReleases(): Boolean {
        val now = state.value ?: return false
        if (now.releases.isEmpty() || now.release == null) return false
        question?.cancel()
        mutableState.value = now.copy(release = null, episodes = emptyList(), loading = null, failed = null)
        return true
    }

    /** While scrolling, one part at a time; after a failure only when the user wants it. */
    fun loadMore(part: EpisodePart, again: Boolean = false) {
        val now = state.value ?: return
        if (now.loading != null || (now.failed != null && !again)) return
        if (part == EpisodePart.EARLIER && !now.hasEarlier) return
        if (part == EpisodePart.LATER && !now.hasLater) return
        load(part)
    }

    private fun load(part: EpisodePart) {
        val asked = state.value?.copy(loading = part, failed = null) ?: return
        mutableState.value = asked
        question?.cancel()
        question = scope.launch {
            val window = try {
                withContext(ioDispatcher) { ask(asked, part) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            mutableState.value = if (window == null) {
                asked.copy(loading = null, failed = part)
            } else {
                asked.with(window, part)
            }
        }
    }

    private suspend fun ask(now: EpisodePickerState, part: EpisodePart): EpisodeWindow? = when (part) {
        EpisodePart.FIRST -> repository.episodes(
            from = now.from,
            near = now.near,
            start = if (now.near == null) 0 else null,
            release = now.release,
        )
        EpisodePart.EARLIER ->
            repository.episodes(now.from, start = maxOf(0, now.start - PART_SIZE), release = now.release)
        EpisodePart.LATER ->
            repository.episodes(now.from, start = now.start + now.episodes.size, release = now.release)
    }

    private fun EpisodePickerState.with(window: EpisodeWindow, part: EpisodePart): EpisodePickerState {
        val answered = copy(loading = null)
        return when (part) {
            EpisodePart.FIRST -> answered.copy(
                releases = releases.ifEmpty { window.releases },
                episodes = window.episodes,
                start = window.start,
                total = window.total,
            )
            EpisodePart.EARLIER -> {
                val earlier = window.episodes.take((start - window.start).coerceAtLeast(0))
                // A gap to what is shown would give the episodes wrong positions
                if (earlier.isEmpty() || window.start + earlier.size != start) {
                    answered.copy(failed = part)
                } else {
                    answered.copy(episodes = earlier + episodes, start = window.start)
                }
            }
            EpisodePart.LATER ->
                if (window.episodes.isEmpty() || window.start != start + episodes.size) {
                    answered.copy(failed = part)
                } else {
                    answered.copy(episodes = episodes + window.episodes, total = window.total)
                }
        }
    }

    private companion object {
        const val PART_SIZE = 50
    }
}
