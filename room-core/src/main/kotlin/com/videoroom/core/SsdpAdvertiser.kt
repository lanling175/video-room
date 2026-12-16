package com.videoroom.core

import java.io.Closeable
import java.io.IOException
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.util.Locale
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.TimeUnit

/** Advertises only the explicitly enabled renderer, on its selected LAN interface. */
class SsdpAdvertiser(private val description: DlnaUpnp.Description) : Closeable {
    private val group = InetSocketAddress(DlnaUpnp.literalAddress("239.255.255.250"), PORT)
    private val udn = description.uuid
    private val location = "${description.baseUrl}/upnp/description.xml"
    private val targets = listOf("upnp:rootdevice", udn, DlnaUpnp.DEVICE, DlnaUpnp.AV_TRANSPORT,
        DlnaUpnp.CONNECTION_MANAGER, DlnaUpnp.RENDERING_CONTROL)
    private var session: Session? = null

    private class Session(val socket: MulticastSocket, val work: ScheduledThreadPoolExecutor)

    @Synchronized
    fun start() {
        check(session == null && udn.startsWith("uuid:") && udn.none(Char::isISOControl))
        val local = DlnaUpnp.literalAddress(description.host)
        require(local is Inet4Address && description.port in 1..65535)
        val iface = NetworkInterface.getByInetAddress(local) ?: error("找不到投屏网络接口")
        val prefix = iface.interfaceAddresses.firstOrNull { it.address == local }?.networkPrefixLength?.toInt()
            ?: error("无法识别投屏网络网段")
        val socket = MulticastSocket(null)
        val work = ScheduledThreadPoolExecutor(2) { job -> Thread(job, "VideoRoom-SSDP").apply { isDaemon = true } }
        try {
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(PORT))
            socket.networkInterface = iface
            socket.timeToLive = 2
            socket.joinGroup(group, iface)
            announce(socket, true)
            session = Session(socket, work)
            work.execute { receive(socket, work, local, prefix) }
            work.scheduleWithFixedDelay({ runCatching { announce(socket, true) } }, 120, 120, TimeUnit.SECONDS)
        } catch (failure: Exception) {
            session = null
            socket.close()
            work.shutdownNow()
            throw failure
        }
    }

    private fun receive(socket: MulticastSocket, work: ScheduledThreadPoolExecutor, local: Inet4Address, prefix: Int) {
        val buffer = ByteArray(MAX_PACKET + 1)
        val packet = DatagramPacket(buffer, buffer.size)
        var windowStart = System.nanoTime()
        var accepted = 0
        while (!socket.isClosed) {
            packet.length = buffer.size
            try { socket.receive(packet) } catch (_: IOException) { return }
            val peer = packet.address
            if (packet.length > MAX_PACKET || packet.port == 0 || peer !is Inet4Address ||
                peer.isAnyLocalAddress || peer.isMulticastAddress || peer.isLoopbackAddress != local.isLoopbackAddress ||
                !DlnaControlServer.sameSubnet(local, peer, prefix)) continue
            val now = System.nanoTime()
            if (now - windowStart >= TimeUnit.SECONDS.toNanos(1)) { windowStart = now; accepted = 0 }
            if (accepted >= 8 || work.queue.size >= 25) continue
            val request = parseSearch(String(buffer, 0, packet.length, Charsets.US_ASCII), description.host) ?: continue
            val answers = if (request.target.equals("ssdp:all", true)) targets
                else listOf(targets.firstOrNull { it.equals(request.target, true) } ?: continue)
            accepted++
            val recipient = InetSocketAddress(peer, packet.port)
            val delayMs = ThreadLocalRandom.current().nextLong(1, request.waitMs + 1)
            runCatching {
                work.schedule({
                    runCatching {
                        for (target in answers) send(socket, response(target, udn, location), recipient)
                    }
                }, delayMs, TimeUnit.MILLISECONDS)
            }
        }
    }

    private fun announce(socket: MulticastSocket, alive: Boolean) {
        for (target in targets) {
            val headers = mutableListOf("NOTIFY * HTTP/1.1", "HOST: 239.255.255.250:$PORT", "NT: $target",
                "NTS: ssdp:${if (alive) "alive" else "byebye"}", "USN: ${usn(udn, target)}")
            if (alive) headers += listOf("CACHE-CONTROL: max-age=$MAX_AGE", "LOCATION: $location", "SERVER: $SERVER")
            send(socket, headers.joinToString("\r\n", postfix = "\r\n\r\n"), group)
        }
    }

    @Synchronized
    override fun close() {
        val current = session ?: return
        session = null
        current.work.shutdownNow()
        try { runCatching { announce(current.socket, false) } } finally { current.socket.close() }
    }

    internal companion object {
        private const val PORT = 1900
        private const val MAX_PACKET = 2048
        private const val MAX_AGE = 180
        private const val SERVER = "Android/1.0 UPnP/1.0 VideoRoom/0.1"

        data class Search(val target: String, val waitMs: Long)

        fun parseSearch(text: String, host: String): Search? {
            if (text.length > MAX_PACKET || text.any { it !in ' '..'~' && it !in "\r\n\t" }) return null
            val lines = text.trimEnd('\r', '\n').split('\n').map { it.trimEnd('\r') }
            if (!lines.firstOrNull().equals("M-SEARCH * HTTP/1.1", true)) return null
            val headers = mutableMapOf<String, String>()
            for (line in lines.drop(1)) {
                val colon = line.indexOf(':')
                if (colon <= 0 || line.first().isWhitespace()) return null
                val key = line.substring(0, colon).trimEnd().lowercase(Locale.ROOT)
                if (headers.put(key, line.substring(colon + 1).trim()) != null) return null
            }
            if (headers["host"] !in setOf("239.255.255.250:$PORT", "$host:$PORT") ||
                !headers["man"].equals("\"ssdp:discover\"", true)) return null
            val target = headers["st"]?.takeIf { it.isNotEmpty() && it.length <= 128 } ?: return null
            val mx = headers["mx"]?.toIntOrNull()?.takeIf { it > 0 } ?: return null
            return Search(target, mx.coerceAtMost(3) * 1_000L)
        }

        private fun usn(uuid: String, target: String) = if (target == uuid) uuid else "$uuid::$target"

        fun response(target: String, uuid: String, location: String) = listOf(
            "HTTP/1.1 200 OK", "CACHE-CONTROL: max-age=$MAX_AGE", "EXT:", "LOCATION: $location",
            "SERVER: $SERVER", "ST: $target", "USN: ${usn(uuid, target)}",
        ).joinToString("\r\n", postfix = "\r\n\r\n")

        private fun send(socket: MulticastSocket, message: String, target: InetSocketAddress) {
            val bytes = message.toByteArray(Charsets.US_ASCII)
            socket.send(DatagramPacket(bytes, bytes.size, target))
        }
    }
}
