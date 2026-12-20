package com.crossclip.app.network

import android.util.Log
import com.crossclip.app.crypto.CryptoUtil
import com.crossclip.app.util.DebugLogger
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

object HttpUploader {
    private const val TAG = "CrossClipHttp"
    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

    // 启用连接池实现公网 HTTPS/HTTP2 连接复用，并放宽超时以适应移动网络抖动
    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .writeTimeout(5, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .connectionPool(ConnectionPool(5, 3, TimeUnit.MINUTES))
        .retryOnConnectionFailure(true)
        .build()

    /**
     * 将用户输入的 IP、IP:Port 或域名/URL 规范化为标准 Base URL（无尾斜杠）
     */
    fun normalizeBaseUrl(rawInput: String, defaultPort: Int = 18236): String {
        val trimmed = rawInput.trim().trimEnd('/')
        if (trimmed.isEmpty()) return ""
        if (trimmed.startsWith("https://", ignoreCase = true) || trimmed.startsWith("http://", ignoreCase = true)) {
            return trimmed
        }
        val ipRegex = Regex("""^\d{1,3}(\.\d{1,3}){3}(:\d+)?$""")
        return if (ipRegex.matches(trimmed)) {
            if (trimmed.contains(":")) "http://$trimmed" else "http://$trimmed:$defaultPort"
        } else {
            "https://$trimmed"
        }
    }

    /**
     * 判断是否为公网穿透/HTTPS 通道
     */
    fun isRemoteBaseUrl(baseUrl: String): Boolean {
        val lower = baseUrl.trim().lowercase()
        return lower.startsWith("https://")
    }

    /**
     * 提取用于界面紧凑展示的主机标识
     */
    fun displayHost(baseUrl: String): String {
        return baseUrl
            .removePrefix("https://")
            .removePrefix("http://")
            .removeSuffix(":18236")
            .trimEnd('/')
    }

    /**
     * 构建基于 PIN 派生密钥的 AES-256-GCM 密文挑战令牌 (带毫秒级时间戳防重放)
     */
    fun buildAuthCipher(
        pinCode: String,
        deviceId: String = "",
        deviceName: String = "",
        clientPort: Int = 18237
    ): String {
        val nowMs = System.currentTimeMillis()
        val innerPayload = JSONObject().apply {
            put("timestamp", nowMs)
            put("client_port", clientPort)
            put("device_id", deviceId)
            put("device_name", deviceName)
        }.toString()
        return CryptoUtil.encrypt(innerPayload, pinCode.trim())
    }

    /**
     * 验证 PIN 码与电脑连通性（支持局域网 http:// 与公网穿透 https:// 端点）
     * @return success, statusCode (200成功, 403密码错, 429限流锁定, -1不可达), deviceName, deviceId, remoteUrl
     */
    fun verifyPinByUrl(
        baseUrl: String,
        pinCode: String,
        deviceId: String = "",
        deviceName: String = "",
        clientPort: Int = 18237,
        onResult: (success: Boolean, statusCode: Int, deviceName: String?, deviceId: String?, remoteUrl: String?) -> Unit
    ) {
        val normalized = normalizeBaseUrl(baseUrl)
        if (normalized.isEmpty() || pinCode.isBlank()) {
            onResult(false, -1, null, null, null)
            return
        }
        val url = "$normalized/auth"
        DebugLogger.log("HTTP", "发起 PIN 码密文挑战握手: $url")

        val authCipher = try {
            buildAuthCipher(pinCode, deviceId, deviceName, clientPort)
        } catch (e: Exception) {
            onResult(false, -1, null, null, null)
            return
        }

        val json = JSONObject().apply {
            put("auth_cipher", authCipher)
        }.toString()

        val requestBody = json.toRequestBody(JSON_MEDIA_TYPE)
        val request = Request.Builder().url(url).post(requestBody).build()

        client.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                Log.d(TAG, "连接电脑失败 ($url): ${e.message}")
                DebugLogger.log("HTTP", "连接电脑失败 ($url): ${e.javaClass.simpleName}: ${e.message}")
                onResult(false, -1, null, null, null)
            }

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    DebugLogger.log("HTTP", "PIN 码验证响应状态码 ($url): ${response.code}")
                    when (response.code) {
                        200 -> {
                            val body = response.body?.string() ?: ""
                            try {
                                val respJson = JSONObject(body)
                                val devName = respJson.optString("device_name", "Windows 电脑")
                                val retDevId = respJson.optString("device_id", "")
                                val retRemote = respJson.optString("remote_url", "").trim().ifEmpty { null }
                                DebugLogger.log("HTTP", "PIN 码验证成功，电脑名称: $devName, 设备ID: $retDevId, remoteUrl: $retRemote")
                                onResult(true, 200, devName, retDevId, retRemote)
                            } catch (e: Exception) {
                                onResult(true, 200, "Windows 电脑", null, null)
                            }
                        }
                        403 -> {
                            Log.w(TAG, "PIN 码不匹配，电脑端拒绝配对")
                            DebugLogger.log("HTTP", "PIN 码不匹配，电脑端拒绝配对 (403)")
                            onResult(false, 403, null, null, null)
                        }
                        429 -> {
                            Log.w(TAG, "触发电脑端防爆破限流锁定 (429)")
                            DebugLogger.log("HTTP", "触发电脑端防爆破限流锁定 (429)")
                            onResult(false, 429, null, null, null)
                        }
                        else -> onResult(false, response.code, null, null, null)
                    }
                }
            }
        })
    }

    /**
     * 兼容旧 IP+端口 调用入口
     */
    fun verifyPin(
        pcIp: String,
        httpPort: Int = 18236,
        pinCode: String,
        deviceId: String = "",
        deviceName: String = "",
        clientPort: Int = 18237,
        onResult: (success: Boolean, statusCode: Int, deviceName: String?, deviceId: String?) -> Unit
    ) {
        val baseUrl = normalizeBaseUrl(pcIp, httpPort)
        verifyPinByUrl(baseUrl, pinCode, deviceId, deviceName, clientPort) { ok, code, name, devId, _ ->
            onResult(ok, code, name, devId)
        }
    }

    /**
     * 向电脑端发送剪贴板数据（支持局域网与公网穿透 URL）
     */
    fun sendClipboardByUrl(
        baseUrl: String,
        text: String,
        deviceId: String,
        pinCode: String,
        onResult: ((Boolean) -> Unit)? = null
    ) {
        val normalized = normalizeBaseUrl(baseUrl)
        if (normalized.isEmpty() || pinCode.isBlank()) {
            onResult?.invoke(false)
            return
        }
        val url = "$normalized/sync"
        val encryptedPayload = CryptoUtil.encrypt(text, pinCode)
        val textHash = CryptoUtil.computeHash(text)
        val preview = if (text.length > 20) text.take(20) + "..." else text
        val startTime = System.currentTimeMillis()

        DebugLogger.log("HTTP", "开始发送剪贴板到电脑 ($url): 长度=${text.length}, hash=$textHash, 预览=[$preview]")

        val json = JSONObject().apply {
            put("type", "CLIP_SYNC")
            put("sender_id", deviceId)
            put("hash", textHash)
            put("encrypted", encryptedPayload)
            put("timestamp", System.currentTimeMillis())
        }.toString()

        val requestBody = json.toRequestBody(JSON_MEDIA_TYPE)
        val request = Request.Builder().url(url).post(requestBody).build()

        client.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                val elapsed = System.currentTimeMillis() - startTime
                Log.w(TAG, "发送剪贴板到电脑失败 ($url): ${e.message}")
                DebugLogger.log("HTTP", "发送剪贴板失败 (耗时 ${elapsed}ms): ${e.javaClass.simpleName}: ${e.message}", e)
                onResult?.invoke(false)
            }

            override fun onResponse(call: Call, response: Response) {
                val elapsed = System.currentTimeMillis() - startTime
                response.use {
                    if (response.isSuccessful) {
                        Log.i(TAG, "成功通过 HTTP 将剪贴板同步至电脑 ($url)")
                        DebugLogger.log("HTTP", "成功将剪贴板同步至电脑 (耗时 ${elapsed}ms, 状态码: ${response.code})")
                        onResult?.invoke(true)
                    } else {
                        Log.w(TAG, "电脑端返回错误码: ${response.code}")
                        DebugLogger.log("HTTP", "电脑端返回错误码: ${response.code} (耗时 ${elapsed}ms)")
                        onResult?.invoke(false)
                    }
                }
            }
        })
    }

    fun sendClipboard(
        pcIp: String,
        httpPort: Int = 18236,
        text: String,
        deviceId: String,
        pinCode: String,
        onResult: ((Boolean) -> Unit)? = null
    ) {
        sendClipboardByUrl(normalizeBaseUrl(pcIp, httpPort), text, deviceId, pinCode, onResult)
    }

    /**
     * 周期性向电脑端发送 AES-256-GCM 密文保活心跳，返回 (是否成功, HTTP 状态码)
     */
    fun sendHeartbeatByUrl(
        baseUrl: String,
        pinCode: String,
        deviceId: String,
        deviceName: String,
        clientPort: Int = 18237,
        onResult: ((ok: Boolean, statusCode: Int) -> Unit)? = null
    ) {
        val normalized = normalizeBaseUrl(baseUrl)
        if (normalized.isEmpty() || pinCode.isEmpty()) {
            onResult?.invoke(false, -1)
            return
        }
        val url = "$normalized/heartbeat"
        val authCipher = try {
            buildAuthCipher(pinCode, deviceId, deviceName, clientPort)
        } catch (_: Exception) {
            onResult?.invoke(false, -1)
            return
        }
        val json = JSONObject().apply {
            put("auth_cipher", authCipher)
        }.toString()
        val requestBody = json.toRequestBody(JSON_MEDIA_TYPE)
        val request = Request.Builder().url(url).post(requestBody).build()
        client.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                DebugLogger.log("HEARTBEAT_SEND", "心跳上报失败 ($url): ${e.message}")
                onResult?.invoke(false, -1)
            }
            override fun onResponse(call: Call, response: Response) {
                val code = response.code
                val ok = response.isSuccessful
                response.close()
                DebugLogger.log("HEARTBEAT_SEND", "心跳上报结果 ($url): $ok (状态码: $code)")
                onResult?.invoke(ok, code)
            }
        })
    }

    fun sendHeartbeat(
        pcIp: String,
        httpPort: Int = 18236,
        pinCode: String,
        deviceId: String,
        deviceName: String,
        clientPort: Int = 18237,
        onResult: ((Boolean) -> Unit)? = null
    ) {
        sendHeartbeatByUrl(normalizeBaseUrl(pcIp, httpPort), pinCode, deviceId, deviceName, clientPort) { ok, _ ->
            onResult?.invoke(ok)
        }
    }
}
