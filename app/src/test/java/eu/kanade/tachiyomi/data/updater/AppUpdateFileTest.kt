package eu.kanade.tachiyomi.data.updater

import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class AppUpdateFileTest {

    @TempDir
    lateinit var folder: File

    @Test
    fun `an update never continues the file of an earlier one`() {
        File(folder, "update.apk").writeText("left by an older version")
        File(folder, "page.jpg").writeText("other")

        val first = AppUpdateDownloadJob.updateFile(folder, "https://example.com/v1/app.apk")
        first.exists() shouldBe false
        first.writeText("part")

        // The same update goes on where it stopped
        AppUpdateDownloadJob.updateFile(folder, "https://example.com/v1/app.apk").readText() shouldBe "part"

        val second = AppUpdateDownloadJob.updateFile(folder, "https://example.com/v2/app.apk")
        second.exists() shouldBe false
        folder.list()!!.toList() shouldContainExactlyInAnyOrder listOf("page.jpg")
    }
}
