package eu.kanade.tachiyomi.data.sync.service

import com.google.api.client.http.LowLevelHttpRequest
import com.google.api.client.http.LowLevelHttpResponse
import com.google.api.client.json.gson.GsonFactory
import com.google.api.client.testing.http.MockHttpTransport
import com.google.api.client.testing.http.MockLowLevelHttpRequest
import com.google.api.client.testing.http.MockLowLevelHttpResponse
import com.google.api.services.drive.Drive
import eu.kanade.domain.sync.SyncPreferences
import eu.kanade.domain.sync.models.SyncSettings
import eu.kanade.domain.track.service.TrackPreferences
import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupCategory
import eu.kanade.tachiyomi.data.backup.models.BackupChapter
import eu.kanade.tachiyomi.data.backup.models.BackupFeed
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupPreference
import eu.kanade.tachiyomi.data.backup.models.BackupSourcePreferences
import eu.kanade.tachiyomi.data.backup.models.IntPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.StringSetPreferenceValue
import eu.kanade.tachiyomi.data.track.auto.TrackPreferenceStore
import eu.kanade.tachiyomi.util.lang.Hash
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.protobuf.ProtoBuf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.domain.library.service.LibraryPreferences
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.URLDecoder
import java.util.zip.GZIPOutputStream

class GoogleDriveSyncServiceTest {

    private var drive = FakeDrive()

    @TempDir
    lateinit var folder: File

    private val syncFile get() = syncFile("test")

    private fun syncFile(device: String) = GoogleDriveSyncFile(
        Drive.Builder(drive, GsonFactory.getDefaultInstance(), null).setApplicationName("test").build(),
        ProtoBuf,
        copy = File(folder, device),
    )

    private val devices = mutableMapOf<String, SyncPreferences>()

    private fun device(name: String, settings: SyncSettings = SyncSettings()): SyncPreferences {
        return devices.getOrPut(name) { SyncPreferences(storeOf(name)) }.apply { setSyncSettings(settings) }
    }

    private val stores = mutableMapOf<String, PreferenceStore>()

    private fun storeOf(device: String) = stores.getOrPut(device) {
        TrackPreferenceStore().apply { getString(Preference.appStateKey("unique_device_id")).set(device) }
    }

    private fun sync(device: String, backup: Backup, settings: SyncSettings = SyncSettings()): Backup {
        return GoogleDriveSyncService(mockk(), Json, device(device, settings))
            .sync(syncFile(device), SyncData(device, backup))!!
    }

    private fun library(vararg urls: String, category: String? = null) = Backup(
        backupManga = urls.map { BackupManga(source = 1, url = it, title = it, favorite = true) },
        backupCategories = listOfNotNull(category?.let { BackupCategory(name = it) }),
    )

    private fun stored() = syncFile.read(syncFile.list().single()).backup!!

    @Test
    fun `a second device that syncs twice keeps the first one's entries`() {
        sync("A", library("/a"))

        sync("B", library("/b")).backupManga.map { it.url } shouldContainExactlyInAnyOrder listOf("/a", "/b")
        // Nothing of A has reached B yet
        sync("B", library("/b"))

        stored().backupManga.map { it.url } shouldContainExactlyInAnyOrder listOf("/a", "/b")
        drive.creations shouldBe 1
    }

    @Test
    fun `what a device removed itself doesn't come back from its own file`() {
        fun manga(vararg chapters: String) = BackupManga(
            source = 1,
            url = "/a",
            title = "A",
            favorite = true,
            chapters = chapters.map { BackupChapter(url = it, name = it) },
        )
        sync("A", library(category = "Old").copy(backupManga = listOf(manga("1", "2"))))

        sync("A", Backup(backupManga = listOf(manga("1"))))

        stored().backupCategories shouldBe emptyList()
        stored().backupManga.single().chapters.map { it.url } shouldContainExactly listOf("1")
    }

    @Test
    fun `what another device added stays until it was here`() {
        val feed = BackupFeed(source = 7)
        sync("A", library("/a", category = "Reading").copy(backupFeeds = listOf(feed)))

        // B has the same library, and what is only on A doesn't reach it
        repeat(2) { sync("B", library("/a")) }
        stored().backupCategories.map { it.name } shouldContainExactly listOf("Reading")
        stored().backupFeeds shouldContainExactly listOf(feed)

        // It reaches B, which removes the category later
        sync("B", library("/a", category = "Reading").copy(backupFeeds = listOf(feed)))
        sync("B", library("/a").copy(backupFeeds = listOf(feed)))
        stored().backupCategories shouldBe emptyList()
        stored().backupFeeds shouldContainExactly listOf(feed)
    }

    private fun Backup.categoryNames() = backupCategories.map { it.name }

    @Test
    fun `what a device removed stays away from it while another one has it`() {
        sync("A", library("/a", category = "Old"))
        sync("B", library("/a", category = "Old"))

        repeat(2) {
            sync("B", library("/a")).categoryNames() shouldBe emptyList()
            sync("A", library("/a", category = "Old")).categoryNames() shouldBe listOf("Old")
        }
        // While B doesn't sync categories, it leaves them alone and still remembers
        sync("B", library("/a"), SyncSettings(categories = false))
        stored().categoryNames() shouldBe listOf("Old")
        sync("B", library("/a")).categoryNames() shouldBe emptyList()

        // The file of another account is another one
        val first = drive
        drive = FakeDrive(id = "2")
        sync("A", library("/a", category = "Old"))
        sync("B", library("/a")).categoryNames() shouldBe listOf("Old")
        drive = first
        sync("A", library("/a", category = "Old"))
        sync("B", library("/a")).categoryNames() shouldBe emptyList()

        // The user adds it again, and then it is A that removes it
        sync("B", library("/a", category = "Old"))
        stored().categoryNames() shouldBe listOf("Old")
        sync("A", library("/a")).categoryNames() shouldBe emptyList()
        sync("B", library("/a", category = "Old"))
        stored().categoryNames() shouldBe listOf("Old")
    }

    @Test
    fun `the list from when all files shared one still counts`() {
        sync("A", library("/a", category = "Old"))
        storeOf("B").getStringSet(Preference.appStateKey("google_drive_known_items")).set(setOf("category|Old"))

        repeat(2) {
            sync("B", library("/a")).categoryNames() shouldBe emptyList()
            sync("A", library("/a", category = "Old"))
        }
    }

    @Test
    fun `a setting that refers to a removed category doesn't get another one with the same id`() {
        val key = LibraryPreferences.DEFAULT_CATEGORY_PREF_KEY
        val setKey = LibraryPreferences.categoryPreferenceKeys.first { it != key }
        fun library(vararg categories: Pair<Long, String>, settings: List<BackupPreference> = emptyList()) = Backup(
            backupManga = emptyList(),
            backupCategories = categories.map { (id, name) -> BackupCategory(name, order = id, id = id) },
            backupPreferences = settings,
        )
        sync("B", library(1L to "Old", 2L to "Kept"))
        val settings = listOf(
            BackupPreference(key, IntPreferenceValue(1)),
            BackupPreference(setKey, StringSetPreferenceValue(setOf("1", "2"))),
        )
        sync("A", library(1L to "Old", 2L to "Kept", settings = settings))

        val onB = sync("B", library(1L to "Other", 2L to "Kept"))

        onB.backupPreferences shouldBe listOf(BackupPreference(setKey, StringSetPreferenceValue(setOf("2"))))
    }

    @Test
    fun `chapters of another device stay while they are not restored`() {
        fun library(vararg chapters: String) = Backup(
            backupManga = listOf(
                BackupManga(source = 1, url = "/a", title = "A", chapters = chapters.map { BackupChapter(it, it) }),
            ),
        )
        sync("A", library("1", "2"))
        repeat(2) { sync("B", library("1")) }
        stored().backupManga.single().chapters.map { it.url } shouldContainExactly listOf("1", "2")

        device("B").googleDriveHasChapters.set(true)
        sync("B", library("1"))
        stored().backupManga.single().chapters.map { it.url } shouldContainExactly listOf("1")
    }

    @Test
    fun `a device keeps its own source settings`() {
        fun library(quality: Int) = library("/a").copy(
            backupSourcePreferences = listOf(
                BackupSourcePreferences("source_1", listOf(BackupPreference("quality", IntPreferenceValue(quality)))),
            ),
        )
        val withoutChapters = SyncSettings(chapters = false)
        sync("A", library(1), withoutChapters)

        val merged = sync("A", library(2), withoutChapters)

        merged.backupSourcePreferences.single().prefs.single().value shouldBe IntPreferenceValue(2)
    }

    @Test
    fun `links that were removed on different devices are removed on all of them`() {
        fun with(vararg choices: String) = library("/a").copy(
            backupPreferences = listOf(
                BackupPreference(TrackPreferences.AUTO_LINK_REMOVED_KEY, StringSetPreferenceValue(choices.toSet())),
            ),
        )
        fun Backup.choices() = (backupPreferences.single().value as StringSetPreferenceValue).value
        sync("B", with("5 removed 1|1|/y", "5 removed 1|1|/z"))

        val onA = sync("A", with("7 removed 1|1|/x", "8 linked 1|1|/z")).choices()
        val onB = sync("B", with("5 removed 1|1|/y", "5 removed 1|1|/z")).choices()

        // Of a removal and a later link by hand, the later one counts
        onA shouldBe setOf("5 removed 1|1|/y", "7 removed 1|1|/x", "8 linked 1|1|/z")
        onB shouldBe onA
        stored().choices() shouldBe onA
    }

    @Test
    fun `no longer syncing something doesn't remove it for the others`() {
        sync("A", library("/a", category = "Reading"))

        sync("A", library("/a"), SyncSettings(categories = false))

        stored().backupCategories.map { it.name } shouldContainExactly listOf("Reading")
    }

    @Test
    fun `the file is only transferred when it changed`() {
        sync("A", library("/a"))
        drive.transfers.clear()

        // The file is still what A wrote
        sync("A", library("/a"))
        drive.transfers shouldBe emptyList()
        sync("A", library("/a", "/b"))
        drive.transfers shouldBe listOf("upload")

        // B has nothing new, but the file has to become its own
        drive.transfers.clear()
        sync("B", library("/a", "/b"))
        drive.transfers shouldBe listOf("download", "upload")

        drive.transfers.clear()
        sync("B", library("/a", "/b", "/c"))
        sync("A", library("/a", "/b")).backupManga.map { it.url } shouldContainExactlyInAnyOrder listOf("/a", "/b", "/c")
        drive.transfers shouldBe listOf("upload", "download", "upload")
    }

    @Test
    fun `a sync without changes doesn't write the copy again`() {
        sync("A", library("/a"))
        val copy = File(folder, "A").apply { setLastModified(1_000_000) }

        sync("A", library("/a"))

        copy.lastModified() shouldBe 1_000_000
        drive.transfers shouldContainExactly listOf("upload")
    }

    @Test
    fun `a damaged copy is not used`() {
        sync("A", library("/a"))
        File(folder, "A").writeText("damaged")

        sync("A", library("/a", "/b"))

        stored().backupManga.map { it.url } shouldContainExactlyInAnyOrder listOf("/a", "/b")
    }

    @Test
    fun `nothing is written when the listing or the download fails`() {
        sync("A", library("/a"))
        val before = drive.content

        for (failing in listOf("list", "download")) {
            drive.failing = failing
            shouldThrow<IOException> { sync("B", library("/b")) }
        }

        drive.content shouldBe before
        drive.creations shouldBe 1
    }

    @Test
    fun `a file that can't be decoded is not overwritten`() {
        sync("A", library("/a"))
        val unreadable = ByteArrayOutputStream()
            .also { output -> GZIPOutputStream(output).use { it.write("not a backup".toByteArray()) } }
            .toByteArray()
        drive.content = unreadable

        shouldThrow<SerializationException> { sync("B", library("/b")) }

        drive.content shouldBe unreadable
        drive.transfers shouldBe listOf("upload", "download")
    }

    @Test
    fun `an upload that is refused fails instead of hanging`() {
        drive.failing = "upload"
        val large = List(20_000) { "/manga/$it/${it.hashCode() * 31}" }.toTypedArray()

        shouldThrow<IOException> { sync("A", library(*large)) }
    }

    @Test
    fun `deleting removes the file that syncing wrote`() {
        sync("A", library("/a"))

        syncFile.list().forEach(syncFile::delete)

        syncFile.list() shouldBe emptyList()
    }

    /** One file in the app folder, stored with the type that was uploaded and found only by a query that fits it. */
    private class FakeDrive(private val id: String = "1") : MockHttpTransport() {
        var content: ByteArray? = null
        var creations = 0
        var failing: String? = null
        val transfers = mutableListOf<String>()
        private var metadata = ""

        override fun buildRequest(method: String, url: String): LowLevelHttpRequest {
            return object : MockLowLevelHttpRequest(url) {
                override fun execute(): LowLevelHttpResponse {
                    val body = ByteArrayOutputStream().also { streamingContent?.writeTo(it) }.toByteArray()
                    return respond(method, URLDecoder.decode(url, "UTF-8"), body)
                }
            }
        }

        private fun respond(method: String, url: String, body: ByteArray): LowLevelHttpResponse {
            val response = MockLowLevelHttpResponse().setContentType("application/json")
            val operation = when {
                "/upload/" in url -> "upload"
                "alt=media" in url -> "download"
                method == "GET" -> "list"
                else -> method
            }
            if (operation == failing) return response.setStatusCode(403).setContent("{}")
            return when (operation) {
                "list" -> {
                    val found = content != null && ("mimeType" !in url || "application/octet-stream" in url)
                    val md5 = content?.let(Hash::md5)
                    val file = metadata.replaceFirst("{", """{"md5Checksum":"$md5",""")
                    response.setContent("""{"files":[${if (found) file else ""}]}""")
                }
                "download" -> response.setContent(content).also { transfers += operation }
                "DELETE" -> response.setStatusCode(204).also { content = null }
                else -> if ("session" in url) {
                    content = body
                    transfers += operation
                    response.setContent(metadata)
                } else {
                    val device = Regex("\"deviceId\":\"(\\w+)\"").find(gunzip(body))!!.groupValues[1]
                    metadata = """{"id":"$id","appProperties":{"deviceId":"$device"}}"""
                    if (method == "POST" && "/files/$id" !in url) creations++
                    response.addHeader("Location", "https://www.googleapis.com/upload/session").setContent("")
                }
            }
        }

        private fun gunzip(body: ByteArray): String {
            val zipped = body.size > 1 && body[0] == 0x1f.toByte() && body[1] == 0x8b.toByte()
            val stream = if (zipped) java.util.zip.GZIPInputStream(body.inputStream()) else body.inputStream()
            return stream.readBytes().decodeToString()
        }
    }
}
