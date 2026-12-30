package eu.kanade.tachiyomi.ui.reader.comments

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.comments.ChapterCommentsButton
import eu.kanade.tachiyomi.data.comments.CommentsSubject
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter

/**
 * What the page after a chapter needs to offer its comments.
 *
 * @param onTouch true while a finger is on the button: the pager would take the tap for one of its own
 */
class ChapterEndComments(
    val comments: ReaderComments,
    val onOpen: (CommentsSubject.Chapter) -> Unit,
    val onTouch: (Boolean) -> Unit = {},
)

/** The button is laid out before the page is in view, so that nothing moves then. Only its question waits. */
@Composable
fun ChapterEndCommentsButton(chapter: ReaderChapter, inView: Boolean, end: ChapterEndComments) {
    val isShown by end.comments.isShown.collectAsState()
    if (!isShown) return
    key(chapter.chapter.id) {
        // Titles are equal whatever the user calls them
        var subject by remember { mutableStateOf(end.comments.remembered(chapter), referentialEqualityPolicy()) }
        // What is remembered may have an old name: enough for the button, not for its question
        var isNamed by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) {
            val known = subject ?: end.comments.subjectOf(chapter) ?: return@LaunchedEffect
            subject = known
            end.comments.named(known).collect {
                subject = it
                isNamed = true
            }
        }
        subject?.let {
            ChapterCommentsButton(
                subject = it,
                inView = inView && isNamed,
                onOpen = { end.onOpen(it) },
                modifier = Modifier
                    .padding(top = 8.dp)
                    .reportTouch(end.onTouch),
            )
        }
    }
}

private fun Modifier.reportTouch(onTouch: (Boolean) -> Unit) = pointerInput(onTouch) {
    awaitEachGesture {
        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        onTouch(true)
        try {
            do {
                val event = awaitPointerEvent(PointerEventPass.Initial)
            } while (event.changes.any { it.pressed })
        } finally {
            onTouch(false)
        }
    }
}
