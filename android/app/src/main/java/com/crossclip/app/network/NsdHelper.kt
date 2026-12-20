package com.crossclip.app.network

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import org.json.JSONObject
import java.net.InetAddress

class NsdHelper(
    private val context: Context,
    private val onDeviceFound: (deviceId: String, deviceName: String, hostIp: String, port: Int) -> Unit,
    private val onDeviceLost: (deviceName: String) -> Unit
) {
    private val TAG = "CrossClipNsd"
    private val SERVICE_TYPE = "_crossclip._tcp."
    private val nsdManager: NsdManager? by lazy {
        context.getSystemService(Context.NSD_SERVICE) as? NsdManager
    }

    @Volatile
    private var isDiscovering = false
    private var discoveryListener: NsdManager.DiscoveryListener? = null

    fun startDiscovery() {
        if (isDiscovering || nsdManager == null) return

        discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                isDiscovering = true
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (serviceInfo.serviceType.contains("crossclip") || serviceInfo.serviceName.contains("CrossClip")) {
                    resolveService(serviceInfo)
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                onDeviceLost(serviceInfo.serviceName)
            }

            override fun onDiscoveryStopped(serviceType: String) {
                isDiscovering = false
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                isDiscovering = false
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                isDiscovering = false
            }
        }

        try {
            nsdManager?.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener)
        } catch (e: Exception) {
            Log.e(TAG, "注册 mDNS 发现异常: ${e.message}")
        }
    }

    private fun resolveService(serviceInfo: NsdServiceInfo) {
        try {
            nsdManager?.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}

                override fun onServiceResolved(resolvedInfo: NsdServiceInfo) {
                    val host: InetAddress = resolvedInfo.host ?: return
                    val port = resolvedInfo.port
                    val ip = host.hostAddress ?: ""
                    val deviceName = resolvedInfo.serviceName
                    val attributes = resolvedInfo.attributes
                    val deviceIdAttr = if (attributes != null && attributes.containsKey("device_id")) {
                        String(attributes["device_id"] ?: byteArrayOf(), Charsets.UTF_8)
                    } else ""
                    val deviceId = if (deviceIdAttr.isNotEmpty()) deviceIdAttr else "pc_${ip.replace('.', '_')}"

                    if (HttpUploader.isPrivateLanIpv4(ip)) {
                        Thread {
                            try {
                                val url = java.net.URL("http://$ip:$port/ping")
                                val conn = url.openConnection() as java.net.HttpURLConnection
                                conn.instanceFollowRedirects = false
                                conn.connectTimeout = 700
                                conn.readTimeout = 700
                                conn.requestMethod = "GET"
                                if (conn.responseCode == 200) {
                                    val body = conn.inputStream.bufferedReader().use { it.readText() }
                                    val json = JSONObject(body)
                                    if (json.optInt("v", 1) >= 2) {
                                        onDeviceFound(deviceId, deviceName, ip, port)
                                    }
                                }
                                conn.disconnect()
                            } catch (_: Exception) {}
                        }.start()
                    }
                }
            })
        } catch (_: Exception) {}
    }

    fun stopDiscovery() {
        if (isDiscovering && discoveryListener != null) {
            try {
                nsdManager?.stopServiceDiscovery(discoveryListener)
            } catch (_: Exception) {}
            isDiscovering = false
        }
    }
}
