package eu.kanade.tachiyomi.data.scores

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.min

/**
 * Tracks exponential backoff / rest periods for automatic score lookups and cover loads.
 *
 * A late success from a request that started before the current rest began does not cancel
 * the rest or strand observers that were skipped during it. A fresh success that clears an
 * active rest triggers [onWake] so skipped observers retry immediately.
 */
internal class ScoresBackoff(
    private val scope: CoroutineScope,
    private val initialBackoffMillis: Long,
    private val maxBackoffMillis: Long,
    private val clock: () -> Long,
    private val currentGeneration: () -> Long,
    private val hasActiveObservers: () -> Boolean,
    private val onWake: () -> Unit,
) {
    private val lock = Any()
    private var wakeJob: Job? = null

    @Volatile
    private var consecutiveFailures = 0

    @Volatile
    private var backoffStartedAtMillis = NEVER

    @Volatile
    private var backoffUntilMillis = 0L

    fun isBackingOff(): Boolean = clock() < backoffUntilMillis

    /** @param andThen in one step with it, as seen by failures and by whoever asks */
    fun reset(andThen: () -> Unit = {}) {
        synchronized(lock) {
            consecutiveFailures = 0
            backoffStartedAtMillis = NEVER
            backoffUntilMillis = 0L
            wakeJob?.cancel()
            wakeJob = null
            andThen()
        }
    }

    /**
     * Records a successful response for [generation] whose request began at [requestStartedAtMillis].
     * Ignores stale generations and late successes from requests started before the current rest.
     */
    fun recordSuccess(generation: Long, requestStartedAtMillis: Long) {
        val shouldWake = synchronized(lock) {
            if (currentGeneration() != generation) return
            val now = clock()
            val resting = now < backoffUntilMillis
            if (resting && requestStartedAtMillis <= backoffStartedAtMillis) {
                return
            }
            val hadBackoff = backoffUntilMillis > 0L || wakeJob != null
            consecutiveFailures = 0
            backoffStartedAtMillis = NEVER
            backoffUntilMillis = 0L
            wakeJob?.cancel()
            wakeJob = null
            hadBackoff && hasActiveObservers()
        }
        if (shouldWake) {
            onWake()
        }
    }

    fun recordFailure(generation: Long, requestStartedAtMillis: Long) {
        synchronized(lock) {
            if (currentGeneration() != generation) return
            val now = clock()
            // Already resting, or this request was sent before the current rest began: count once
            if (now < backoffUntilMillis || requestStartedAtMillis <= backoffStartedAtMillis) return

            val failures = ++consecutiveFailures
            val shift = min(failures - 1, 10)
            val backoff = min(initialBackoffMillis * (1L shl shift), maxBackoffMillis)
            backoffStartedAtMillis = now
            backoffUntilMillis = now + backoff

            wakeJob?.cancel()
            wakeJob = if (hasActiveObservers()) {
                scheduleWakeLocked(backoff, generation)
            } else {
                null
            }
        }
    }

    fun ensureWakeTimer() {
        synchronized(lock) {
            val remaining = backoffUntilMillis - clock()
            if (remaining <= 0L || !hasActiveObservers() || wakeJob?.isActive == true) return
            wakeJob = scheduleWakeLocked(remaining, currentGeneration())
        }
    }

    private fun scheduleWakeLocked(delayMillis: Long, generation: Long): Job = scope.launch {
        delay(delayMillis)
        if (currentGeneration() == generation && !isBackingOff() && hasActiveObservers()) {
            onWake()
        }
    }

    private companion object {
        const val NEVER = -1L
    }
}

private val BACKOFF_HTTP_CODES = setOf(401, 403, 429, 503)

internal fun isBackoffFailure(error: Throwable): Boolean = when (error) {
    is ScoresException -> error.wasSent && (error.httpCode == null || error.httpCode in BACKOFF_HTTP_CODES)
    else -> true
}
