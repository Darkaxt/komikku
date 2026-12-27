package eu.kanade.tachiyomi.data.sync

import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupCategory
import eu.kanade.tachiyomi.data.backup.models.BackupChapter
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import tachiyomi.domain.chapter.model.Chapter

class SentLibraryTest {

    private val categories = listOf(BackupCategory(name = "Reading", order = 1))

    private fun manga(
        version: Long = 4,
        chapterVersion: Long = 2,
        chapters: List<String> = listOf("/1", "/2"),
        category: Long = 1,
        favorite: Boolean = true,
    ) = BackupManga(source = 1, url = "/manga").also {
        it.version = version
        it.favorite = favorite
        it.categories = listOf(category)
        it.chapters = chapters.map { url -> BackupChapter(url = url, name = url, version = chapterVersion) }
    }

    private fun sent(manga: BackupManga) = SentLibrary(Backup(listOf(manga), backupCategories = categories))

    @Test
    fun `an entry that comes back as it was sent has nothing new`() {
        sent(manga()).hasSame(manga(), categories.namesByOrder()) shouldBe true
    }

    @Test
    fun `categories are compared by name`() {
        val merged = listOf(BackupCategory(name = "Reading", order = 7), BackupCategory(name = "Done", order = 1))

        sent(manga()).hasSame(manga(category = 7), merged.namesByOrder()) shouldBe true
        sent(manga()).hasSame(manga(category = 1), merged.namesByOrder()) shouldBe false
    }

    @Test
    fun `an entry that the merge changed has something new`() {
        val names = categories.namesByOrder()

        sent(manga()).hasSame(manga(version = 5), names) shouldBe false
        sent(manga()).hasSame(manga(chapterVersion = 3), names) shouldBe false
        sent(manga()).hasSame(manga(chapters = listOf("/1", "/2", "/3")), names) shouldBe false
        sent(manga()).hasSame(manga(favorite = false), names) shouldBe false
        sent(manga()).hasSame(BackupManga(source = 1, url = "/other"), names) shouldBe false
    }

    @Test
    fun `merging into the sent entry doesn't change what was sent`() {
        val entry = manga()
        val sent = sent(entry)

        entry.chapters += BackupChapter(url = "/3", name = "/3")

        sent.hasSame(entry, categories.namesByOrder()) shouldBe false
    }

    @Test
    fun `only a chapter that changed here since the sync is kept`() {
        fun chapter(version: Long) = Chapter.create().copy(version = version)

        chapter(3).hasProgressSince(chapter(2)) shouldBe true
        chapter(2).hasProgressSince(chapter(2)) shouldBe false
        chapter(2).hasProgressSince(chapter(3)) shouldBe false
    }
}
