package eu.kanade.tachiyomi.data.comments

/**
 * Pure state-to-[Translation] merger for visible text and revealed hidden passages.
 */
internal object CommentsTranslationMerge {

    sealed interface PartState {
        data object NotAsked : PartState
        data object Running : PartState
        data class Done(val from: String, val blocks: List<CommentBlock>) : PartState
        data object Same : PartState
        data object Unsure : PartState
        data object Unsupported : PartState
        /** Server explicitly returned `failed`: asked again only on explicit "Translate". */
        data object Failed : PartState
        /** Not asked due to offline/backoff or transport error: retried on wake/return. */
        data object Retryable : PartState
        data object Outdated : PartState
    }

    /**
     * Computes the visible [Translation] from the comment's original blocks, visible part state,
     * and revealed passage states:
     * - "On tap" and not tapped ([userRequested]): only an offer, whatever was translated before in another mode.
     * - A whole-comment spoiler (`comment.spoiler`) uses passage 0 alone: `None` before 0 is
     *   revealed; afterwards its state comes purely from `passages[0]`.
     * - For non-spoiler comments, passage n > 0 fills only `Hidden(n)` spans (distributing
     *   multi-block passages across occurrences of `Hidden(n)` in reading order, remainder in last).
     * - When visible text is already translated (`Done`), an unsure/failed/unsupported/same passage
     *   never takes away the visible translation.
     * - Never returns `Done` with empty text for a comment that has text.
     */
    fun compute(
        comment: Comment,
        visible: PartState,
        passages: Map<Int, PartState>,
        revealedNumbers: Set<Int>,
        mode: CommentsTranslateMode,
        userRequested: Boolean,
    ): Translation {
        if (mode == CommentsTranslateMode.NEVER) return Translation.None
        val isTapAwaited = mode == CommentsTranslateMode.ON_TAP && !userRequested
        // Whole-comment spoiler: state comes from passage 0 alone (Item 4)
        if (comment.spoiler) {
            if (0 !in revealedNumbers) return Translation.None
            val whole = passages[0] ?: PartState.NotAsked
            return if (isTapAwaited) offer(whole) else computePassageZero(comment, whole)
        }

        if (visible == PartState.Outdated || passages.values.any { it == PartState.Outdated }) {
            return Translation.Outdated
        }
        if (isTapAwaited) return offer(visible)

        val doneVisible = visible as? PartState.Done
        val donePassages = passages.mapNotNull { (n, st) ->
            if (n > 0 && st is PartState.Done) n to st else null
        }.toMap()

        if (doneVisible != null || donePassages.isNotEmpty()) {
            val baseBlocks = doneVisible?.blocks ?: stripHiddenSpans(comment.text)
            var merged = baseBlocks
            for ((num, pDone) in donePassages) {
                merged = applyPassageAcrossBlocks(merged, num, pDone.blocks)
            }
            if (merged.isEmpty() && comment.text.isNotEmpty()) {
                return Translation.Failed
            }
            val from = doneVisible?.from?.ifBlank { null }
                ?: donePassages.values.firstOrNull()?.from
                ?: ""
            return Translation.Done(from = from, text = merged)
        }

        if (passages.values.any { it == PartState.Unsure }) {
            return Translation.Offered(chooseLanguage = true)
        }
        if (passages.values.any { it == PartState.Running }) {
            return Translation.Running
        }

        return when (visible) {
            PartState.Running -> Translation.Running
            PartState.Same -> Translation.None
            PartState.Unsure -> Translation.Offered(chooseLanguage = true)
            PartState.Unsupported -> Translation.Unsupported
            PartState.Failed, PartState.Retryable -> Translation.Failed
            PartState.Outdated -> Translation.Outdated
            PartState.NotAsked -> Translation.Running
            is PartState.Done -> if (visible.blocks.isEmpty() && comment.text.isNotEmpty()) {
                Translation.Failed
            } else {
                Translation.Done(visible.from, visible.blocks)
            }
        }
    }

    /** Before the tap: no button only where it is known to be of no use. */
    private fun offer(state: PartState): Translation = when (state) {
        PartState.Same -> Translation.None
        PartState.Unsure -> Translation.Offered(chooseLanguage = true)
        PartState.Unsupported -> Translation.Unsupported
        PartState.Outdated -> Translation.Outdated
        PartState.NotAsked, PartState.Running, PartState.Failed, PartState.Retryable, is PartState.Done ->
            Translation.Offered(chooseLanguage = false)
    }

    private fun computePassageZero(comment: Comment, state: PartState): Translation = when (state) {
        is PartState.Done -> if (state.blocks.isEmpty() && comment.text.isNotEmpty()) {
            Translation.Failed
        } else {
            Translation.Done(from = state.from, text = state.blocks)
        }
        PartState.Running -> Translation.Running
        PartState.Same -> Translation.None
        PartState.Unsure -> Translation.Offered(chooseLanguage = true)
        PartState.Unsupported -> Translation.Unsupported
        PartState.Failed, PartState.Retryable -> Translation.Failed
        PartState.Outdated -> Translation.Outdated
        PartState.NotAsked -> Translation.Running
    }

    private fun stripHiddenSpans(blocks: List<CommentBlock>): List<CommentBlock> =
        blocks.map { block ->
            block.copy(
                spans = block.spans.map { span ->
                    if (span is CommentSpan.Hidden) span.copy(spans = emptyList()) else span
                },
            )
        }

    private fun applyPassageAcrossBlocks(
        blocks: List<CommentBlock>,
        number: Int,
        passageBlocks: List<CommentBlock>,
    ): List<CommentBlock> {
        var totalOccurrences = 0
        for (block in blocks) {
            for (span in block.spans) {
                if (span is CommentSpan.Hidden && span.number == number) totalOccurrences++
            }
        }
        if (totalOccurrences == 0) return blocks

        var seen = 0
        return blocks.map { block ->
            block.copy(
                spans = block.spans.map { span ->
                    if (span is CommentSpan.Hidden && span.number == number) {
                        val idx = seen++
                        val replacement = when {
                            idx < totalOccurrences - 1 -> passageBlocks.getOrNull(idx)?.spans.orEmpty()
                            idx < passageBlocks.size -> passageBlocks.subList(idx, passageBlocks.size)
                                .flatMap { it.spans }
                            else -> emptyList()
                        }
                        span.copy(spans = replacement)
                    } else {
                        span
                    }
                },
            )
        }
    }
}
