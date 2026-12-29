package eu.kanade.tachiyomi.data.scores

import coil3.intercept.Interceptor
import coil3.request.CachePolicy
import coil3.request.ImageResult

/**
 * How long the server says that the rated covers of this session are good. The memory cache of the image loader knows
 * no expiry, and the server sends a picture that only stands in for a while under the address of the right one.
 */
class RatedCoverFreshness(internal val clock: () -> Long = System::currentTimeMillis) {
    // More than the memory cache holds
    private val expiries = object : LinkedHashMap<String, Long>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>): Boolean = size > MAX_SIZE
    }

    internal fun loaded(ratedUrl: String, expiresAtMillis: Long) {
        synchronized(expiries) { expiries[ratedUrl] = expiresAtMillis }
    }

    internal fun isExpired(ratedUrl: String): Boolean {
        val expiresAt = synchronized(expiries) { expiries[ratedUrl] } ?: return false
        return clock() >= expiresAt
    }

    companion object {
        private const val MAX_SIZE = 2000

        val shared = RatedCoverFreshness()
    }
}

/** Passes over an expired rated cover in the memory cache, so that [RatedCoverFetcher] renews it. */
class RatedCoverInterceptor(
    private val freshness: RatedCoverFreshness = RatedCoverFreshness.shared,
) : Interceptor {
    override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
        val cover = chain.request.data as? RatedCoverModel
        if (cover == null || !freshness.isExpired(cover.ratedUrl)) return chain.proceed()
        val request = chain.request.newBuilder()
            .memoryCachePolicy(CachePolicy.WRITE_ONLY)
            .build()
        return chain.withRequest(request).proceed()
    }
}
