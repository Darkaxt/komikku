package eu.kanade.tachiyomi.network

import okhttp3.Response
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

private const val PARTIAL_CONTENT = 206
private val CONTENT_RANGE = Regex("""bytes (\d+)-\d+/(\d+|\*)""")

/**
 * Writes this answer to [file], of which [downloaded] bytes were there when the rest was requested. A server may send
 * the whole file instead of the rest, and then it replaces what was there.
 *
 * Throws an [IOException] when the file is not complete afterwards, so that the caller can request the rest again.
 */
internal fun Response.continueFile(file: File, downloaded: Long) {
    val range = header("Content-Range")?.let(CONTENT_RANGE::matchEntire)
    val isRest = code == PARTIAL_CONTENT
    val start = if (isRest) downloaded else 0L
    if (isRest && range?.groupValues?.get(1)?.toLongOrNull() != start) {
        file.delete()
        throw IOException("Not the requested part of the file")
    }

    RandomAccessFile(file, "rw").use { output ->
        output.setLength(start)
        output.seek(start)
        body.byteStream().use { input ->
            val buffer = ByteArray(8 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                output.write(buffer, 0, read)
            }
        }
    }

    val total = if (isRest) range?.groupValues?.get(2)?.toLongOrNull() else body.contentLength().takeIf { it >= 0 }
    if (total != null && file.length() != total) {
        if (file.length() > total) file.delete()
        throw IOException("Incomplete download")
    }
}
