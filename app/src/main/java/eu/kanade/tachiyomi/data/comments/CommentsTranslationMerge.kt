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
     * - Passage 0 is the whole comment.
     * - Passage n > 0 fills only `Hidden(n)` spans (distributing multi-block passages across
     *   occurrences of `Hidden(n)` in reading order, remainder in the last occurrence).
     * - If visible text is already translated (`Done`), an unsure/failed/unsupported/same passage
     *   never takes away the visible translation (the passage simply stays uncovered in original).
     * - If visible text is not translated yet, the base blocks are the original blocks with all
     *   other hidden spans empty.
     */
    fun compute(
        comment: Comment,
        visible: PartState,
        passages: Map<Int, PartState>,
        mode: CommentsTranslateMode,
        userRequested: Boolean,
    ): Translation {
        if (visible == PartState.Outdated || passages.values.any { it == PartState.Outdated }) {
            return Translation.Outdated
        }

        val doneVisible = visible as? PartState.Done
        val doneZero = passages[0] as? PartState.Done
        val donePassages = passages.mapNotNull { (n, st) ->
            if (n > 0 && st is PartState.Done) n to st else null
        }.toMap()

        if (doneZero != null) {
            return Translation.Done(from = doneZero.from, text = doneZero.blocks)
        }

        // When visible translation is done, stay Done even if a passage is unsure/failed/same (Item 8)
        if (doneVisible != null || donePassages.isNotEmpty()) {
            val baseBlocks = doneVisible?.blocks ?: stripHiddenSpans(comment.text)
            var merged = baseBlocks
            for ((num, pDone) in donePassages) {
                merged = applyPassageAcrossBlocks(merged, num, pDone.blocks)
            }
            val from = doneVisible?.from?.ifBlank { null }
                ?: donePassages.values.firstOrNull()?.from
                ?: ""
            return Translation.Done(from = from, text = merged)
        }

        // No visible translation yet: check if passage 0 (or any passage) is unsure/running/failed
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
            PartState.NotAsked -> when {
                mode == CommentsTranslateMode.NEVER -> Translation.None
                mode == CommentsTranslateMode.ON_TAP && !userRequested -> Translation.Offered(chooseLanguage = false)
                else -> Translation.Running
            }
            is PartState.Done -> Translation.Done(visible.from, visible.blocks)
        }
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
