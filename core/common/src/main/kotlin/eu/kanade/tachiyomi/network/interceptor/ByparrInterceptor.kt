package eu.kanade.tachiyomi.network.interceptor

import eu.kanade.tachiyomi.network.ByparrClient
import eu.kanade.tachiyomi.network.ByparrException
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.Interceptor
import okhttp3.OkHttpClient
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

    private class SolverPause(val since: Long, val nanos: Long)

    // The hosts the solver failed for
    private val solverPauses = ConcurrentHashMap<String, SolverPause>()

    fun usesByparr(host: String): Boolean = solverPauses.containsKey(host)

    override fun intercept(chain: Interceptor.Chain): Response {
        if (chain.call().tag(WithoutByparr::class) != null) return chain.proceed(chain.request())
        val request = chain.request()
        val followingInterceptors = followingInterceptors(chain)
        if (followingInterceptors == null || !byparr.isConfigured || !byparr.supports(request)) {
            return chain.proceed(request)
        }

        val host = request.url.host
        val skipSolver = solverPauses[host]?.isOver() == false
        val attempt = request.newBuilder().tag(ByparrAttempt::class, ByparrAttempt(skipSolver)).build()

        val challenged = try {
            val response = chain.proceed(attempt)
            if (!response.isCloudflareChallenge()) {
                // The site opens again without Byparr
                if (!skipSolver) solverPauses.remove(host)
                return response
            }
            if (response.isAfterForm()) return response
            val challenged = response.challengedRequest() ?: return response
            response.close()
            challenged
        } catch (e: IOException) {
            (e.cause as? CloudflareBypassException)?.challenged ?: throw e
        }
        if (!skipSolver) pauseSolver(host)

        var isSent = false
        return try {
            ByparrChain(chain, followingInterceptors, request) {
                // An interceptor may send others too, like for a token. Those were not blocked, so they are refused, and
                // what goes to Byparr is the challenged request itself, once.
                if (isSent || !byparr.isSameOperation(it, challenged)) throw ByparrException(ByparrClient.UNSUPPORTED)
                isSent = true
                byparr.fetch(challenged) { chain.call().isCanceled() }
            }.proceed(request)
        } catch (e: ByparrException) {
            // Without Byparr the solver is all there is, so it gets its turn again soon
            solverPauses.computeIfPresent(host) { _, pause -> SolverPause(pause.since, FIRST_PAUSE_NANOS) }
            throw IOException("${failureMessage()} (Byparr: ${e.message})", e)
        }
    }

    private fun SolverPause.isOver() = nanoTime() - since >= nanos

    /** Each time the solver fails again the next pause is longer, as trying it keeps the user waiting. */
    private fun pauseSolver(host: String) {
        solverPauses.compute(host) { _, last ->
            when {
                last == null -> SolverPause(nanoTime(), FIRST_PAUSE_NANOS)
                // Several requests at once count as one failure
                !last.isOver() -> last
                else -> SolverPause(nanoTime(), minOf(last.nanos * 2, LONGEST_PAUSE_NANOS))
            }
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
        val FIRST_PAUSE_NANOS = TimeUnit.MINUTES.toNanos(30)
        val LONGEST_PAUSE_NANOS = TimeUnit.DAYS.toNanos(1)
    }
}

/**
 * This client of a source for calls that Byparr must never get, like a tracker's. The source's login stays.
 */
fun OkHttpClient.withoutByparr(): OkHttpClient =
    newBuilder().apply { interceptors().removeAll { it is ByparrInterceptor } }.build()

/**
 * Runs [block], whose calls Byparr never gets, also those an extension makes with its own client. That client comes
 * from the app's source client and so has [WithoutByparr] as its listener.
 */
suspend fun <T> withoutByparr(block: suspend () -> T): T =
    withContext(startsWithoutByparr.asContextElement(true)) { block() }

private val startsWithoutByparr = ThreadLocal<Boolean>()

/**
 * Tags the calls that start inside [withoutByparr] with itself. A call starts on the thread of the coroutine that makes
 * it, before any interceptor runs on another one.
 */
internal object WithoutByparr : EventListener() {
    override fun callStart(call: Call) {
        if (startsWithoutByparr.get() == true) call.tag(WithoutByparr::class) { this }
    }
}

/**
 * Tag of a request that goes to Byparr when its challenge can't be solved.
 */
internal class ByparrAttempt(private val skipSolver: Boolean) {

    /**
     * Whether the solver should return the challenge instead of solving it and sending the request again.
     */
    fun returnsChallenge(response: Response) =
        response.isAfterForm() || (skipSolver && response.challengedRequest() != null)
}

/**
 * Whether the site took a form and answered with a redirect to this response. Sending it again would repeat the form.
 */
private fun Response.isAfterForm() = priorResponse != null && exchanges().last().request.method != "GET"

/**
 * The request that led to this challenge, before any redirects. Null when a network interceptor or an authenticator
 * sent the site a login or something else than that request, as Byparr then can't take its place.
 */
internal fun Response.challengedRequest(): Request? {
    val sent = exchanges().map { it.networkResponse?.request ?: return null }
    if (sent.any { it.header("Authorization") != null }) return null
    return exchanges().last().request.takeIf {
        it.method == sent.last().method && it.url == sent.last().url && it.body === sent.last().body
    }
}

private fun Response.exchanges(): List<Response> = generateSequence(this) { it.priorResponse }.toList()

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
