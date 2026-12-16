package com.videoroom.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.Closeable
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class RoomServerTest {
    @get:Rule val temp = TemporaryFolder.builder().assureDeletion().build()

    private val bytes = ByteArray(1024) { (it % 251).toByte() }
    private fun media(id: String, content: ByteArray = bytes, mimeType: String = MP4_MIME_TYPE,
                      beforeRead: () -> Unit = {}) = object : HostedMedia {
        private val extension = if (mimeType == MATROSKA_MIME_TYPE) "mkv" else "mp4"
        override val descriptor = MediaDescriptor(id, "$id.$extension", content.size.toLong(), mimeType)
        override fun readSlice(offset: Long, length: Long, out: OutputStream) {
            beforeRead()
            out.write(content, offset.toInt(), length.toInt())
        }
    }

    private inner class Fixture(port: Int) : Closeable {
        private val origin = "http://127.0.0.1:$port"
        private val http = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).callTimeout(5, TimeUnit.SECONDS).build()
        private val sockets = mutableListOf<Guest>()

        fun join(room: String = "test-room") = Guest(room).also { sockets += it }

        fun checkMedia(path: String, expectedCode: Int, expected: ByteArray? = null,
                       range: String? = null, contentRange: String? = null, headLength: Long? = null,
                       mimeType: String? = null) {
            val request = Request.Builder().url(origin + path).apply {
                if (range != null) header("Range", range)
                if (headLength != null) head()
            }.build()
            http.newCall(request).execute().use { response ->
                assertEquals(expectedCode, response.code)
                assertEquals(contentRange, response.header("Content-Range"))
                if (mimeType != null) assertEquals(mimeType, response.header("Content-Type"))
                if (expected != null) {
                    assertEquals(expected.size.toString(), response.header("Content-Length"))
                    assertEquals("bytes", response.header("Accept-Ranges"))
                    assertArrayEquals(expected, response.body!!.bytes())
                }
                if (headLength != null) {
                    assertEquals(headLength.toString(), response.header("Content-Length"))
                    assertEquals("bytes", response.header("Accept-Ranges"))
                    assertEquals(0, response.body!!.bytes().size)
                }
            }
        }

        inner class Guest(room: String) : Closeable {
            private val queue = LinkedBlockingQueue<Result<WireMessage>>()
            private val socket = http.newWebSocket(Request.Builder().url(origin + WS_PATH).build(), object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
                    webSocket.send(RoomWire.encode(WireMessage(MessageType.JOIN, roomId = room)))
                }
                override fun onMessage(webSocket: WebSocket, text: String) { queue.offer(runCatching { RoomWire.decode(text) }) }
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: okhttp3.Response?) { queue.offer(Result.failure(t)) }
                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { queue.offer(Result.failure(IllegalStateException("Socket closed ($code)"))) }
            })

            fun next(): WireMessage = queue.poll(4, TimeUnit.SECONDS)?.getOrThrow() ?: error("Server sent no message")
            fun await(type: MessageType): WireMessage {
                repeat(16) { val message = next(); if (message.type == type) return message }
                error("Did not receive $type")
            }
            fun ping() { assertTrue(socket.send(RoomWire.encode(WireMessage(MessageType.PING, roomId = "test-room", clientTimeMs = 812)))) }
            fun comment(text: String, kind: CommentKind = CommentKind.CHAT, contentId: String = "first",
                        generation: Long = 1, positionMs: Long = 0, requestId: String? = null) {
                assertTrue(socket.send(RoomWire.encode(WireMessage(MessageType.COMMENT_SEND, roomId = "test-room", text = text,
                    commentKind = kind, contentId = contentId, sourceGeneration = generation, positionMs = positionMs, commentRequestId = requestId,
                    comment = RoomComment("forged-id", 500, "host", "伪造房主", "forged", kind, 0)))))
            }
            fun disconnect() { socket.cancel() }
            override fun close() { socket.close(1000, null) }
        }

        override fun close() {
            sockets.forEach { it.close() }
            http.dispatcher.cancelAll()
            http.connectionPool.evictAll()
            http.dispatcher.executorService.shutdownNow()
        }
    }

    @Test(timeout = 25_000) fun chatAndDanmakuBroadcastWithTrustedIdentityAndFreshReconnectSnapshot() = runBlocking {
        val now = java.util.concurrent.atomic.AtomicLong(10_000)
        val server = RoomServer("test-room", "Test room", media("first"), now::get)
        val port = server.start("127.0.0.1", preferredPort = 0)
        try {
            Fixture(port).use { fixture ->
                val one = fixture.join()
                assertEquals(MessageType.ROOM_SNAPSHOT, one.next().type)
                one.comment("  大家好 🎬  ", requestId = "first-request")
                val acknowledged = one.await(MessageType.COMMENT_POSTED)
                assertEquals("first-request", acknowledged.commentRequestId)
                val sent = acknowledged.comment!!
                assertEquals("大家好 🎬", sent.text)
                assertTrue(sent.senderId.startsWith("viewer-"))
                assertEquals("观众1", sent.senderName)
                assertNotEquals("forged-id", sent.id)
                assertEquals(1L, sent.sequence)
                assertEquals(listOf(sent), server.conversation.value.chat)

                val two = fixture.join()
                val secondSnapshot = two.next()
                assertEquals(listOf(sent), secondSnapshot.chatHistory)
                two.comment("我也加入了", requestId = "second-request")
                val broadcast = one.await(MessageType.COMMENT_POSTED)
                assertEquals(null, broadcast.commentRequestId)
                val second = broadcast.comment!!
                val response = two.await(MessageType.COMMENT_POSTED)
                assertEquals("second-request", response.commentRequestId)
                assertEquals(second, response.comment)
                assertNotEquals(sent.senderId, second.senderId)
                assertEquals("观众2", second.senderName)

                now.addAndGet(500)
                server.publish(true, 5_000)
                one.await(MessageType.PLAYBACK_STATE)
                two.await(MessageType.PLAYBACK_STATE)
                one.comment("精彩", CommentKind.DANMAKU, positionMs = 5_000)
                val danmaku = one.await(MessageType.COMMENT_POSTED).comment!!
                assertEquals(danmaku, two.await(MessageType.COMMENT_POSTED).comment)
                assertEquals("first", danmaku.contentId)
                assertEquals(1L, danmaku.sourceGeneration)
                assertEquals(5_000L, danmaku.positionMs)
                assertEquals(listOf(danmaku), server.conversation.value.danmaku)

                assertEquals(null, server.sendHostComment("来自房主", CommentKind.CHAT, 5_000))
                val host = one.await(MessageType.COMMENT_POSTED).comment!!
                assertEquals(host, two.await(MessageType.COMMENT_POSTED).comment)
                assertEquals("host", host.senderId)
                assertEquals("房主", host.senderName)

                one.close()
                withTimeout(4_000) { while (server.viewerCount.value != 1) delay(20) }
                val rejoined = fixture.join()
                val fresh = rejoined.next()
                assertEquals(listOf(sent, second, host), fresh.chatHistory)
                assertEquals(listOf(danmaku), fresh.danmakuHistory)
                assertNotEquals(secondSnapshot.mediaPath, fresh.mediaPath)

                server.replaceMedia(media("next"))
                val switched = rejoined.await(MessageType.SOURCE_CHANGED)
                assertTrue(switched.danmakuHistory.isEmpty())
                assertEquals(fresh.chatHistory, switched.chatHistory)
                assertEquals(2L, switched.sourceGeneration)
                val late = fixture.join().next()
                assertEquals("next", late.source?.contentId)
                assertTrue(late.danmakuHistory.isEmpty())
                assertEquals(fresh.chatHistory, late.chatHistory)
                server.stop()
                assertTrue(server.conversation.value.chat.isEmpty())
                assertTrue(server.conversation.value.danmaku.isEmpty())
            }
        } finally { server.stop() }
    }


    @Test(timeout = 15_000) fun streamsRealMatroskaAndRestoresPlaybackAfterReconnect() = runBlocking {
        val sample = temp.newFile("alpha04-multitrack.mkv")
        val expected = requireNotNull(javaClass.getResourceAsStream("/fixtures/${sample.name}")).use { it.readBytes() }
        sample.writeBytes(expected)
        val source = object : HostedMedia {
            override val descriptor = MediaDescriptor("test-mkv", sample.name, sample.length(), MATROSKA_MIME_TYPE)
            override fun readSlice(offset: Long, length: Long, out: OutputStream) {
                RandomAccessFile(sample, "r").use { input ->
                    input.seek(offset)
                    val buffer = ByteArray(64 * 1024)
                    var remaining = length
                    while (remaining > 0) {
                        val count = minOf(remaining, buffer.size.toLong()).toInt()
                        input.readFully(buffer, 0, count)
                        out.write(buffer, 0, count)
                        remaining -= count
                    }
                }
            }
        }
        val server = RoomServer("test-room", "Test room", source) { System.nanoTime() / 1_000_000 }
        val port = server.start("127.0.0.1", preferredPort = 0)
        try {
            Fixture(port).use { fixture ->
                val guest = fixture.join()
                val snapshot = guest.next()
                val timeline = ViewerTimeline("test-room")
                assertNull(timeline.accept(snapshot.copy(source = snapshot.source?.copy(mimeType = "text/html")), 0))
                val playback = requireNotNull(timeline.accept(snapshot, 1))
                assertEquals(source.descriptor, playback.source)
                val path = requireNotNull(playback.mediaPath)
                val other = fixture.join()
                val otherPath = requireNotNull(other.next().mediaPath)
                assertNotEquals(path, otherPath)

                fixture.checkMedia(path, 200, expected, mimeType = MATROSKA_MIME_TYPE)
                fixture.checkMedia(path, 200, headLength = sample.length(), mimeType = MATROSKA_MIME_TYPE)
                val offset = 65_530
                val end = 65_553
                fixture.checkMedia(path, 206, expected.copyOfRange(offset, end + 1), "bytes=$offset-$end",
                    "bytes $offset-$end/${expected.size}", mimeType = MATROSKA_MIME_TYPE)

                server.publish(false, 4_200, discontinuity = true)
                val seek = requireNotNull(timeline.accept(guest.await(MessageType.PLAYBACK_STATE), 2))
                assertEquals(4_200L, seek.anchor.positionMs)
                assertFalse(seek.anchor.playing)
                assertEquals(seek.anchor, other.await(MessageType.PLAYBACK_STATE).playback)
                guest.disconnect()
                withTimeout(4_000) { while (server.viewerCount.value != 1) delay(20) }
                fixture.checkMedia(path, 404)
                val tail = expected.size - 29
                fixture.checkMedia(otherPath, 206, expected.copyOfRange(tail, expected.size), "bytes=-29",
                    "bytes $tail-${expected.lastIndex}/${expected.size}", mimeType = MATROSKA_MIME_TYPE)
                val rejoined = requireNotNull(ViewerTimeline("test-room").accept(fixture.join().next(), 3))
                assertEquals(playback.source, rejoined.source)
                assertEquals(playback.generation, rejoined.generation)
                assertEquals(seek.anchor, rejoined.anchor)
                assertNotEquals(path, rejoined.mediaPath)
                fixture.checkMedia(requireNotNull(rejoined.mediaPath), 206, expected.copyOfRange(0, 16),
                    "bytes=0-15", "bytes 0-15/${expected.size}", mimeType = MATROSKA_MIME_TYPE)
                fixture.checkMedia(otherPath, 200, headLength = sample.length(), mimeType = MATROSKA_MIME_TYPE)
            }
        } finally { server.stop() }
    }

    @Test(timeout = 25_000) fun fullMessageHistoryArrivesOverTheRoomWebSocket() = runBlocking {
        val now = java.util.concurrent.atomic.AtomicLong(10_000)
        val server = RoomServer("test-room", "Test room", media("first"), now::get)
        val port = server.start("127.0.0.1", preferredPort = 0)
        try {
            repeat(MAX_CHAT_HISTORY + 1) {
                assertEquals(null, server.sendHostComment("中".repeat(MAX_CHAT_LENGTH), CommentKind.CHAT, 0))
                now.addAndGet(500)
            }
            repeat(MAX_DANMAKU_HISTORY + 1) {
                assertEquals(null, server.sendHostComment("中".repeat(MAX_DANMAKU_LENGTH), CommentKind.DANMAKU, 0))
                now.addAndGet(500)
            }
            Fixture(port).use { fixture ->
                val snapshot = fixture.join().next()
                assertEquals(MessageType.ROOM_SNAPSHOT, snapshot.type)
                assertEquals(MAX_CHAT_HISTORY, snapshot.chatHistory.size)
                assertEquals(MAX_DANMAKU_HISTORY, snapshot.danmakuHistory.size)
                assertEquals(2L, snapshot.chatHistory.first().sequence)
                assertTrue(RoomWire.encode(snapshot).toByteArray(Charsets.UTF_8).size < MAX_ROOM_MESSAGE_BYTES)
            }
        } finally { server.stop() }
    }

    @Test(timeout = 25_000) fun invalidCommentsAndRateLimitDoNotCloseSocketOrChangePlayback() = runBlocking {
        val now = java.util.concurrent.atomic.AtomicLong(10_000)
        val server = RoomServer("test-room", "Test room", media("first"), now::get)
        val port = server.start("127.0.0.1", preferredPort = 0)
        try {
            Fixture(port).use { fixture ->
                val guest = fixture.join()
                val snapshot = guest.next()
                guest.comment("x".repeat(MAX_CHAT_LENGTH + 1))
                assertTrue(guest.await(MessageType.COMMENT_REJECTED).error!!.contains("最多"))
                guest.comment("合法消息")
                assertEquals("合法消息", guest.await(MessageType.COMMENT_POSTED).comment?.text)
                guest.comment("太快", requestId = "rate-limited-request")
                val rejected = guest.await(MessageType.COMMENT_REJECTED)
                assertTrue(rejected.error!!.contains("太快"))
                assertEquals("rate-limited-request", rejected.commentRequestId)
                now.addAndGet(500)
                guest.comment("过期弹幕", CommentKind.DANMAKU, contentId = "wrong")
                assertTrue(guest.await(MessageType.COMMENT_REJECTED).error!!.contains("切换"))
                guest.comment("错误代次", CommentKind.DANMAKU, generation = 2)
                assertTrue(guest.await(MessageType.COMMENT_REJECTED).error!!.contains("切换"))
                guest.comment("超前弹幕", CommentKind.DANMAKU, positionMs = 90_000)
                assertTrue(guest.await(MessageType.COMMENT_REJECTED).error!!.contains("不同步"))
                guest.comment("负时间", CommentKind.DANMAKU, positionMs = -1)
                assertTrue(guest.await(MessageType.COMMENT_REJECTED).error!!.contains("时间无效"))
                guest.comment("正确弹幕", CommentKind.DANMAKU, positionMs = 0)
                assertEquals("正确弹幕", guest.await(MessageType.COMMENT_POSTED).comment?.text)
                guest.ping()
                assertEquals(MessageType.PONG, guest.await(MessageType.PONG).type)
                val late = fixture.join().next()
                assertEquals(snapshot.stateVersion, late.stateVersion)
                assertEquals(snapshot.playback, late.playback)
                assertEquals(1, late.chatHistory.size)
                assertEquals(1, late.danmakuHistory.size)
                assertTrue(server.sendHostComment("bad\ntext", CommentKind.CHAT, 0) != null)
                assertEquals(null, server.sendHostComment("房主消息", CommentKind.CHAT, 0))
                assertTrue(server.sendHostComment("房主太快", CommentKind.CHAT, 0)!!.contains("太快"))
            }
        } finally { server.stop() }
    }

    @Test(timeout = 25_000) fun authorizedRangesAndFreshSnapshotAfterReconnect() = runBlocking {
        val server = RoomServer("test-room", "Test room", media("first")) { System.nanoTime() / 1_000_000 }
        val port = server.start("127.0.0.1", preferredPort = 0)
        try {
            Fixture(port).use { fixture ->
                fixture.checkMedia("/s/${"0".repeat(32)}", 404)
                val guest = fixture.join()
                val snapshot = guest.next()
                assertEquals(MessageType.ROOM_SNAPSHOT, snapshot.type)
                assertEquals("first", snapshot.source?.contentId)
                assertFalse(snapshot.playback!!.playing)
                val route = requireNotNull(snapshot.mediaPath)
                fixture.checkMedia(route, 200, bytes, mimeType = MP4_MIME_TYPE)
                fixture.checkMedia(route, 200, headLength = bytes.size.toLong())
                fixture.checkMedia(route, 206, bytes.copyOfRange(100, 110), "bytes=100-109", "bytes 100-109/1024")
                fixture.checkMedia(route, 206, bytes.copyOfRange(1000, 1024), "bytes=1000-", "bytes 1000-1023/1024")
                fixture.checkMedia(route, 206, bytes.copyOfRange(1019, 1024), "bytes=-5", "bytes 1019-1023/1024")
                fixture.checkMedia(route, 416, range = "bytes=1024-", contentRange = "bytes */1024")
                guest.ping()
                val pong = guest.await(MessageType.PONG)
                assertEquals(812L, pong.clientTimeMs)
                assertNotNull(pong.hostReceivedMs)
                assertTrue(pong.hostSentMs!! >= pong.hostReceivedMs!!)

                server.publish(true, 345, speed = 0.25, discontinuity = true, operationId = "seek-1")
                server.publish(false, 999, operationId = "seek-1")
                val play = guest.await(MessageType.PLAYBACK_STATE)
                assertEquals(345L, play.playback?.positionMs)
                assertEquals(1L, play.playback?.seekSerial)
                server.publish(false, 350)
                val pause = guest.await(MessageType.PLAYBACK_STATE)
                assertFalse(pause.playback!!.playing)
                assertEquals(350L, pause.playback.positionMs)
                assertEquals(snapshot.stateVersion!! + 2, pause.stateVersion)
                guest.close()
                withTimeout(4_000) { while (server.viewerCount.value != 0) delay(20) }
                fixture.checkMedia(route, 404)

                val latestBytes = bytes.reversedArray()
                server.replaceMedia(media("intermediate"))
                server.replaceMedia(media("latest", latestBytes))
                server.publish(true, 12_345, speed = 1.25, discontinuity = true)
                val rejoined = fixture.join()
                val latest = rejoined.next()
                assertEquals(MessageType.ROOM_SNAPSHOT, latest.type)
                assertEquals("latest", latest.source?.contentId)
                assertEquals(3L, latest.sourceGeneration)
                assertEquals(pause.stateVersion!! + 3, latest.stateVersion)
                val anchor = requireNotNull(latest.playback)
                assertTrue(anchor.playing)
                assertEquals(12_345L, anchor.positionMs)
                assertEquals(1.25, anchor.speed, 0.0)
                assertEquals(1L, anchor.seekSerial)
                val latestRoute = requireNotNull(latest.mediaPath)
                assertNotEquals(route, latestRoute)
                fixture.checkMedia(latestRoute, 206, latestBytes.copyOfRange(0, 4), "bytes=0-3", "bytes 0-3/1024")
                server.replaceMedia(media("while-connected"))
                val changed = rejoined.await(MessageType.SOURCE_CHANGED)
                assertEquals(4L, changed.sourceGeneration)
                assertEquals("while-connected", changed.source?.contentId)
                fixture.checkMedia(latestRoute, 404)
                fixture.checkMedia(requireNotNull(changed.mediaPath), 206, bytes.copyOfRange(0, 3), "bytes=0-2", "bytes 0-2/1024")
                server.stop()
                assertEquals(MessageType.ROOM_CLOSED, rejoined.await(MessageType.ROOM_CLOSED).type)
            }
        } finally { server.stop() }
    }

    @Test(timeout = 25_000) fun switchesBetweenLocalRangeAndDirectHlsOnOneConnection() = runBlocking {
        val server = RoomServer("test-room", "Test room", media("local")) { System.nanoTime() / 1_000_000 }
        val port = server.start("127.0.0.1", preferredPort = 0)
        try {
            Fixture(port).use { fixture ->
                val guest = fixture.join()
                val timeline = ViewerTimeline("test-room")
                val initial = requireNotNull(timeline.accept(guest.next(), 1))
                val previousPath = requireNotNull(initial.mediaPath)
                fixture.checkMedia(previousPath, 206, bytes.copyOfRange(0, 4), "bytes=0-3", "bytes 0-3/1024")

                // This address is only sent over the local room socket; the test never fetches it.
                val direct = DirectMedia("https://example.org/index?signature=x%2fy", "HLS sample", "hls",
                    "application/vnd.apple.mpegurl")
                server.replaceMedia(direct)
                val switched = guest.await(MessageType.SOURCE_CHANGED)
                assertEquals(null, timeline.accept(switched.copy(mediaPath = previousPath), 2))
                val received = requireNotNull(timeline.accept(switched, 2))
                assertEquals(2L, received.generation)
                assertEquals(direct.url, received.mediaUrl)
                assertEquals(HLS_MIME_TYPE, received.source.mimeType)
                assertEquals(null, received.mediaPath)
                fixture.checkMedia(previousPath, 404)

                server.publish(true, 12_345, discontinuity = true)
                val playing = requireNotNull(timeline.accept(guest.await(MessageType.PLAYBACK_STATE), 3))
                assertTrue(playing.anchor.playing)
                assertEquals(12_345L, playing.anchor.positionMs)
                assertEquals(direct.url, playing.mediaUrl)
                val rejoin = fixture.join()
                val rejoined = requireNotNull(ViewerTimeline("test-room").accept(rejoin.next(), 4))
                assertEquals(playing.anchor, rejoined.anchor)
                assertEquals(direct.url, rejoined.mediaUrl)

                server.replaceMedia(media("back-to-local"))
                val back = requireNotNull(timeline.accept(guest.await(MessageType.SOURCE_CHANGED), 5))
                assertEquals(3L, back.generation)
                assertEquals(null, back.mediaUrl)
                val newPath = requireNotNull(back.mediaPath)
                assertNotEquals(previousPath, newPath)
                fixture.checkMedia(newPath, 206, bytes.copyOfRange(3, 7), "bytes=3-6", "bytes 3-6/1024")
            }
        } finally { server.stop() }
    }

    @Test(timeout = 25_000) fun fourConcurrentReadersAndAnAbruptDisconnectDoNotInterruptOthers() = runBlocking {
        val activeReads = CountDownLatch(MAX_VIEWERS)
        val source = media("first") {
            activeReads.countDown()
            check(activeReads.await(3, TimeUnit.SECONDS)) { "All viewer Range reads must overlap" }
        }
        val server = RoomServer("test-room", "Test room", source) { System.nanoTime() / 1_000_000 }
        val port = server.start("127.0.0.1", preferredPort = 0)
        try {
            Fixture(port).use { fixture ->
                val viewers = List(MAX_VIEWERS) { fixture.join() }
                val paths = viewers.map { viewer ->
                    val snapshot = viewer.next()
                    assertEquals(MessageType.ROOM_SNAPSHOT, snapshot.type)
                    requireNotNull(snapshot.mediaPath)
                }
                assertEquals(MAX_VIEWERS, paths.toSet().size)
                paths.mapIndexed { index, path ->
                    async(Dispatchers.IO) {
                        val start = index * 160 + 1
                        val end = start + 79
                        fixture.checkMedia(path, 206, bytes.copyOfRange(start, end + 1),
                            "bytes=$start-$end", "bytes $start-$end/${bytes.size}")
                    }
                }.awaitAll()

                viewers.last().disconnect()
                withTimeout(4_000) { while (server.viewerCount.value != MAX_VIEWERS - 1) delay(20) }
                fixture.checkMedia(paths.last(), 404)
                server.publish(true, 4_200)
                viewers.dropLast(1).zip(paths).forEach { (viewer, path) ->
                    val update = viewer.await(MessageType.PLAYBACK_STATE)
                    assertEquals(4_200L, update.playback?.positionMs)
                    assertTrue(requireNotNull(update.playback).playing)
                    fixture.checkMedia(path, 206, bytes.copyOfRange(1000, 1024), "bytes=1000-", "bytes 1000-1023/1024")
                }
            }
        } finally { server.stop() }
    }

    @Test(timeout = 20_000) fun roomIdAndViewerLimitAreEnforced() = runBlocking {
        val server = RoomServer("test-room", "Test room", media("first")) { System.nanoTime() / 1_000_000 }
        val port = server.start("127.0.0.1", preferredPort = 0)
        try {
            Fixture(port).use { fixture ->
                assertEquals(MessageType.ERROR, fixture.join("other-room").next().type)
                val tokens = (1..MAX_VIEWERS).map { fixture.join().next() }.map {
                    assertEquals(MessageType.ROOM_SNAPSHOT, it.type)
                    it.mediaPath
                }
                assertEquals(MAX_VIEWERS, tokens.toSet().size)
                assertEquals(MAX_VIEWERS, server.viewerCount.value)
                assertEquals(MessageType.ERROR, fixture.join().next().type)
            }
        } finally { server.stop() }
    }
}
