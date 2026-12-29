package eu.kanade.tachiyomi.data.scores

import io.kotest.matchers.collections.shouldContainExactly
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ScoresFlightCoordinatorTest {

    @Test
    fun `a batch cancelled after its answer leaves the pending titles to the next one`() = runTest {
        val first = ScoreQuery(ScoreKey(1L, "/first"), "First")
        val second = ScoreQuery(ScoreKey(1L, "/second"), "Second")
        val queries = listOf(first, second).associateBy { it.key.serialize() }
        var requests = 0L
        val coordinator = ScoresFlightCoordinator(
            scope = backgroundScope,
            batchWindowMillis = 20L,
            isActive = { true },
            isBackingOff = { false },
            ensureBackoffWakeTimer = {},
            currentGeneration = { 0L },
            currentAutoGeneration = { 0L },
            nextRequestSeq = { ++requests },
            hasActiveSlot = { true },
            bestSlotQuery = queries::get,
            onUnexpectedError = { _, _, error -> throw error },
            clock = { testScheduler.currentTime },
        )

        val answered = mutableListOf<String>()
        fun ask(query: ScoreQuery) {
            coordinator.enqueue(query.key.serialize(), query) { batch, _, _, _, _ ->
                delay(1L)
                answered += batch.map { (_, asked) -> asked.title }
                if (query == first) {
                    // Scores are switched off and on between the answer and the next look at what is pending
                    coordinator.clearPending()
                    ask(second)
                }
            }
        }
        ask(first)
        advanceUntilIdle()
        testScheduler.advanceTimeBy(1_000L)
        testScheduler.runCurrent()

        answered shouldContainExactly listOf("First", "Second")
    }
}
