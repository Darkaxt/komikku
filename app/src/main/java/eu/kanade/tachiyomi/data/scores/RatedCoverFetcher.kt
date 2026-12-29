package eu.kanade.tachiyomi.data.scores

import coil3.ImageLoader
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.disk.DiskCache
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.SourceFetchResult
import coil3.key.Keyer
import coil3.request.Options
import okio.FileSystem
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

class RatedCoverKeyer : Keyer<RatedCoverModel> {
    override fun key(data: RatedCoverModel, options: Options): String = "rated:${data.ratedUrl}"
}

/**
 * Fetches rated covers from the user's Manga Scores server with the `X-Api-Key` header,
 * caching them only in Coil's normal disk cache (never in [CoverCache], never altering
 * cover colors or the title's cover URL), and falling back to the normal [MangaCover]
 * fetcher on any failure.
 */
class RatedCoverFetcher(
    private val data: RatedCoverModel,
    private val options: Options,
    private val imageLoader: ImageLoader,
    private val scoresClient: ScoresClient,
) : Fetcher {

    private val diskCacheKey: String = "rated:${data.ratedUrl}"

    override suspend fun fetch(): FetchResult? {
        var snapshot = readFromDiskCache()
        if (snapshot != null) {
            return SourceFetchResult(
                source = snapshot.toImageSource(),
                mimeType = "image/jpeg",
                dataSource = DataSource.DISK,
            )
        }

        return try {
            val response = scoresClient.fetchRatedCover(data.ratedUrl)
            val body = response.body
            try {
                snapshot = writeToDiskCache(body.source())
                if (snapshot != null) {
                    body.close()
                    SourceFetchResult(
                        source = snapshot.toImageSource(),
                        mimeType = "image/jpeg",
                        dataSource = DataSource.NETWORK,
                    )
                } else {
                    SourceFetchResult(
                        source = ImageSource(source = body.source(), fileSystem = FileSystem.SYSTEM),
                        mimeType = "image/jpeg",
                        dataSource = DataSource.NETWORK,
                    )
                }
            } catch (e: Exception) {
                body.close()
                snapshot?.close()
                throw e
            }
        } catch (_: Exception) {
            fetchFallback()
        }
    }

    private suspend fun fetchFallback(): FetchResult? {
        val pair = imageLoader.components.newFetcher(data.fallback, options, imageLoader)
            ?: error("No fetcher for fallback MangaCover")
        return pair.first.fetch()
    }

    private fun readFromDiskCache(): DiskCache.Snapshot? {
        return if (options.diskCachePolicy.readEnabled) {
            imageLoader.diskCache?.openSnapshot(diskCacheKey)
        } else {
            null
        }
    }

    private fun writeToDiskCache(source: okio.BufferedSource): DiskCache.Snapshot? {
        if (!options.diskCachePolicy.writeEnabled) return null
        val diskCache = imageLoader.diskCache ?: return null
        val editor = diskCache.openEditor(diskCacheKey) ?: return null
        return try {
            diskCache.fileSystem.write(editor.data) {
                source.readAll(this)
            }
            editor.commitAndOpenSnapshot()
        } catch (e: Exception) {
            runCatching { editor.abort() }
            throw e
        }
    }

    private fun DiskCache.Snapshot.toImageSource(): ImageSource {
        return ImageSource(
            file = data,
            fileSystem = FileSystem.SYSTEM,
            diskCacheKey = diskCacheKey,
            closeable = this,
        )
    }

    class Factory(
        private val scoresClientLazy: Lazy<ScoresClient> = lazy { Injekt.get() },
    ) : Fetcher.Factory<RatedCoverModel> {
        override fun create(data: RatedCoverModel, options: Options, imageLoader: ImageLoader): Fetcher {
            return RatedCoverFetcher(
                data = data,
                options = options,
                imageLoader = imageLoader,
                scoresClient = scoresClientLazy.value,
            )
        }
    }
}
