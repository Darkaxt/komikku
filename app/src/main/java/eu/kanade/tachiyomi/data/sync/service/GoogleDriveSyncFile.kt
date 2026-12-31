package eu.kanade.tachiyomi.data.sync.service

import com.google.api.client.http.ByteArrayContent
import com.google.api.services.drive.Drive
import com.google.api.services.drive.model.File
import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.util.lang.Hash
import kotlinx.serialization.protobuf.ProtoBuf
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * The sync file in the app's own hidden Google Drive folder. Every failure is thrown: only a listing that
 * succeeded and is empty means that there is no file yet.
 */
internal class GoogleDriveSyncFile(
    private val drive: Drive,
    private val protoBuf: ProtoBuf,
    /** Where to keep what this device wrote last, which is used while the file in Google Drive is the same */
    private val copy: java.io.File,
) {
    /** The checksum that [copy] had when it was read */
    private var copyChecksum: String? = null

    /** The oldest file first, so that devices which each created one at the same time settle on the same file. */
    fun list(): List<File> {
        return drive.files()
            .list()
            .setSpaces(FOLDER)
            .setQ("name = '$NAME'")
            .setOrderBy("createdTime")
            .setFields("files(id, name, createdTime, appProperties, md5Checksum)")
            .execute()
            .files
            .orEmpty()
    }

    fun read(file: File): SyncData {
        val input = copyOf(file)?.inputStream() ?: drive.files().get(file.id).executeMediaAsInputStream()
        val bytes = input.use { packed -> GZIPInputStream(packed).use { it.readBytes() } }
        return SyncData(
            deviceId = file.appProperties?.get(DEVICE_ID).orEmpty(),
            backup = protoBuf.decodeFromByteArray(Backup.serializer(), bytes),
        )
    }

    private fun copyOf(file: File): ByteArray? {
        return try {
            copy.takeIf { it.exists() }?.readBytes()?.takeIf { Hash.md5(it) == file.md5Checksum }
                ?.also { copyChecksum = file.md5Checksum }
        } catch (e: IOException) {
            logcat(LogPriority.WARN, throwable = e) { "Failed to read the copy of the sync file" }
            null
        }
    }

    private fun keepCopy(bytes: ByteArray) {
        try {
            copy.writeBytes(bytes)
        } catch (e: IOException) {
            logcat(LogPriority.WARN, throwable = e) { "Failed to keep a copy of the sync file" }
        }
    }

    /**
     * Replaces the content of [existing], or creates the file when there is none. Nothing is sent when [existing] is
     * already the same and from this device.
     *
     * @return the id of the file
     */
    fun write(syncData: SyncData, existing: File?): String {
        val backup = checkNotNull(syncData.backup) { "Nothing to write" }
        val bytes = ByteArrayOutputStream().also { output ->
            GZIPOutputStream(output).use { it.write(protoBuf.encodeToByteArray(Backup.serializer(), backup)) }
        }.toByteArray()
        if (existing != null &&
            existing.md5Checksum == Hash.md5(bytes) &&
            existing.appProperties?.get(DEVICE_ID) == syncData.deviceId
        ) {
            if (copyChecksum != existing.md5Checksum) keepCopy(bytes)
            return existing.id
        }

        val metadata = File().apply {
            name = NAME
            mimeType = MIME_TYPE
            appProperties = mapOf(DEVICE_ID to syncData.deviceId)
        }
        val content = ByteArrayContent(MIME_TYPE, bytes)

        val id = if (existing != null) {
            drive.files().update(existing.id, metadata, content).execute()
            existing.id
        } else {
            metadata.parents = listOf(FOLDER)
            drive.files().create(metadata, content).setFields("id").execute().id
        }
        keepCopy(bytes)
        return id
    }

    fun delete(file: File) {
        drive.files().delete(file.id).execute()
        copy.delete()
    }

    companion object {
        /** Fixed rather than taken from the app's name, as devices would lose sight of the file when that changes. */
        private const val NAME = "komikkur_sync.proto.gz"
        private const val FOLDER = "appDataFolder"
        private const val MIME_TYPE = "application/octet-stream"
        private const val DEVICE_ID = "deviceId"
    }
}
