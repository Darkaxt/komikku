package eu.kanade.tachiyomi.data.track.auto

import kotlin.coroutines.CoroutineContext

/** In the context of a link that is made without the user: nothing may pop up on the screen. */
object QuietTracking : CoroutineContext.Element, CoroutineContext.Key<QuietTracking> {
    override val key: CoroutineContext.Key<*> get() = this
}
