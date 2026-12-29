package eu.kanade.tachiyomi.ui.reader.setting

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import tachiyomi.core.common.preference.Preference

/**
 * The buttons of the reader's bar, with "Comments" on until the user removes it. A choice stored before that button
 * existed doesn't name it, so its absence says nothing: a removal is stored as a mark of its own in the same set.
 *
 * @param isCommentsListed false where the user can't see that button to choose it: a new choice leaves it as it is
 */
class ReaderButtonsPreference(
    private val stored: Preference<Set<String>>,
    private val isCommentsListed: Boolean = true,
) : Preference<Set<String>> by stored {

    fun withoutListedComments() = ReaderButtonsPreference(stored, isCommentsListed = false)

    override fun get(): Set<String> = read(stored.get())

    override fun set(value: Set<String>) {
        val hasComments = COMMENTS in if (isCommentsListed) value else get()
        stored.set(if (hasComments) value + COMMENTS - REMOVED else value - COMMENTS + REMOVED)
    }

    override fun changes(): Flow<Set<String>> = stored.changes().map(::read)

    override fun stateIn(scope: CoroutineScope): StateFlow<Set<String>> =
        changes().stateIn(scope, SharingStarted.Eagerly, get())

    private fun read(buttons: Set<String>) =
        if (REMOVED in buttons) buttons - REMOVED - COMMENTS else buttons + COMMENTS

    private companion object {
        val COMMENTS = ReaderBottomButton.Comments.value
        val REMOVED = "-$COMMENTS"
    }
}
