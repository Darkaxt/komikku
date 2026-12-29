package eu.kanade.tachiyomi.ui.reader.comments

import androidx.core.view.children
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager.widget.ViewPager
import eu.kanade.tachiyomi.ui.reader.model.ReaderItem
import eu.kanade.tachiyomi.ui.reader.viewer.pager.Pager
import eu.kanade.tachiyomi.ui.reader.viewer.pager.PagerTransitionHolder
import eu.kanade.tachiyomi.ui.reader.viewer.webtoon.WebtoonTransitionHolder

/*
 * Both viewers build the page between two chapters before it can be seen. These tell it when it really is in view:
 * once the reader has come to rest on it, not while pages fly past, and then until it is left.
 */

class PagerTransitionInView(
    private val pager: Pager,
    private val selectedItem: () -> ReaderItem?,
) : ViewPager.SimpleOnPageChangeListener() {
    private var isStill = true

    override fun onPageSelected(position: Int) = update()

    override fun onPageScrollStateChanged(state: Int) {
        isStill = state == ViewPager.SCROLL_STATE_IDLE
        update()
    }

    fun update() {
        val selected = if (pager.isVisible) selectedItem() else null
        pager.children.filterIsInstance<PagerTransitionHolder>().forEach {
            it.isInView = it.transition == selected && (isStill || it.isInView)
        }
    }
}

class WebtoonTransitionInView(private val recycler: RecyclerView) : RecyclerView.OnScrollListener() {

    /** Also after a layout: a page above that gets its image can move the transition into view without a scroll. */
    fun attach() {
        recycler.addOnScrollListener(this)
        recycler.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> update() }
    }

    override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) = update()

    override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) = update()

    private fun update() {
        val isStill = recycler.scrollState == RecyclerView.SCROLL_STATE_IDLE
        recycler.children.forEach { child ->
            val holder = recycler.getChildViewHolder(child) as? WebtoonTransitionHolder ?: return@forEach
            val isVisible = (child.top + child.bottom) / 2 in 0..recycler.height
            holder.isInView = isVisible && (isStill || holder.isInView)
        }
    }
}
