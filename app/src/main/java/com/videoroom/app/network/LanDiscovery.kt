package com.videoroom.app.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.videoroom.core.PROTOCOL_VERSION
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.Closeable
import java.net.Inet4Address
import java.net.NetworkInterface

private const val SERVICE_TYPE = "_vroom._tcp."
private val roomIdPattern = Regex("[0-9a-f]{32}")

data class DiscoveredRoom(val roomId: String, val name: String, val host: String, val port: Int)

/** NSD callbacks and the legacy single-resolution queue are serialized on the main looper. */
@Suppress("DEPRECATION")
class LanDiscovery(context: Context) : Closeable {
    private val nsd = context.applicationContext.getSystemService(NsdManager::class.java)
    private val connectivity = context.applicationContext.getSystemService(ConnectivityManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val _rooms = MutableStateFlow<List<DiscoveredRoom>>(emptyList())
    private val _issue = MutableStateFlow<String?>(null)
    val rooms = _rooms.asStateFlow()
    val issue = _issue.asStateFlow()
    private val found = linkedMapOf<String, NsdServiceInfo>()
    private val resolved = linkedMapOf<String, DiscoveredRoom>()
    private val pending = ArrayDeque<String>()
    private var resolving: String? = null
    private var scan: NsdManager.DiscoveryListener? = null
    private var scanEpoch = 0L
    private var registration: NsdManager.RegistrationListener? = null
    private var registrationId: String? = null
    private var closed = false

    private fun post(action: () -> Unit) { handler.post { if (!closed) action() } }
    private fun refreshRooms() {
        _rooms.value = resolved.values.distinctBy { it.roomId }.sortedBy { it.name }
    }

    fun start() {
        if (closed || scan != null) return
        val epoch = ++scanEpoch
        fun callback(action: () -> Unit) = post { if (scanEpoch == epoch) action() }
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) = callback { _issue.value = null }
            override fun onDiscoveryStopped(serviceType: String) = callback { scan = null }
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = callback {
                scan = null
                _issue.value = "无法扫描房间（$errorCode），请确认局域网权限并重试"
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = callback {
                _issue.value = "无法停止扫描（$errorCode），请重新打开应用"
            }
            override fun onServiceFound(info: NsdServiceInfo) = callback {
                if (info.serviceType.trimEnd('.') != SERVICE_TYPE.trimEnd('.')) return@callback
                val key = info.serviceName
                if (found.size >= 32 && key !in found) return@callback
                found[key] = info
                if (key != resolving && key !in pending) pending.addLast(key)
                resolveNext()
            }
            override fun onServiceLost(info: NsdServiceInfo) = callback {
                // The DNS service name is different from the user-facing room name.
                found.remove(info.serviceName)
                pending.remove(info.serviceName)
                resolved.remove(info.serviceName)
                refreshRooms()
            }
        }
        scan = listener
        try {
            nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (_: Exception) {
            scan = null
            _issue.value = "局域网发现不可用，请检查应用网络权限"
        }
    }

    private fun resolveNext() {
        if (closed || resolving != null) return
        var info: NsdServiceInfo? = null
        var key: String? = null
        while (pending.isNotEmpty() && info == null) {
            key = pending.removeFirst()
            info = found[key]
        }
        val service = info ?: return
        val serviceKey = key ?: return
        val epoch = scanEpoch
        resolving = serviceKey
        fun complete(result: NsdServiceInfo?) = post {
            resolving = null
            if (epoch == scanEpoch && found[serviceKey] === service && result != null) {
                val roomId = result.attributes["roomId"]?.toString(Charsets.UTF_8)
                val protocol = result.attributes["protocol"]?.toString(Charsets.UTF_8)?.toIntOrNull()
                val addresses = if (Build.VERSION.SDK_INT >= 34) result.hostAddresses else listOfNotNull(result.host)
                val address = addresses.filterIsInstance<Inet4Address>().firstOrNull {
                    !it.isLoopbackAddress && !it.isMulticastAddress && (it.isSiteLocalAddress || it.isLinkLocalAddress)
                }
                if (roomId != null && roomIdPattern.matches(roomId) && protocol == PROTOCOL_VERSION &&
                    address != null && result.port in 1..65535) {
                    val name = result.attributes["roomName"]?.toString(Charsets.UTF_8)
                        ?.filterNot(Char::isISOControl)?.take(48)?.ifBlank { "视频房间" } ?: "视频房间"
                    resolved[serviceKey] = DiscoveredRoom(roomId, name, address.hostAddress!!, result.port)
                    refreshRooms()
                }
            }
            if (epoch == scanEpoch && found[serviceKey]?.let { it !== service } == true && serviceKey !in pending) {
                pending.addLast(serviceKey)
            }
            resolveNext()
        }
        try {
            nsd.resolveService(service, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) { complete(null) }
                override fun onServiceResolved(serviceInfo: NsdServiceInfo) { complete(serviceInfo) }
            })
        } catch (_: Exception) { complete(null) }
    }

    fun advertise(roomId: String, roomName: String, port: Int) {
        check(!closed && roomIdPattern.matches(roomId) && port in 1..65535)
        unadvertise()
        val service = NsdServiceInfo().apply {
            serviceName = "VideoRoom-" + roomId.take(8)
            serviceType = SERVICE_TYPE
            this.port = port
            setAttribute("roomId", roomId)
            setAttribute("protocol", PROTOCOL_VERSION.toString())
            setAttribute("roomName", roomName.take(48))
            if (Build.VERSION.SDK_INT >= 33) network = localNetworks().firstOrNull()
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                handler.post {
                    if (closed || registration !== this) runCatching { nsd.unregisterService(this) }
                }
            }
            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) = post {
                if (registration === this) {
                    registration = null
                    registrationId = null
                    _issue.value = "房间已开，但广播失败（$errorCode），请使用加入链接"
                }
            }
            override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) = Unit
        }
        registration = listener
        registrationId = roomId
        try { nsd.registerService(service, NsdManager.PROTOCOL_DNS_SD, listener) }
        catch (_: Exception) {
            registration = null
            registrationId = null
            _issue.value = "房间已开，但无法广播，请使用加入链接"
        }
    }

    fun unadvertise(roomId: String? = null) {
        if (roomId != null && registrationId != roomId) return
        val old = registration
        registration = null
        registrationId = null
        if (old != null) runCatching { nsd.unregisterService(old) }
    }

    private fun localNetworks(): List<Network> = connectivity.allNetworks.filter {
        val caps = connectivity.getNetworkCapabilities(it)
        caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true ||
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true
    }

    fun networkFor(host: String): Network? {
        val address = runCatching { java.net.InetAddress.getByName(host) }.getOrNull() ?: return null
        return localNetworks().firstOrNull { network ->
            connectivity.getLinkProperties(network)?.routes?.any { !it.isDefaultRoute && it.matches(address) } == true
        }
    }

    fun hostAddress(): Inet4Address? {
        localNetworks().forEach { network ->
            connectivity.getLinkProperties(network)?.linkAddresses?.map { it.address }
                ?.filterIsInstance<Inet4Address>()?.firstOrNull { it.isSiteLocalAddress || it.isLinkLocalAddress }
                ?.let { return it }
        }
        // A phone hosting a hotspot may expose no ConnectivityManager Network for the AP itself.
        return runCatching {
            NetworkInterface.getNetworkInterfaces().toList().asSequence()
                .filter { it.isUp && !it.isLoopback && it.name.matches(Regex("(wlan|ap|swlan|wifi|eth).*")) }
                .flatMap { it.inetAddresses.toList().asSequence() }.filterIsInstance<Inet4Address>()
                .firstOrNull { it.isSiteLocalAddress || it.isLinkLocalAddress }
        }.getOrNull()
    }

    override fun close() {
        if (closed) return
        closed = true
        scanEpoch++
        unadvertise()
        scan?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        scan = null
        found.clear()
        resolved.clear()
        pending.clear()
        _rooms.value = emptyList()
    }
}
