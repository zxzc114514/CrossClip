package com.crossclip.app.network

import android.content.Context
import android.net.wifi.WifiManager
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.TimeUnit

/**
 * 轻量低功耗局域网发现器：
 * 彻底移除耗电且在 /16 校园网下必败的 /24 254-IP 盲扫；
 * 采用「UDP 广播发现 + 已知 IP 精准单点探活」，跨 /24 场景由 /auth 加密下发的 lan_ips 精准命中。
 */
class LanDiscovery(
    private val context: Context,
    private val udpPort: Int = 18234,
    private val onDeviceFound: (deviceId: String, deviceName: String, ip: String, httpPort: Int) -> Unit
) {
    private val TAG = "CrossClipDiscovery"

    @Volatile
    private var isSearching = false
    @Volatile
    var isConnected = false

    private val sleepMonitor = Object()

    @Volatile
    private var socket: DatagramSocket? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    /** 复用 HttpUploader 共享根客户端（Proxy.NO_PROXY 跳过 HTTP 代理且共享连接池与 Dispatcher） */
    private val httpClient: OkHttpClient = HttpUploader.lanClient.newBuilder()
        .connectTimeout(500, TimeUnit.MILLISECONDS)
        .readTimeout(500, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(false)
        .build()

    @Volatile
    private var currentHintIps: List<String> = emptyList()
    @Volatile
    private var currentHttpPort: Int = 18236
    @Volatile
    private var currentDeviceId: String = "android"
    @Volatile
    private var currentDeviceName: String = "安卓手机"

    private fun acquireMulticastLock() {
        try {
            val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            if (wifiManager != null && multicastLock?.isHeld != true) {
                multicastLock = wifiManager.createMulticastLock("CrossClipMulticastLock").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "获取 MulticastLock 异常: ${e.message}")
        }
    }

    private fun releaseMulticastLock() {
        try {
            if (multicastLock?.isHeld == true) {
                multicastLock?.release()
            }
        } catch (_: Exception) {}
    }

    private fun getBroadcastAddresses(): List<InetAddress> {
        val addresses = mutableListOf<InetAddress>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val ni = interfaces.nextElement()
                if (ni.isLoopback || !ni.isUp) continue
                for (ia in ni.interfaceAddresses) {
                    ia.broadcast?.let { addresses.add(it) }
                }
            }
        } catch (_: Exception) {}
        try {
            addresses.add(InetAddress.getByName("255.255.255.255"))
        } catch (_: Exception) {}
        return addresses.distinct()
    }

    private fun getLocalIpv4List(): List<String> {
        val ips = mutableListOf<String>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val ni = interfaces.nextElement()
                if (ni.isLoopback || !ni.isUp) continue
                for (addr in ni.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        addr.hostAddress?.let { ips.add(it) }
                    }
                }
            }
        } catch (_: Exception) {}
        return ips
    }

    fun startDiscovery(
        deviceId: String = "android",
        deviceName: String = "安卓手机",
        hintIps: List<String> = emptyList(),
        httpPort: Int = 18236
    ) {
        if (hintIps.isNotEmpty()) {
            currentHintIps = hintIps.distinct()
        }
        if (httpPort in 1..65535) {
            currentHttpPort = httpPort
        }
        currentDeviceId = deviceId
        currentDeviceName = deviceName
        if (isSearching) {
            requestImmediateScan(hintIps, httpPort)
            return
        }
        isSearching = true
        acquireMulticastLock()

        Thread {
            try {
                socket = DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    bind(java.net.InetSocketAddress(udpPort))
                }
            } catch (_: Exception) {
                try {
                    socket = DatagramSocket().apply { broadcast = true }
                } catch (ex: Exception) {
                    Log.e(TAG, "创建 UDP Socket 失败: ${ex.message}")
                }
            }

            // 监听 UDP 应答线程
            Thread {
                val buf = ByteArray(2048)
                while (isSearching) {
                    try {
                        val packet = DatagramPacket(buf, buf.size)
                        socket?.receive(packet)
                        val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
                        val fromIp = packet.address.hostAddress ?: ""
                        if (fromIp.isEmpty() || fromIp.startsWith("127.")) continue
                        val localIps = getLocalIpv4List()
                        if (localIps.contains(fromIp)) continue

                        val json = JSONObject(text)
                        if (json.optString("type", "") != "OFFER") continue
                        val devId = json.optString("device_id", "")
                        if (devId == currentDeviceId || devId.startsWith("android_")) continue

                        val actualDevId = devId.ifEmpty { "pc_${fromIp.replace('.', '_')}" }
                        val offeredPort = json.optInt("http_port", 18236)
                        val pcName = json.optString("device_name", "Windows 电脑")

                        // 直接信任 UDP 包真实源地址（跨 /24 的 /16 网段下 fromIp 始终准确），且严格限定 RFC1918 私网 IP
                        if (HttpUploader.isPrivateLanIpv4(fromIp)) {
                            Log.i(TAG, "UDP 发现电脑: $pcName ($actualDevId) -> $fromIp:$offeredPort")
                            onDeviceFound(actualDevId, pcName, fromIp, offeredPort)
                        }
                    } catch (_: Exception) {
                        if (!isSearching) break
                    }
                }
            }.apply {
                isDaemon = true
                name = "CrossClip-UdpRecv"
                start()
            }

            // 低功耗周期广播（已连接后 60 秒休眠，未连接 12 秒，不做任何全子网盲扫）
            while (isSearching) {
                if (!isConnected) {
                    sendUdpBroadcastBurst()
                    probeHintIpsNow(currentHintIps)
                }
                val waitMs = if (isConnected) 60_000L else 12_000L
                var interrupted = false
                synchronized(sleepMonitor) {
                    try {
                        sleepMonitor.wait(waitMs)
                    } catch (_: InterruptedException) {
                        interrupted = true
                    }
                }
                if (interrupted) break
            }
        }.apply {
            isDaemon = true
            name = "CrossClip-UdpLoop"
            start()
        }
    }

    fun sendUdpBroadcastBurst() {
        val reqMsg = JSONObject().apply {
            put("type", "DISCOVER")
            put("v", 2)
            put("device_id", currentDeviceId)
            put("device_name", currentDeviceName)
        }.toString().toByteArray(Charsets.UTF_8)

        val broadcastAddrs = getBroadcastAddresses()
        for (round in 0..1) {
            for (addr in broadcastAddrs) {
                try {
                    socket?.send(DatagramPacket(reqMsg, reqMsg.size, addr, udpPort))
                } catch (_: Exception) {}
            }
            if (round == 0) {
                try { Thread.sleep(80) } catch (_: InterruptedException) {}
            }
        }
    }

    private fun probeHintIpsNow(ips: List<String>) {
        val targets = ips.filter { HttpUploader.isPrivateLanIpv4(it) }.distinct().take(4)
        for (ip in targets) {
            Thread {
                probeIp(ip)
            }.apply {
                isDaemon = true
                name = "CrossClip-HintProbe"
                start()
            }
        }
    }

    fun requestImmediateScan(hintIps: List<String> = emptyList(), httpPort: Int = currentHttpPort) {
        if (hintIps.isNotEmpty()) {
            currentHintIps = hintIps.distinct()
        }
        if (httpPort in 1..65535) {
            currentHttpPort = httpPort
        }
        if (!isSearching) return
        synchronized(sleepMonitor) {
            sleepMonitor.notifyAll()
        }
        Thread {
            probeHintIpsNow(currentHintIps)
            sendUdpBroadcastBurst()
        }.apply {
            isDaemon = true
            name = "CrossClip-ImmediateScan"
            start()
        }
    }

    private fun probeIp(targetIp: String) {
        val portToProbe = currentHttpPort
        val url = "http://$targetIp:$portToProbe/ping"
        try {
            val req = Request.Builder()
                .url(url)
                .get()
                .build()
            val (probeClient, usedWifiBinding) = HttpUploader.createLanProbeClientForUrl(url, 500L)
            val executeProbe: (OkHttpClient) -> Unit = { client ->
                client.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val bodyStr = resp.body?.string() ?: ""
                        val json = JSONObject(bodyStr)
                        if (json.optInt("v", 1) < 2) return@use
                        val devName = json.optString("device_name", "Windows 电脑")
                        val devId = json.optString("device_id", "").ifEmpty { "pc_${targetIp.replace('.', '_')}" }
                        val port = json.optInt("http_port", portToProbe)
                        if (!devId.startsWith("android_") && devId != currentDeviceId) {
                            onDeviceFound(devId, devName, targetIp, port)
                        }
                    }
                }
            }
            try {
                executeProbe(probeClient)
            } catch (e: IOException) {
                if (usedWifiBinding) {
                    executeProbe(httpClient)
                } else {
                    throw e
                }
            }
        } catch (_: Exception) {}
    }

    fun stopDiscovery() {
        isSearching = false
        synchronized(sleepMonitor) {
            sleepMonitor.notifyAll()
        }
        try { socket?.close() } catch (_: Exception) {}
        socket = null
        releaseMulticastLock()
    }
}
