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
        val answered = mutableListOf<String>()
        lateinit var coordinator: ScoresFlightCoordinator
        fun ask(query: ScoreQuery) = coordinator.enqueue(query.key.serialize(), query)
        coordinator = ScoresFlightCoordinator(
            scope = backgroundScope,
            batchWindowMillis = 20L,
            order = ScoresWriteOrder(),
            isActive = { true },
            isBackingOff = { false },
            ensureBackoffWakeTimer = {},
            currentConnection = { ScoresConnection(0L, ScoreServer("https://a.example.org", "key")) },
            currentAutoGeneration = { 0L },
            bestSlotQuery = queries::get,
            executeBatch = { batch ->
                delay(1L)
                answered += batch.map { it.request.query.title }
                if (batch.single().request.query == first) {
                    // Scores are switched off and on between the answer and the next look at what is pending
                    coordinator.clearPending()
                    ask(second)
                }
            },
            lookupSingle = { ScoresLookup.Outcome.Stale },
            onSingleEnded = {},
            onFailure = { _, _, error -> throw error },
            clock = { testScheduler.currentTime },
        )
        ask(first)
        advanceUntilIdle()
        testScheduler.advanceTimeBy(1_000L)
        testScheduler.runCurrent()

        answered shouldContainExactly listOf("First", "Second")
    }
}
