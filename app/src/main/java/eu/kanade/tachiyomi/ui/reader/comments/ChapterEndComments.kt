package eu.kanade.tachiyomi.ui.reader.comments

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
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
        val subject by produceState(initialValue = end.comments.remembered(chapter)) {
            value = end.comments.subjectOf(chapter)
        }
        subject?.let {
            ChapterCommentsButton(
                subject = it,
                inView = inView,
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
