package eu.kanade.presentation.comments

import exh.source.EH_SOURCE_ID
import exh.source.EXH_SOURCE_ID
import exh.source.MERGED_SOURCE_ID
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.chapter.interactor.GetMergedChaptersByMangaId
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.interactor.GetMergedMangaById
import tachiyomi.domain.manga.model.Manga
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.addFactory

/** What the page opens with, and that a gallery is never a part of it. */
class CommentsStartTest {
    private val merged = manga(1L).copy(source = MERGED_SOURCE_ID)
    private val series = manga(2L)
    private val gallery = manga(3L).copy(source = EH_SOURCE_ID)
    private val otherGallery = manga(4L).copy(source = EXH_SOURCE_ID)
    private val chapters = listOf(
        chapter(20L, mangaId = 2L),
        chapter(30L, mangaId = 3L),
        chapter(21L, mangaId = 2L),
        chapter(40L, mangaId = 4L),
    )

    /** The merged title is one of its own parts in the database. */
    private fun database(vararg parts: Manga) {
        val titles = listOf(merged, series, gallery, otherGallery)
        val ids = parts.map { it.id }
        val getManga = mockk<GetManga> {
            coEvery { await(any<Long>()) } answers { titles.find { it.id == firstArg<Long>() } }
        }
        val getParts = mockk<GetMergedMangaById> { coEvery { await(1L) } returns parts.toList() + merged }
        val getMergedChapters = mockk<GetMergedChaptersByMangaId> {
            coEvery { await(1L, any(), any()) } returns chapters.filter { it.mangaId in ids }
        }
        val getChapters = mockk<GetChaptersByMangaId> {
            coEvery { await(any(), any()) } answers { chapters.filter { it.mangaId == firstArg<Long>() } }
        }
        Injekt.addFactory<GetManga> { getManga }
        Injekt.addFactory<GetMergedMangaById> { getParts }
        Injekt.addFactory<GetMergedChaptersByMangaId> { getMergedChapters }
        Injekt.addFactory<GetChaptersByMangaId> { getChapters }
    }

    private fun CommentsStart?.chapterIds() = this!!.chapters.map { it.chapter.id }

    @Test
    fun `a merged title offers the chapters of its series, not those of its galleries`() = runTest {
        database(series, gallery)
        loadTitlePage(1L).chapterIds() shouldContainExactly listOf(20L, 21L)
        canHaveComments(merged, listOf(series, gallery, merged)) shouldBe true
    }

    @Test
    fun `a title of galleries only has no comments`() = runTest {
        database(gallery, otherGallery)
        loadTitlePage(1L) shouldBe null
        loadTitlePage(3L) shouldBe null
        loadChapterPage(3L, 30L) shouldBe null
        canHaveComments(merged, listOf(gallery, otherGallery, merged)) shouldBe false
        canHaveComments(gallery, emptyList()) shouldBe false
    }

    @Test
    fun `other titles have their chapters`() = runTest {
        database(series)
        loadTitlePage(2L).chapterIds() shouldContainExactly listOf(20L, 21L)
        loadChapterPage(2L, 21L).chapterIds() shouldContainExactly listOf(20L, 21L)
        canHaveComments(series, emptyList()) shouldBe true
        canHaveComments(merged, emptyList()) shouldBe true
    }
}
