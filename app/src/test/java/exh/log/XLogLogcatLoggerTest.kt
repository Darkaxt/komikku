package exh.log

import io.kotest.matchers.shouldBe
import logcat.LogPriority
import org.junit.jupiter.api.Test

class XLogLogcatLoggerTest {

    @Test
    fun `messages below the level are not built`() {
        val logger = XLogLogcatLogger(LogPriority.WARN)

        LogPriority.entries.filter(logger::isLoggable) shouldBe
            listOf(LogPriority.WARN, LogPriority.ERROR, LogPriority.ASSERT)
    }
}
