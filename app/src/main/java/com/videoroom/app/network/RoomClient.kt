package com.videoroom.app.network

import android.net.Network
import android.os.SystemClock
import com.videoroom.core.MessageType
import com.videoroom.core.CommentKind
import com.videoroom.core.MAX_ROOM_MESSAGE_BYTES
import com.videoroom.core.RoomWire
import com.videoroom.core.WS_PATH
import com.videoroom.core.WireMessage
import kotlinx.coroutines.channels.Channel
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.Closeable
import java.net.Proxy
import java.util.concurrent.TimeUnit

/** One ordered connection. The controller opens a fresh instance for each reconnect. */
class RoomClient(private val room: DiscoveredRoom, network: Network? = null) : Closeable {
    data class Arrival(val message: WireMessage, val receivedMs: Long)

    private val baseUrl = HttpUrl.Builder().scheme("http").host(room.host).port(room.port).build()
    val http: OkHttpClient = OkHttpClient.Builder().proxy(Proxy.NO_PROXY)
        .followRedirects(false).followSslRedirects(false)
        .connectTimeout(4, TimeUnit.SECONDS).readTimeout(8, TimeUnit.SECONDS)
        .pingInterval(4, TimeUnit.SECONDS)
        .apply { network?.let { socketFactory(it.socketFactory) } }
        .build()
    private val incoming = Channel<Arrival>(32)
    private var socket: WebSocket? = null

    fun connect() {
        check(socket == null)
        val request = Request.Builder().url(baseUrl.newBuilder().encodedPath(WS_PATH).build()).build()
        socket = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (!webSocket.send(RoomWire.encode(WireMessage(MessageType.JOIN, roomId = room.roomId)))) {
                    incoming.close()
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val now = SystemClock.elapsedRealtime()
                val parsed = if (text.length <= MAX_ROOM_MESSAGE_BYTES && text.toByteArray(Charsets.UTF_8).size <= MAX_ROOM_MESSAGE_BYTES) runCatching { RoomWire.decode(text) }.getOrNull() else null
                if (parsed == null || !incoming.trySend(Arrival(parsed, now)).isSuccess) {
                    incoming.close()
                    webSocket.cancel()
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                incoming.close()
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { incoming.close() }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { incoming.close() }
        })
    }

    fun ping(localTime: Long): Boolean = socket?.send(RoomWire.encode(
        WireMessage(MessageType.PING, roomId = room.roomId, clientTimeMs = localTime),
    )) == true

    fun sendComment(text: String, kind: CommentKind, contentId: String?, generation: Long, positionMs: Long, requestId: String): Boolean =
        socket?.send(RoomWire.encode(WireMessage(MessageType.COMMENT_SEND, roomId = room.roomId, text = text,
            commentKind = kind, contentId = contentId, sourceGeneration = generation, positionMs = positionMs, commentRequestId = requestId))) == true

    suspend fun receive(): Arrival? = incoming.receiveCatching().getOrNull()
    fun mediaUrl(path: String): HttpUrl = baseUrl.newBuilder().encodedPath(path).build()

    override fun close() {
        incoming.cancel()
        socket?.cancel()
        socket = null
        http.dispatcher.cancelAll()
        http.connectionPool.evictAll()
        http.dispatcher.executorService.shutdown()
    }
}
