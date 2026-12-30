package eu.kanade.tachiyomi.data.track.auto

import kotlinx.coroutines.currentCoroutineContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * In the context of a link to an entry that the user didn't choose from a search: one that the account has is taken
 * over as it is and nothing is written to it. One that it doesn't have is added with what is known here.
 *
 * @param isStillWanted looked at after the account was read, right before the entry is added or the link is stored
 */
class QuietTracking(
    private val isStillWanted: suspend () -> Boolean = { true },
) : AbstractCoroutineContextElement(QuietTracking) {

    /** The progress of an entry that was added, but whose service then didn't take the progress. */
    var unsentProgress: Double? = null

    companion object Key : CoroutineContext.Key<QuietTracking> {
        suspend fun current(): QuietTracking? = currentCoroutineContext()[Key]

        suspend fun isOn(): Boolean = current() != null

        /** For every service between reading the account and adding to it. Fails when nothing may be linked any more. */
        suspend fun checkStillWanted() {
            current()?.let { check(it.isStillWanted()) { "The title is not to be linked any more" } }
        }
    }
}
