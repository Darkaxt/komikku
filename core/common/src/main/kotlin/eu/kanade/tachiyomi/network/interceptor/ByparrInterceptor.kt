package eu.kanade.tachiyomi.network.interceptor

import eu.kanade.tachiyomi.network.ByparrClient
import eu.kanade.tachiyomi.network.ByparrException
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import okhttp3.internal.connection.RealCall
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Gets a page from Byparr when [solver], the interceptor right after this one, can't pass its Cloudflare challenge.
 */
class ByparrInterceptor(
    private val byparr: ByparrClient,
    private val solver: Interceptor,
    private val failureMessage: () -> String,
    private val nanoTime: () -> Long = System::nanoTime,
) : Interceptor {

    // When the solver last failed for a host
    private val solverFailures = ConcurrentHashMap<String, Long>()

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val followingInterceptors = followingInterceptors(chain)
        if (followingInterceptors == null || !byparr.isConfigured || !byparr.supports(request)) {
            return chain.proceed(request)
        }

        val host = request.url.host
        val skipSolver = solverFailures[host]?.let { nanoTime() - it < SKIP_SOLVER_NANOS } == true
        val attempt = if (skipSolver) {
            request.newBuilder().tag(SkipChallengeSolver::class, SkipChallengeSolver).build()
        } else {
            request
        }

        try {
            val response = chain.proceed(attempt)
            if (!response.isCloudflareChallenge()) return response
            if (request.method != "GET" && response.priorResponse != null) return response
            response.close()
        } catch (e: IOException) {
            val failure = e.cause as? CloudflareBypassException ?: throw e
            // The site took the POST and redirected to a page with a challenge, so sending it again would repeat it
            if (request.method != "GET" && failure.afterRedirect) throw e
        }
        if (!skipSolver) solverFailures[host] = nanoTime()

        return try {
            ByparrChain(chain, followingInterceptors, request) {
                byparr.fetch(it) { chain.call().isCanceled() }
            }.proceed(request)
        } catch (e: ByparrException) {
            throw IOException("${failureMessage()} (Byparr: ${e.message})", e)
        }
    }

    /**
     * The application interceptors that come after the solver. Extensions add theirs there, for example to decrypt
     * what the site sent, and they have to see Byparr's answer like any other. Network interceptors are left out: they
     * may count on a connection to the site, and there is none.
     */
    private fun followingInterceptors(chain: Interceptor.Chain): List<Interceptor>? {
        val client = (chain.call() as? RealCall)?.client ?: return null
        return client.interceptors.dropWhile { it !== this }.drop(1).filter { it !== solver }
    }

    private companion object {
        val SKIP_SOLVER_NANOS = TimeUnit.MINUTES.toNanos(30)
    }
}

/**
 * Tag of a request whose challenge should be returned rather than solved.
 */
internal object SkipChallengeSolver

/**
 * Runs [interceptors] like OkHttp would, with [fetch] in the place of the network.
 */
private class ByparrChain(
    private val original: Interceptor.Chain,
    private val interceptors: List<Interceptor>,
    private val request: Request,
    private val fetch: (Request) -> Response,
) : Interceptor.Chain by original {

    override fun request() = request

    override fun proceed(request: Request): Response {
        val next = interceptors.firstOrNull() ?: return fetch(request)
        return next.intercept(ByparrChain(original, interceptors.drop(1), request, fetch))
    }

    override fun connection() = null

    override fun withConnectTimeout(timeout: Int, unit: TimeUnit) =
        ByparrChain(original.withConnectTimeout(timeout, unit), interceptors, request, fetch)

    override fun withReadTimeout(timeout: Int, unit: TimeUnit) =
        ByparrChain(original.withReadTimeout(timeout, unit), interceptors, request, fetch)

    override fun withWriteTimeout(timeout: Int, unit: TimeUnit) =
        ByparrChain(original.withWriteTimeout(timeout, unit), interceptors, request, fetch)
}
