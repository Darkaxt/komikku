package eu.kanade.presentation.comments

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import eu.kanade.tachiyomi.data.comments.CommentBlock
import eu.kanade.tachiyomi.data.comments.CommentSpan
import tachiyomi.i18n.kmk.KMR
import tachiyomi.presentation.core.i18n.stringResource

/** A paragraph's parts. A covered passage is a part of its own that holds its number and never its words. */
internal sealed interface TextPart {
    data class Words(val spans: List<CommentSpan.Text>) : TextPart
    data class Covered(val number: Int) : TextPart
    data object Picture : TextPart
}

/** @param originals the passages of the original, for those uncovered but not translated yet */
internal fun partsOf(
    spans: List<CommentSpan>,
    uncovered: Set<Int>,
    originals: Map<Int, List<CommentSpan>> = emptyMap(),
): List<TextPart> = buildList {
    val words = mutableListOf<CommentSpan.Text>()
    fun endWords() {
        if (words.any { it.text.isNotBlank() }) add(TextPart.Words(words.toList()))
        words.clear()
    }
    fun walk(spans: List<CommentSpan>) {
        spans.forEach { span ->
            when (span) {
                is CommentSpan.Text -> words += span
                CommentSpan.Picture -> {
                    endWords()
                    add(TextPart.Picture)
                }
                is CommentSpan.Hidden -> if (span.number in uncovered) {
                    walk(span.spans.ifEmpty { originals[span.number].orEmpty() })
                } else {
                    endWords()
                    add(TextPart.Covered(span.number))
                }
            }
        }
    }
    walk(spans)
    endWords()
}

internal fun hiddenPassages(blocks: List<CommentBlock>): Map<Int, List<CommentSpan>> = buildMap {
    fun walk(spans: List<CommentSpan>) {
        spans.filterIsInstance<CommentSpan.Hidden>().forEach {
            put(it.number, it.spans)
            walk(it.spans)
        }
    }
    blocks.forEach { walk(it.spans) }
}

/** For a preview: one text in which marks stand for hidden passages and pictures. */
internal fun previewOf(blocks: List<CommentBlock>, hidden: String, picture: String): String =
    blocks.joinToString("\n") { block ->
        partsOf(block.spans, uncovered = emptySet()).joinToString(" ") { part ->
            when (part) {
                is TextPart.Words -> part.spans.joinToString("") { it.text }.trim()
                is TextPart.Covered -> hidden
                TextPart.Picture -> picture
            }
        }
    }.trim()

/** By the first letter that has a direction, looking only at what may be read. Null without one. */
internal fun directionOf(text: String): LayoutDirection? {
    var index = 0
    while (index < text.length) {
        val point = text.codePointAt(index)
        when (Character.getDirectionality(point)) {
            Character.DIRECTIONALITY_LEFT_TO_RIGHT -> return LayoutDirection.Ltr
            Character.DIRECTIONALITY_RIGHT_TO_LEFT, Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC ->
                return LayoutDirection.Rtl
        }
        index += Character.charCount(point)
    }
    return null
}

/**
 * The text of a comment in its own direction. Covered passages and pictures stand on lines of their own, so that they
 * are large enough to tap and a screen reader finds them.
 */
@Composable
internal fun CommentText(
    blocks: List<CommentBlock>,
    uncovered: Set<Int>,
    originals: Map<Int, List<CommentSpan>>,
    onUncover: (number: Int) -> Unit,
    onOpenLink: (url: String) -> Unit,
    onOpenComment: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val direction = remember(blocks) { directionOf(previewOf(blocks, "", "")) } ?: LocalLayoutDirection.current
    CompositionLocalProvider(LocalLayoutDirection provides direction) {
        Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            blocks.forEach { block ->
                val parts = remember(block, uncovered, originals) { partsOf(block.spans, uncovered, originals) }
                if (parts.isNotEmpty()) {
                    Quotable(block.quote) {
                        parts.forEach { part ->
                            when (part) {
                                is TextPart.Words -> Words(part.spans, direction, onOpenLink)
                                is TextPart.Covered -> CoveredText(onClick = { onUncover(part.number) })
                                TextPart.Picture -> Mark(
                                    icon = Icons.Outlined.Image,
                                    text = stringResource(KMR.strings.comments_picture),
                                    onClick = onOpenComment,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Quotable(quote: Boolean, content: @Composable () -> Unit) {
    if (!quote) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) { content() }
        return
    }
    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
        Box(Modifier.width(3.dp).fillMaxHeight().background(MaterialTheme.colorScheme.outline))
        Column(
            modifier = Modifier.weight(1f).padding(start = 12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) { content() }
    }
}

@Composable
private fun Words(spans: List<CommentSpan.Text>, direction: LayoutDirection, onOpenLink: (String) -> Unit) {
    val linkColor = MaterialTheme.colorScheme.primary
    val text = remember(spans, linkColor, onOpenLink) { annotated(spans, linkColor, onOpenLink) }
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium.copy(
            textDirection = if (direction == LayoutDirection.Rtl) TextDirection.Rtl else TextDirection.Ltr,
        ),
        modifier = Modifier.fillMaxWidth(),
    )
}

private fun annotated(
    spans: List<CommentSpan.Text>,
    linkColor: Color,
    onOpenLink: (String) -> Unit,
): AnnotatedString = buildAnnotatedString {
    spans.forEachIndexed { index, span ->
        var words = span.text
        if (index == 0) words = words.trimStart()
        if (index == spans.lastIndex) words = words.trimEnd()
        val style = SpanStyle(
            fontWeight = FontWeight.Bold.takeIf { span.bold },
            fontStyle = FontStyle.Italic.takeIf { span.italic },
        )
        val link = span.link?.takeIf { it.startsWith("https://", true) || it.startsWith("http://", true) }
        withStyle(style) {
            if (link == null) {
                append(words)
            } else {
                val styles = TextLinkStyles(SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline))
                withLink(LinkAnnotation.Url(link, styles) { onOpenLink(link) }) { append(words) }
            }
        }
    }
}

/** Stands for a hidden passage or a hidden comment. Its words are not here, so nothing can read them out. */
@Composable
internal fun CoveredText(onClick: () -> Unit, modifier: Modifier = Modifier) = Mark(
    icon = Icons.Outlined.VisibilityOff,
    text = stringResource(KMR.strings.comments_hidden),
    onClick = onClick,
    modifier = modifier,
)

@Composable
private fun Mark(icon: ImageVector, text: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.small)
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = 48.dp)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(icon, contentDescription = null, Modifier.size(20.dp), MaterialTheme.colorScheme.onSurfaceVariant)
        Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
    }
}
