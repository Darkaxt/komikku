// AM (DISCORD) -->

// Original library from https://github.com/dead8309/KizzyRPC (Thank you)
// Thank you to the 最高 man for the refactored and simplified code
// https://github.com/saikou-app/saikou
package eu.kanade.tachiyomi.data.connections.discord

import exh.log.xLogE
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import timber.log.Timber
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext

sealed interface DiscordWebSocket : CoroutineScope {
    suspend fun sendActivity(presence: Presence)
    fun close()
}

open class DiscordWebSocketImpl(
    private val token: String,
) : DiscordWebSocket {

    private val json = Json {
        encodeDefaults = true
        allowStructuredMapKeys = true
        ignoreUnknownKeys = true
    }

    companion object {
        private const val TAG = "DiscordWebSocket"

        // KMK -->
        private const val FIRST_RECONNECT_DELAY = 1_000L
        private const val LONGEST_RECONNECT_DELAY = 60_000L
        // KMK <--

        private val client = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    private val request = Request.Builder()
        .url("wss://gateway.discord.gg/?encoding=json&v=10")
        .build()

    // KMK -->
    override val coroutineContext: CoroutineContext = SupervisorJob() + Dispatchers.IO

    // Guards everything below, as the socket calls back on its own threads
    private val lock = Any()
    private var webSocket: WebSocket? = null
    private var ready = false
    private var closed = false
    private var reconnectDelay = FIRST_RECONNECT_DELAY
    private var heartbeat: Job? = null

    /** What to show, which has to be sent again after each reconnect */
    private var latestPresence: Presence? = null

    init {
        connect()
    }

    private fun connect() = synchronized(lock) {
        if (!closed) webSocket = client.newWebSocket(request, Listener())
    }

    private fun disconnected() {
        ready = false
        heartbeat?.cancel()
    }

    private fun sendIdentify() {
        val response = Identity.Response(
            op = 2,
            d = Identity(
                token = token,
                properties = Identity.Properties(
                    os = "windows",
                    browser = "Chrome",
                    device = "disco",
                ),
                compress = false,
                intents = 0,
            ),
        )
        webSocket?.send(json.encodeToString(response))
    }

    @Suppress("MagicNumber")
    override fun close() = synchronized(lock) {
        Timber.tag(TAG).i("Closing Discord WebSocket, sending offline status")
        closed = true
        latestPresence = null
        disconnected()
        webSocket?.send(
            json.encodeToString(
                Presence.Response(
                    op = OpCode.DISPATCH.value.toLong(),
                    d = Presence(status = "offline"),
                ),
            ),
        )
        webSocket?.close(4000, "Interrupt")
        cancel()
    }

    override suspend fun sendActivity(presence: Presence) = synchronized(lock) {
        if (closed) return@synchronized
        latestPresence = presence
        if (ready) sendLatestPresence()
    }

    private fun sendLatestPresence() {
        val presence = latestPresence ?: return
        Timber.tag(TAG).i("Sending ${OpCode.PRESENCE_UPDATE}")
        val response = Presence.Response(
            op = OpCode.PRESENCE_UPDATE.value.toLong(),
            d = presence,
        )
        val message = json.encodeToString(response)
        Timber.tag(TAG).d("Sending message: $message")
        val rtn = webSocket?.send(message)
        if (rtn != true) xLogE("Failed to send ${OpCode.PRESENCE_UPDATE}")
    }

    inner class Listener : WebSocketListener() {
        private var seq: Int? = null
        private var heartbeatInterval: Long? = null

        /** Whether [socket] is the one in use. An older one may still have something to say. */
        private fun isCurrent(socket: WebSocket) = !closed && socket === webSocket

        private fun sendHeartBeat(socket: WebSocket, sendIdentify: Boolean) {
            heartbeat?.cancel()
            heartbeat = launch {
                delay(heartbeatInterval!!)
                socket.send("{\"op\":1, \"d\":$seq}")
            }
            if (sendIdentify) sendIdentify()
        }

        @Suppress("MagicNumber")
        override fun onMessage(webSocket: WebSocket, text: String) = synchronized(lock) {
            if (!isCurrent(webSocket)) return@synchronized
            Timber.tag(TAG).d("Message received : $text")

            val map = json.decodeFromString<Res>(text)
            seq = map.s

            when (map.op) {
                OpCode.HELLO.value -> {
                    heartbeatInterval = map.d.jsonObject["heartbeat_interval"]!!.jsonPrimitive.long
                    sendHeartBeat(webSocket, true)
                }
                OpCode.DISPATCH.value -> if (map.t == "READY") {
                    ready = true
                    reconnectDelay = FIRST_RECONNECT_DELAY
                    sendLatestPresence()
                }
                OpCode.HEARTBEAT.value -> {
                    heartbeat?.cancel()
                    webSocket.send("{\"op\":1, \"d\":$seq}")
                }

                OpCode.HEARTBEAT_ACK.value -> sendHeartBeat(webSocket, false)
                OpCode.RECONNECT.value -> webSocket.close(400, "Reconnect")
                OpCode.INVALID_SESSION.value -> sendHeartBeat(webSocket, true)
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = synchronized(lock) {
            if (isCurrent(webSocket)) disconnected()
        }

        @Suppress("MagicNumber")
        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            Timber.tag(TAG).i("Server Closed : $code $reason")
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = synchronized(lock) {
            Timber.tag(TAG).e("Failure : ${t.message}")
            if (!isCurrent(webSocket)) return@synchronized
            disconnected()
            // Without a network this fails at once, so trying again right away would never let the device rest
            val pause = reconnectDelay
            reconnectDelay = minOf(pause * 2, LONGEST_RECONNECT_DELAY)
            launch {
                delay(pause)
                connect()
            }
        }
    }
    // KMK <--
}
// <-- AM (DISCORD)
