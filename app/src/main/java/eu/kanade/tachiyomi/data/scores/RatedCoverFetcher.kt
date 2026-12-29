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
import kotlinx.coroutines.CancellationException
import okio.FileSystem
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

class RatedCoverKeyer : Keyer<RatedCoverModel> {
    override fun key(data: RatedCoverModel, options: Options): String = "rated:${data.ratedUrl}"
}

/**
 * Fetches rated covers from the user's Manga Scores server with the `X-Api-Key` header,
 * caching them only in Coil's normal disk cache (never in [CoverCache], never altering
 * cover colors or the title's cover URL).
 *
 * Fails without falling back inside the fetcher so the source cover is never cached under
 * the rated URL; callers keep showing the source cover until this load succeeds.
 */
class RatedCoverFetcher(
    private val data: RatedCoverModel,
    private val options: Options,
    private val imageLoader: ImageLoader,
    private val scoresClient: ScoresClient,
    private val repository: ScoresRepository,
) : Fetcher {

    private val diskCacheKey: String = "rated:${data.ratedUrl}"

    override suspend fun fetch(): FetchResult {
        var snapshot = readFromDiskCache()
        if (snapshot != null) {
            return SourceFetchResult(
                source = snapshot.toImageSource(),
                mimeType = "image/jpeg",
                dataSource = DataSource.DISK,
            )
        }

        if (repository.isBackingOff()) {
            throw ScoresException("scores server is backing off")
        }

        val response = try {
            scoresClient.fetchRatedCover(data.ratedUrl)
        } catch (e: CancellationException) {
            throw e
        } catch (e: ScoresException) {
            if (e.httpCode != 404) {
                repository.recordCoverFailure()
            }
            throw e
        } catch (e: Throwable) {
            repository.recordCoverFailure()
            throw e
        }

        repository.recordCoverSuccess()
        val body = response.body
        return try {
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
        } catch (e: CancellationException) {
            body.close()
            snapshot?.close()
            throw e
        } catch (e: Throwable) {
            body.close()
            snapshot?.close()
            throw e
        }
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
        } catch (e: Throwable) {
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
        private val repositoryLazy: Lazy<ScoresRepository> = lazy { Injekt.get() },
    ) : Fetcher.Factory<RatedCoverModel> {
        override fun create(data: RatedCoverModel, options: Options, imageLoader: ImageLoader): Fetcher {
            return RatedCoverFetcher(
                data = data,
                options = options,
                imageLoader = imageLoader,
                scoresClient = scoresClientLazy.value,
                repository = repositoryLazy.value,
            )
        }
    }
}
