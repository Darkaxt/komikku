package eu.kanade.tachiyomi.data.comments

import eu.kanade.tachiyomi.data.comments.CommentsTranslationMerge.PartState
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow

/** The mode is not in it: it decides what is asked and shown, not what is known. */
internal data class TranslationSlotKey(
    val serverAddress: String,
    val ref: String,
    val id: String,
    val rev: String,
    val target: String,
)

/** What is known and wanted of one comment's translation. Changes only under the [CommentsTranslator]'s lock. */
internal class TranslationSlot(
    val key: TranslationSlotKey,
    val comment: Comment,
    val state: MutableStateFlow<Translation>,
) {
    var collectors: Int = 0
    var lastTouchedAt: Long = 0L
    var visible: PartState = PartState.NotAsked
    val passages: MutableMap<Int, PartState> = LinkedHashMap()
    val revealedNumbers: MutableSet<Int> = LinkedHashSet()
    val queuedPassages: MutableSet<Int> = LinkedHashSet()

    /** "Translate" was tapped while translating on tap. A "Try again" in automatic mode doesn't count. */
    var isTapped: Boolean = false
    var wantVisible: Boolean = false
    var explicitFrom: String? = null
    var inFlightVisible: Boolean = false
    var inFlightPassages: Set<Int> = emptySet()
    var retryJob: Job? = null
    var cacheLoaded: Boolean = false

    /** Whether anything may be asked for it. */
    fun isWanted(mode: CommentsTranslateMode): Boolean = when (mode) {
        CommentsTranslateMode.AUTO -> true
        CommentsTranslateMode.ON_TAP -> isTapped
        CommentsTranslateMode.NEVER -> false
    }

    fun addRemembered(passages: Map<Int, Translation.Done>) {
        for ((number, done) in passages) {
            if (this.passages[number] !is PartState.Done) this.passages[number] = PartState.Done(done.from, done.text)
        }
    }
}
