package eu.kanade.tachiyomi.network

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

private const val PARTIAL_CONTENT = 206
private val CONTENT_RANGE = Regex("""bytes (\d+)-(\d+)/(\d+)""")

/**
 * Runs this call and [block] on the current thread. Canceling the coroutine cancels the transfer too, which makes a
 * blocked read return, so when this returns or throws nothing uses the response anymore.
 */
internal suspend fun <T> Call.useResponse(block: (Response) -> T): T = coroutineScope {
    val call = this@useResponse
    val canceler = launch(Dispatchers.IO, CoroutineStart.UNDISPATCHED) {
        try {
            awaitCancellation()
        } finally {
            call.cancel()
        }
    }
    try {
        call.execute().use(block)
    } catch (e: IOException) {
        // A canceled transfer fails like a broken connection, but must not be tried again
        ensureActive()
        throw e
    } finally {
        canceler.cancel()
    }
}

/**
 * Writes this answer to [file], of which [downloaded] bytes were there when the rest was requested. A server may send
 * the whole file instead of the rest, and then it replaces what was there.
 *
 * Throws an [IOException] when the file is not complete afterwards, so that the caller can request the rest again.
 */
internal fun Response.continueFile(file: File, downloaded: Long) {
    val isRest = code == PARTIAL_CONTENT
    val start = if (isRest) downloaded else 0L
    var end = body.contentLength().takeIf { it >= 0 }
    var total = end
    if (isRest) {
        val range = header("Content-Range")?.let(CONTENT_RANGE::matchEntire)
            ?.destructured?.toList()?.mapNotNull { it.toLongOrNull() }.orEmpty()
        // Without a known total there is no telling whether the file is complete
        if (range.size != 3 || range[0] != start || range[1] !in start..<range[2]) {
            file.delete()
            throw IOException("Not the requested part of the file")
        }
        end = range[1] + 1
        total = range[2]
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

    val length = file.length()
    if (end != null && length > end) {
        file.delete()
        throw IOException("More than the announced part of the file")
    }
    if (total != null && length != total) throw IOException("Incomplete download")
}
