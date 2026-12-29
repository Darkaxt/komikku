package eu.kanade.tachiyomi.data.scores

import coil3.ImageLoader
import coil3.decode.DataSource
import coil3.decode.DecodeResult
import coil3.decode.ImageSource
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.ImageFetchResult
import coil3.fetch.SourceFetchResult
import coil3.key.Keyer
import coil3.request.Options
import kotlinx.coroutines.CancellationException
import okhttp3.Response
import okio.Buffer
import okio.ByteString
import okio.ByteString.Companion.toByteString
import okio.IOException
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.net.HttpURLConnection
import java.util.concurrent.TimeUnit

class RatedCoverKeyer : Keyer<RatedCoverModel> {
    override fun key(data: RatedCoverModel, options: Options): String = data.cacheKey
}

/** The key of a rated cover in the memory cache and in the disk cache. */
internal val RatedCoverModel.cacheKey: String
    get() = RATED_COVER_PREFIX + ratedUrl

internal const val RATED_COVER_PREFIX = "rated:"

/**
 * Fetches rated covers from the user's Manga Scores server with the `X-Api-Key` header,
 * caching them only in Coil's normal disk cache (never in [CoverCache], never altering
 * cover colors or the title's cover URL), for as long as the server says they are good.
 *
 * Fails without falling back inside the fetcher so the source cover is never cached under
 * the rated URL; callers keep showing the source cover until this load succeeds.
 *
 * It also decodes the picture, as only then it is known whether the disk cache may keep it.
 */
class RatedCoverFetcher(
    private val data: RatedCoverModel,
    private val options: Options,
    private val imageLoader: ImageLoader,
    private val scoresClient: ScoresClient,
    private val repository: ScoresRepository,
    private val freshness: RatedCoverFreshness,
) : Fetcher {

    private class StoredCover(val bytes: ByteString, val expiresAtMillis: Long, val etag: String?)

    override suspend fun fetch(): FetchResult {
        val stored = readFromDiskCache()
        if (stored != null && freshness.clock() < stored.expiresAtMillis) {
            decodeStored(stored)?.let { return it }
            return request(expired = null)
        }

        if (repository.isBackingOff()) {
            return stored?.let { decodeStored(it) } ?: throw ScoresException("scores server is backing off")
        }
        return try {
            request(expired = stored)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Without a usable answer an expired picture is better than none
            if (stored != null && isBackoffFailure(e)) decodeStored(stored)?.let { return it }
            if (e is ScoresException && e.httpCode == HttpURLConnection.HTTP_NOT_FOUND) removeFromDiskCache()
            throw e
        }
    }

    private suspend fun request(expired: StoredCover?): FetchResult {
        if (repository.isBackingOff()) throw ScoresException("scores server is backing off")

        val connection = repository.connection()
        val startedAt = repository.nowMillis()
        val response: Response
        val bytes: ByteString
        try {
            response = scoresClient.fetchRatedCover(data.ratedUrl, expired?.etag, connection.server)
            bytes = response.use { it.body.bytes() }.toByteString()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            repository.recordCoverFailure(e, startedAt, connection.number)
            throw e
        }
        repository.recordCoverSuccess(startedAt, connection.number)

        val isUnchanged = expired != null && response.code == HttpURLConnection.HTTP_NOT_MODIFIED
        val cover = StoredCover(
            bytes = if (isUnchanged) expired.bytes else bytes,
            expiresAtMillis = freshness.clock() + response.maxAgeMillis(),
            etag = response.header("ETag") ?: expired?.etag.takeIf { isUnchanged },
        )
        if (isUnchanged) {
            val result = decodeStored(cover) ?: throw IOException("unreadable rated cover")
            writeToDiskCache(cover, withPicture = false)
            return result
        }
        val result = decode(cover, DataSource.NETWORK)
        writeToDiskCache(cover, withPicture = true)
        return result
    }

    private fun Response.maxAgeMillis(): Long {
        val control = cacheControl
        return when {
            control.noStore || control.noCache -> 0L
            control.maxAgeSeconds >= 0 -> TimeUnit.SECONDS.toMillis(control.maxAgeSeconds.toLong())
            else -> DEFAULT_MAX_AGE_MILLIS
        }
    }

    /** Null when the picture is unreadable. It is then removed, so that it is asked for again. */
    private suspend fun decodeStored(cover: StoredCover): FetchResult? {
        return try {
            decode(cover, DataSource.DISK)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            removeFromDiskCache()
            null
        }
    }

    private suspend fun decode(cover: StoredCover, dataSource: DataSource): FetchResult {
        val source = ImageSource(source = Buffer().write(cover.bytes), fileSystem = options.fileSystem)
        val decoded = source.use {
            decode(SourceFetchResult(source = it, mimeType = "image/jpeg", dataSource = dataSource))
        }
        freshness.loaded(data.ratedUrl, cover.expiresAtMillis)
        return ImageFetchResult(image = decoded.image, isSampled = decoded.isSampled, dataSource = dataSource)
    }

    /** As the image loader does it: a decoder that can't read the picture leaves it to the next one. */
    private suspend fun decode(encoded: SourceFetchResult): DecodeResult {
        var index = 0
        while (true) {
            val (decoder, decoderIndex) = imageLoader.components.newDecoder(encoded, options, imageLoader, index)
                ?: throw IOException("no decoder for the rated cover")
            decoder.decode()?.let { return it }
            index = decoderIndex + 1
        }
    }

    private fun readFromDiskCache(): StoredCover? {
        if (!options.diskCachePolicy.readEnabled) return null
        val diskCache = imageLoader.diskCache ?: return null
        return try {
            diskCache.openSnapshot(data.cacheKey)?.use { snapshot ->
                // The first line is the expiry, the second one the ETag
                val metadata = diskCache.fileSystem.read(snapshot.metadata) { readUtf8() }.split('\n')
                StoredCover(
                    bytes = diskCache.fileSystem.read(snapshot.data) { readByteString() },
                    expiresAtMillis = metadata.first().toLongOrNull() ?: 0L,
                    etag = metadata.getOrNull(1)?.takeIf { it.isNotEmpty() },
                )
            }
        } catch (_: IOException) {
            null
        }
    }

    /** A picture that can't be stored is shown all the same. */
    private fun writeToDiskCache(cover: StoredCover, withPicture: Boolean) {
        if (!options.diskCachePolicy.writeEnabled) return
        val diskCache = imageLoader.diskCache ?: return
        try {
            val editor = diskCache.openEditor(data.cacheKey) ?: return
            try {
                diskCache.fileSystem.write(editor.metadata) {
                    writeUtf8("${cover.expiresAtMillis}\n${cover.etag.orEmpty()}")
                }
                if (withPicture) diskCache.fileSystem.write(editor.data) { write(cover.bytes) }
                editor.commit()
            } catch (_: IOException) {
                editor.abort()
            }
        } catch (_: IOException) {
        }
    }

    private fun removeFromDiskCache() {
        if (!options.diskCachePolicy.writeEnabled) return
        try {
            imageLoader.diskCache?.remove(data.cacheKey)
        } catch (_: IOException) {
        }
    }

    class Factory(
        private val scoresClientLazy: Lazy<ScoresClient> = lazy { Injekt.get() },
        private val repositoryLazy: Lazy<ScoresRepository> = lazy { Injekt.get() },
        private val freshness: RatedCoverFreshness = RatedCoverFreshness.shared,
    ) : Fetcher.Factory<RatedCoverModel> {
        override fun create(data: RatedCoverModel, options: Options, imageLoader: ImageLoader): Fetcher {
            return RatedCoverFetcher(
                data = data,
                options = options,
                imageLoader = imageLoader,
                scoresClient = scoresClientLazy.value,
                repository = repositoryLazy.value,
                freshness = freshness,
            )
        }
    }

    private companion object {
        /** The server always says how long. This is for something in between that removes it. */
        val DEFAULT_MAX_AGE_MILLIS = TimeUnit.DAYS.toMillis(1)
    }
}
