package eu.kanade.tachiyomi.data.comments

import eu.kanade.tachiyomi.data.scores.MatchRequestItem
import eu.kanade.tachiyomi.data.scores.ScoreIds
import eu.kanade.tachiyomi.data.scores.ScoreServer
import eu.kanade.tachiyomi.data.scores.ScoreStatus
import eu.kanade.tachiyomi.data.scores.ScoresBackoff
import eu.kanade.tachiyomi.data.scores.ScoresClient
import eu.kanade.tachiyomi.data.scores.ScoresDiskCache
import eu.kanade.tachiyomi.data.scores.isBackoffFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async

/**
 * A title that the user renamed: the server may know it by either name. The [ids] belong to it, as they may lead to
 * different entries, between which only the name decides.
 */
internal data class TitleNames(val original: String, val renamed: String, val author: String?, val ids: ScoreIds?)

/**
 * Finds out which of two names the server knows, as the scores do: the original one, and only if that has no match
 * the user's. The answer to a question for comments doesn't tell, as a title that was found may have none.
 */
internal class CommentsTitleMatch(
    private val scope: CoroutineScope,
    private val client: ScoresClient,
    private val diskCache: CommentsDiskCache,
    private val backoff: ScoresBackoff,
    private val currentServer: () -> ScoreServer?,
    private val currentServerGen: () -> Long,
    private val isOnline: () -> Boolean,
    private val clock: () -> Long,
) {
    class Known(val title: String, val isFresh: Boolean)

    private val lock = Any()
    private val questions = HashMap<Pair<ScoreServer, TitleNames>, Deferred<Boolean>>()

    fun remembered(names: TitleNames): Known? =
        diskCache.getMatchedName(keyOf(names))?.let { (title, freshUntil) -> Known(title, clock() < freshUntil) }

    /** Remembers the name. One question for all who want to know; it goes on when they leave. False without answer. */
    suspend fun find(names: TitleNames, server: ScoreServer): Boolean {
        val key = server to names
        val question = synchronized(lock) {
            questions[key] ?: scope.async { ask(names, server) }.also { started ->
                questions[key] = started
                started.invokeOnCompletion {
                    synchronized(lock) { if (questions[key] === started) questions.remove(key) }
                }
            }
        }
        return question.await()
    }

    private suspend fun ask(names: TitleNames, server: ScoreServer): Boolean {
        val generation = currentServerGen()
        val startedAt = clock()
        val answers = try {
            client.match(
                listOf(
                    MatchRequestItem(ORIGINAL, names.original, names.author, names.ids),
                    MatchRequestItem(RENAMED, names.renamed, names.author, names.ids),
                ),
                server,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (isOnline() && isBackoffFailure(e)) backoff.recordFailure(generation, startedAt)
            return false
        }
        backoff.recordSuccess(generation, startedAt)
        if (currentServer() != server) return false

        fun isKnown(ref: String) = answers[ref].let { it != null && it.status != ScoreStatus.NONE }
        val title = if (!isKnown(ORIGINAL) && isKnown(RENAMED)) names.renamed else names.original
        diskCache.putMatchedName(keyOf(names), title, clock() + ScoresDiskCache.DEFAULT_TTL_MILLIS)
        return true
    }

    private fun keyOf(names: TitleNames): String {
        val ids = names.ids?.let { listOf(it.anilist, it.mal, it.mangaupdates, it.kitsu) }.orEmpty()
        return listOf(names.original, names.renamed, names.author.orEmpty(), ids.joinToString { it?.toString().orEmpty() })
            .joinToString("\n")
    }

    private companion object {
        const val ORIGINAL = "original"
        const val RENAMED = "renamed"
    }
}
