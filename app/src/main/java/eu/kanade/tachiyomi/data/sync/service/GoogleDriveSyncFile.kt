package eu.kanade.tachiyomi.data.sync.service

import com.google.api.client.http.ByteArrayContent
import com.google.api.services.drive.Drive
import com.google.api.services.drive.model.File
import eu.kanade.tachiyomi.data.backup.models.Backup
import kotlinx.serialization.protobuf.ProtoBuf
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * The sync file in the app's own hidden Google Drive folder. Every failure is thrown: only a listing that
 * succeeded and is empty means that there is no file yet.
 */
internal class GoogleDriveSyncFile(
    private val drive: Drive,
    private val protoBuf: ProtoBuf,
) {
    /** The oldest file first, so that devices which each created one at the same time settle on the same file. */
    fun list(): List<File> {
        return drive.files()
            .list()
            .setSpaces(FOLDER)
            .setQ("name = '$NAME'")
            .setOrderBy("createdTime")
            .setFields("files(id, name, createdTime, appProperties)")
            .execute()
            .files
            .orEmpty()
    }

    fun read(file: File): SyncData {
        val bytes = drive.files().get(file.id).executeMediaAsInputStream().use { input ->
            GZIPInputStream(input).use { it.readBytes() }
        }
        return SyncData(
            deviceId = file.appProperties?.get(DEVICE_ID).orEmpty(),
            backup = protoBuf.decodeFromByteArray(Backup.serializer(), bytes),
        )
    }

    /** Replaces the content of [existing], or creates the file when there is none. */
    fun write(syncData: SyncData, existing: File?) {
        val backup = syncData.backup ?: return
        val bytes = ByteArrayOutputStream().also { output ->
            GZIPOutputStream(output).use { it.write(protoBuf.encodeToByteArray(Backup.serializer(), backup)) }
        }.toByteArray()
        val metadata = File().apply {
            name = NAME
            mimeType = MIME_TYPE
            appProperties = mapOf(DEVICE_ID to syncData.deviceId)
        }
        val content = ByteArrayContent(MIME_TYPE, bytes)

        if (existing != null) {
            drive.files().update(existing.id, metadata, content).execute()
        } else {
            metadata.parents = listOf(FOLDER)
            drive.files().create(metadata, content).setFields("id").execute()
        }
    }

    fun delete(file: File) {
        drive.files().delete(file.id).execute()
    }

    companion object {
        /** Fixed rather than taken from the app's name, as devices would lose sight of the file when that changes. */
        private const val NAME = "komikkur_sync.proto.gz"
        private const val FOLDER = "appDataFolder"
        private const val MIME_TYPE = "application/octet-stream"
        private const val DEVICE_ID = "deviceId"
    }
}
