package exh.log

import com.elvishew.xlog.XLog
import logcat.LogPriority
import logcat.LogcatLogger

class XLogLogcatLogger(
    // KMK -->
    private val minPriority: LogPriority,
    // KMK <--
) : LogcatLogger {

    // KMK -->
    /** XLog drops what is below its own level, but only after the message has been built */
    override fun isLoggable(priority: LogPriority) = priority >= minPriority
    // KMK <--

    override fun log(priority: LogPriority, tag: String, message: String) {
        XLog.tag(tag).log(priority.toXLogLevel(), message)
    }

    private fun LogPriority.toXLogLevel(): Int {
        return when (this) {
            LogPriority.ASSERT -> LogLevel.None.int
            LogPriority.ERROR -> LogLevel.Error.int
            LogPriority.WARN -> LogLevel.Warn.int
            LogPriority.INFO -> LogLevel.Info.int
            LogPriority.DEBUG -> LogLevel.Debug.int
            LogPriority.VERBOSE -> LogLevel.Verbose.int
        }
    }
}
