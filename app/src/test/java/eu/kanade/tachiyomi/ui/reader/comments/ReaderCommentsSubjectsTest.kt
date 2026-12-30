package eu.kanade.tachiyomi.ui.reader.comments

import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import exh.source.EH_SOURCE_ID
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.manga.model.Manga
import java.util.concurrent.CopyOnWriteArrayList

/** What the reader reads and keeps to find out what a chapter's comments belong to. */
class ReaderCommentsSubjectsTest {
    private val series = Manga.create().copy(id = 11L, source = 1L, url = "/11")
    private val other = Manga.create().copy(id = 12L, source = 2L, url = "/12")
    private val gallery = Manga.create().copy(id = 13L, source = EH_SOURCE_ID, url = "/13")
    private val titles = listOf(series, other, gallery).associateBy { it.id }

    private var stored = titles.keys.flatMap { title -> (1L..50L).map { chapter(title * 1000 + it, title) } }
    private val read = CopyOnWriteArrayList<Long>()
    private val chapters = mockk<ChapterRepository> {
        coEvery { getChapterByMangaId(any(), any()) } answers {
            read += firstArg<Long>()
            stored.filter { it.mangaId == firstArg<Long>() }
        }
    }

    private fun chapter(id: Long, title: Long) =
        Chapter.create().copy(id = id, mangaId = title, url = "/$title/$id", name = "Part $id", chapterNumber = 1.0)

    private fun TestScope.comments() = ReaderComments(
        scope = backgroundScope,
        titleOf = titles::get,
        getChaptersByMangaId = GetChaptersByMangaId(chapters),
        getManga = mockk(),
        repository = RecordingCommentsRepository(),
    )

    private fun readerChapters(title: Long) = stored.filter { it.mangaId == title }.map(::ReaderChapter)

    @Test
    fun `all chapters of a title share one list that is read once`() = runTest {
        val comments = comments()
        // Two are prepared at the same time
        val first = readerChapters(11L).take(2).map { async { comments.subjectOf(it)!! } }.awaitAll()
        val subjects = first + readerChapters(11L).drop(2).map { comments.subjectOf(it)!! }
        read shouldContainExactly listOf(11L)
        subjects.map { it.chapter.id } shouldContainExactly stored.filter { it.mangaId == 11L }.map { it.id }
        subjects.forEach { it.siblings shouldBeSameInstanceAs subjects.first().siblings }
        readerChapters(11L).forEach {
            comments.remembered(it)!!.siblings shouldBeSameInstanceAs subjects.first().siblings
        }
    }

    @Test
    fun `each title of a merged one has its own list`() = runTest {
        val comments = comments()
        val subjects = readerChapters(11L).zip(readerChapters(12L)).flatMap { (one, two) ->
            listOf(comments.subjectOf(one)!!, comments.subjectOf(two)!!)
        }
        read shouldContainExactly listOf(11L, 12L)
        subjects.forEach { subject ->
            subject.manga.id shouldBe subject.chapter.mangaId
            subject.siblings.all { it.mangaId == subject.manga.id } shouldBe true
        }
    }

    @Test
    fun `a chapter that came later is read with a new list for all`() = runTest {
        val comments = comments()
        val old = readerChapters(11L).first()
        comments.subjectOf(old)
        stored = stored + chapter(11_051L, 11L)
        val added = readerChapters(11L).last()
        comments.remembered(added).shouldBeNull()
        comments.subjectOf(added)!!.siblings.size shouldBe 51
        comments.subjectOf(old)!!.siblings.size shouldBe 51
        read shouldContainExactly listOf(11L, 11L)
    }

    @Test
    fun `a gallery is offered no comments and its chapters are not read`() = runTest {
        val comments = comments()
        val chapter = readerChapters(13L).first()
        comments.isOfferedFor(chapter) shouldBe false
        comments.subjectOf(chapter).shouldBeNull()
        read shouldBe emptyList()
        comments.isOfferedFor(readerChapters(12L).first()) shouldBe true
        comments.isOfferedFor(null) shouldBe false
    }
}
