package eu.kanade.tachiyomi.data.track.auto

import kotlinx.coroutines.currentCoroutineContext
import kotlin.coroutines.CoroutineContext

/**
 * In the context of a link that is made without the user: nothing may pop up on the screen, and a title is only added to
 * his list when the service says that it is not there yet.
 */
object QuietTracking : CoroutineContext.Element, CoroutineContext.Key<QuietTracking> {
    override val key: CoroutineContext.Key<*> get() = this

    suspend fun isOn(): Boolean = currentCoroutineContext()[this] != null
}
