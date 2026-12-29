package eu.kanade.tachiyomi.data.comments

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import java.io.IOException

internal class CommentsQuestion(val host: String, val path: String, val body: String)

/**
 * Answers on the test's own clock, without sockets or threads, like the FakeScoresServer: once the test's scheduler
 * has nothing left to do, every answer that was not held back has arrived.
 *
 * @param answer code and body, or [NO_CONNECTION]. It may wait: that holds back this answer and nothing else.
 */
internal class FakeCommentsServer(
    dispatcher: CoroutineDispatcher,
    private val answer: suspend (CommentsQuestion) -> Pair<Int, String>,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    /** In the order they were sent. */
    val questions = mutableListOf<CommentsQuestion>()

    val client: OkHttpClient = object : OkHttpClient() {
        override fun newCall(request: Request): Call = VirtualCall(super.newCall(request))
    }

    private inner class VirtualCall(private val call: Call) : Call by call {
        private var job: Job? = null
        private var isStopped = false

        override fun enqueue(responseCallback: Callback) {
            val body = Buffer().also { request().body?.writeTo(it) }.readUtf8()
            val question = CommentsQuestion(request().url.host, request().url.encodedPath, body)
            questions += question
            job = scope.launch {
                val (code, text) = answer(question)
                if (code == NO_CONNECTION) {
                    responseCallback.onFailure(this@VirtualCall, IOException("No connection"))
                    return@launch
                }
                responseCallback.onResponse(
                    this@VirtualCall,
                    Response.Builder()
                        .request(request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(code)
                        .message("")
                        .body(text.toResponseBody("application/json".toMediaType()))
                        .build(),
                )
            }
        }

        override fun cancel() {
            isStopped = true
            job?.cancel()
        }

        override fun isCanceled(): Boolean = isStopped
    }

    companion object {
        const val NO_CONNECTION = -1
    }
}
