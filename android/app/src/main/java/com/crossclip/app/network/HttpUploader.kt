package com.crossclip.app.network

import android.util.Log
import com.crossclip.app.crypto.CryptoUtil
import com.crossclip.app.util.DebugLogger
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.AEADBadTagException

data class AuthHandshakeResult(
    val success: Boolean,
    val statusCode: Int, // 200=成功, 403=真密钥不匹配, 429=限流, -1=网络不可达, -2=非CrossClip响应(如Captive Portal)
    val deviceName: String? = null,
    val deviceId: String? = null,
    val httpPort: Int = 18236,
    val lanIps: List<String> = emptyList(),
    val remoteUrl: String? = null,
    val latestSeq: Long = 0L,
    val bootId: String? = null
)

object HttpUploader {
    private const val TAG = "CrossClipHttp"
    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    private const val AUTH_CLOCK_SKEW_MS = 120_000L

    /** 传输层网络拦截器：在每次实际发包前强制阻断所有指向公网主机/域名的明文 HTTP，防止重定向或误配降级 */
    internal val strictHttpsForPublicInterceptor = Interceptor { chain ->
        val req = chain.request()
        val url = req.url
        if (!url.isHttps && !isPrivateLanIpv4(url.host) && url.host != "127.0.0.1") {
            throw IOException("Blocked cleartext HTTP request to non-LAN host: ${url.host}")
        }
        chain.proceed(req)
    }

    private val client = OkHttpClient.Builder()
        .addNetworkInterceptor(strictHttpsForPublicInterceptor)
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(5, TimeUnit.SECONDS)
        .writeTimeout(5, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .connectionPool(ConnectionPool(5, 3, TimeUnit.MINUTES))
        .retryOnConnectionFailure(true)
        .build()

    private val fastLanProbeClient = OkHttpClient.Builder()
        .addNetworkInterceptor(strictHttpsForPublicInterceptor)
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(650, TimeUnit.MILLISECONDS)
        .readTimeout(650, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(false)
        .build()

    private val probeExecutor = Executors.newCachedThreadPool { r ->
        Thread(r, "CrossClip-LanProbe").apply { isDaemon = true }
    }

    fun isPrivateLanIpv4(host: String): Boolean {
        val parts = host.trim().split('.')
        if (parts.size != 4) return false
        val nums = parts.map { it.toIntOrNull() ?: return false }
        if (nums.any { it !in 0..255 }) return false
        return nums[0] == 10 ||
            (nums[0] == 172 && nums[1] in 16..31) ||
            (nums[0] == 192 && nums[1] == 168)
    }

    /** 专用于公网穿透地址规范化：强制 HTTPS，拒绝 http:// 明文公网降级 */
    fun normalizeRemoteHttpsUrl(rawInput: String): String {
        val trimmed = rawInput.trim().trimEnd('/')
        if (trimmed.isEmpty()) return ""
        if (trimmed.startsWith("http://", ignoreCase = true)) return ""
        val withScheme = if (trimmed.startsWith("https://", ignoreCase = true)) trimmed else "https://$trimmed"
        val host = withScheme.removePrefix("https://").substringBefore('/').substringBefore(':')
        return if (host.isBlank() || isPrivateLanIpv4(host) || host == "127.0.0.1") "" else withScheme
    }

    fun normalizeBaseUrl(rawInput: String, defaultPort: Int = 18236): String {
        val trimmed = rawInput.trim().trimEnd('/')
        if (trimmed.isEmpty()) return ""
        if (trimmed.startsWith("https://", ignoreCase = true)) return trimmed
        if (trimmed.startsWith("http://", ignoreCase = true)) {
            val host = trimmed.removePrefix("http://").substringBefore('/').substringBefore(':')
            return if (isPrivateLanIpv4(host) || host == "127.0.0.1") trimmed else ""
        }
        val hostOnly = trimmed.substringBefore(':')
        return if (isPrivateLanIpv4(hostOnly)) {
            if (trimmed.contains(':')) "http://$trimmed" else "http://$trimmed:$defaultPort"
        } else {
            normalizeRemoteHttpsUrl(trimmed)
        }
    }

    fun isRemoteBaseUrl(baseUrl: String): Boolean {
        return baseUrl.trim().lowercase().startsWith("https://")
    }

    fun displayHost(baseUrl: String): String {
        return baseUrl
            .removePrefix("https://")
            .removePrefix("http://")
            .removeSuffix(":18236")
            .trimEnd('/')
    }

    /**
     * 构建 v2 端点绑定挑战令牌，返回 (authCipher, challengeNonce)
     */
    fun buildAuthCipher(
        secretKey: String,
        endpointAad: ByteArray,
        deviceId: String = "",
        deviceName: String = ""
    ): Pair<String, String> {
        val nonce = CryptoUtil.generateNonce()
        val innerPayload = JSONObject().apply {
            put("ts", System.currentTimeMillis())
            put("nonce", nonce)
            put("device_id", deviceId)
            put("device_name", deviceName)
        }.toString()
        val cipher = CryptoUtil.encryptWithDomain(
            innerPayload,
            secretKey.trim(),
            CryptoUtil.DOMAIN_AUTH,
            endpointAad
        )
        return cipher to nonce
    }

    /**
     * v2 端到端加密握手：
     * 1. 端点 AAD 绑定 POST:/auth；
     * 2. 解密响应后强制校验 challenge_nonce 回显与 server_ts 时间窗，防止历史响应重放；
     * 3. 精确区分 Captive Portal HTML 200（返回 -2）与真实密钥错误（返回 403）。
     */
    fun verifyAuthByUrl(
        baseUrl: String,
        secretKey: String,
        deviceId: String = "",
        deviceName: String = "",
        onResult: (AuthHandshakeResult) -> Unit
    ) {
        val normalized = normalizeBaseUrl(baseUrl)
        if (normalized.isEmpty() || !CryptoUtil.isValidMasterKey(secretKey)) {
            onResult(AuthHandshakeResult(success = false, statusCode = -1))
            return
        }
        val url = "$normalized/auth"
        DebugLogger.log("HTTP", "发起 v2 密文挑战握手: $url")

        val (authCipher, expectedNonce) = try {
            buildAuthCipher(secretKey, CryptoUtil.AAD_AUTH_HANDSHAKE, deviceId, deviceName)
        } catch (_: Exception) {
            onResult(AuthHandshakeResult(success = false, statusCode = -1))
            return
        }

        val json = JSONObject().apply { put("auth_cipher", authCipher) }.toString()
        val request = Request.Builder()
            .url(url)
            .post(json.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        client.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                Log.d(TAG, "握手连接失败 ($url): ${e.message}")
                DebugLogger.log("HTTP", "握手连接失败 ($url): ${e.javaClass.simpleName}: ${e.message}")
                onResult(AuthHandshakeResult(success = false, statusCode = -1))
            }

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    DebugLogger.log("HTTP", "v2 握手响应状态码 ($url): ${response.code}")
                    when (response.code) {
                        200 -> {
                            val body = response.body?.string() ?: ""
                            try {
                                val respJson = JSONObject(body)
                                if (respJson.optInt("v", 0) != 2 || !respJson.optBoolean("auth", false)) {
                                    onResult(AuthHandshakeResult(success = false, statusCode = -2))
                                    return
                                }
                                val encInfo = respJson.optString("encrypted_info", "")
                                if (encInfo.isEmpty()) {
                                    onResult(AuthHandshakeResult(success = false, statusCode = -2))
                                    return
                                }
                                val plainInfoStr = CryptoUtil.decryptWithDomain(
                                    encInfo,
                                    secretKey,
                                    CryptoUtil.DOMAIN_RESP,
                                    CryptoUtil.AAD_RESP
                                )
                                val infoJson = JSONObject(plainInfoStr)
                                val echoedNonce = infoJson.optString("challenge_nonce", "")
                                val serverTs = infoJson.optLong("server_ts", 0L)
                                if (!CryptoUtil.constantTimeEquals(expectedNonce, echoedNonce)) {
                                    DebugLogger.log("HTTP", "拒绝 /auth 重放响应：challenge_nonce 不匹配")
                                    onResult(AuthHandshakeResult(success = false, statusCode = -2))
                                    return
                                }
                                if (kotlin.math.abs(System.currentTimeMillis() - serverTs) > AUTH_CLOCK_SKEW_MS) {
                                    DebugLogger.log("HTTP", "拒绝 /auth 过期响应：server_ts 超出时间窗")
                                    onResult(AuthHandshakeResult(success = false, statusCode = -2))
                                    return
                                }

                                val devName = infoJson.optString("device_name", "Windows 电脑")
                                val retDevId = infoJson.optString("device_id", "")
                                val retPort = infoJson.optInt("http_port", 18236)
                                val retRemote = normalizeRemoteHttpsUrl(infoJson.optString("remote_url", ""))
                                    .ifEmpty { null }
                                val latestSeq = infoJson.optLong("latest_seq", 0L)
                                val bootId = infoJson.optString("boot_id", "").trim().ifEmpty { null }
                                val lanList = mutableListOf<String>()
                                val arr = infoJson.optJSONArray("lan_ips")
                                if (arr != null) {
                                    for (i in 0 until arr.length()) {
                                        val ip = arr.optString(i, "").trim()
                                        if (isPrivateLanIpv4(ip)) lanList.add(ip)
                                    }
                                }
                                DebugLogger.log(
                                    "HTTP",
                                    "v2 握手成功: name=$devName, id=$retDevId, lanIps=$lanList, seq=$latestSeq"
                                )
                                onResult(
                                    AuthHandshakeResult(
                                        success = true,
                                        statusCode = 200,
                                        deviceName = devName,
                                        deviceId = retDevId,
                                        httpPort = retPort,
                                        lanIps = lanList,
                                        remoteUrl = retRemote,
                                        latestSeq = latestSeq,
                                        bootId = bootId
                                    )
                                )
                            } catch (_: AEADBadTagException) {
                                DebugLogger.log("HTTP", "/auth 响应 GCM 校验失败 (密钥不匹配)")
                                onResult(AuthHandshakeResult(success = false, statusCode = 403))
                            } catch (e: JSONException) {
                                // 校园网/酒店 Wi-Fi 认证门户返回的 200 HTML 会触发 JSONException，绝不误判为 403
                                DebugLogger.log("HTTP", "收到非 JSON 200 响应 (疑似网络门户劫持): ${e.message}")
                                onResult(AuthHandshakeResult(success = false, statusCode = -2))
                            } catch (e: Exception) {
                                DebugLogger.log("HTTP", "解析 /auth 响应异常: ${e.message}")
                                onResult(AuthHandshakeResult(success = false, statusCode = -2))
                            }
                        }
                        403 -> onResult(AuthHandshakeResult(success = false, statusCode = 403))
                        429 -> onResult(AuthHandshakeResult(success = false, statusCode = 429))
                        else -> onResult(AuthHandshakeResult(success = false, statusCode = response.code))
                    }
                }
            }
        })
    }

    fun sendClipboardByUrl(
        baseUrl: String,
        text: String,
        senderId: String,
        secretKey: String,
        onResult: ((Boolean, Int) -> Unit)? = null
    ) {
        val normalized = normalizeBaseUrl(baseUrl)
        val cleanSender = senderId.trim()
        if (normalized.isEmpty() || cleanSender.isEmpty() || !CryptoUtil.isValidMasterKey(secretKey)) {
            onResult?.invoke(false, -1)
            return
        }
        val url = "$normalized/sync"
        val innerJson = JSONObject().apply {
            put("text", text)
            put("ts", System.currentTimeMillis())
            put("nonce", CryptoUtil.generateNonce())
        }.toString()

        val encryptedPayload = try {
            CryptoUtil.encryptWithDomain(
                innerJson,
                secretKey,
                CryptoUtil.DOMAIN_CLIP,
                CryptoUtil.clipAad(cleanSender)
            )
        } catch (e: Exception) {
            DebugLogger.log("HTTP", "加密剪贴板载荷失败: ${e.message}")
            onResult?.invoke(false, -1)
            return
        }

        val envelope = JSONObject().apply {
            put("v", 2)
            put("sender_id", cleanSender)
            put("encrypted", encryptedPayload)
        }.toString()

        val startTime = System.currentTimeMillis()
        val request = Request.Builder()
            .url(url)
            .post(envelope.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        client.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                val elapsed = System.currentTimeMillis() - startTime
                DebugLogger.log("HTTP", "发送剪贴板失败 ($url, ${elapsed}ms): ${e.message}")
                onResult?.invoke(false, -1)
            }

            override fun onResponse(call: Call, response: Response) {
                val elapsed = System.currentTimeMillis() - startTime
                response.use {
                    if (response.isSuccessful) {
                        DebugLogger.log("HTTP", "成功同步剪贴板到电脑 ($url, ${elapsed}ms)")
                        onResult?.invoke(true, response.code)
                    } else {
                        DebugLogger.log("HTTP", "电脑端返回错误码 ${response.code} ($url, ${elapsed}ms)")
                        onResult?.invoke(false, response.code)
                    }
                }
            }
        })
    }

    fun checkEndpointAlive(
        baseUrl: String,
        secretKey: String,
        deviceId: String,
        deviceName: String,
        onResult: (Boolean, Int) -> Unit
    ) {
        val normalized = normalizeBaseUrl(baseUrl)
        if (normalized.isEmpty() || !CryptoUtil.isValidMasterKey(secretKey)) {
            onResult(false, -1)
            return
        }
        val (authCipher, _) = try {
            buildAuthCipher(secretKey, CryptoUtil.AAD_AUTH_HEARTBEAT, deviceId, deviceName)
        } catch (_: Exception) {
            onResult(false, -1)
            return
        }
        val json = JSONObject().apply { put("auth_cipher", authCipher) }.toString()
        val request = Request.Builder()
            .url("$normalized/heartbeat")
            .post(json.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        client.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                onResult(false, -1)
            }

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    onResult(response.isSuccessful, response.code)
                }
            }
        })
    }

    fun probeLanIpsParallel(
        lanIps: List<String>,
        httpPort: Int,
        expectedDeviceId: String,
        onHit: (ip: String, devId: String, devName: String, port: Int) -> Unit,
        onAllFailed: () -> Unit
    ) {
        val targets = lanIps.map { it.trim() }.filter { isPrivateLanIpv4(it) }.distinct()
        if (targets.isEmpty()) {
            onAllFailed()
            return
        }
        val matched = AtomicBoolean(false)
        val remaining = java.util.concurrent.atomic.AtomicInteger(targets.size)

        for (ip in targets) {
            probeExecutor.execute {
                var hitHere = false
                try {
                    if (!matched.get()) {
                        val req = Request.Builder()
                            .url("http://$ip:$httpPort/ping")
                            .get()
                            .build()
                        fastLanProbeClient.newCall(req).execute().use { resp ->
                            if (resp.isSuccessful) {
                                val body = resp.body?.string() ?: ""
                                val json = JSONObject(body)
                                val version = json.optInt("v", 1)
                                val devId = json.optString("device_id", "")
                                val devName = json.optString("device_name", "Windows 电脑")
                                val idMatches = expectedDeviceId.isEmpty() || devId.isEmpty() || devId == expectedDeviceId
                                if (version >= 2 && idMatches && matched.compareAndSet(false, true)) {
                                    hitHere = true
                                    onHit(ip, devId.ifEmpty { expectedDeviceId }, devName, httpPort)
                                }
                            }
                        }
                    }
                } catch (_: Exception) {
                } finally {
                    if (!hitHere && remaining.decrementAndGet() == 0 && !matched.get()) {
                        onAllFailed()
                    }
                }
            }
        }
    }
}
