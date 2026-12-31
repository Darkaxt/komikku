package eu.kanade.tachiyomi.data.track

import kotlinx.coroutines.currentCoroutineContext
import kotlin.coroutines.CoroutineContext

/**
 * In the context of a write by which the user changes just this. No other write may clear it in the account, where it
 * can be something that isn't known here, such as a date without a day, or newer than what is stored here.
 */
internal enum class EditedByUser : CoroutineContext.Element {
    SCORE,
    START_DATE,
    FINISH_DATE,

    /** Once it is in the account, a chapter that still waits to be sent is outdated. */
    PROGRESS,
    ;

    override val key: CoroutineContext.Key<*> get() = Key

    suspend fun isOn(): Boolean = currentCoroutineContext()[Key] == this

    companion object Key : CoroutineContext.Key<EditedByUser>
}
