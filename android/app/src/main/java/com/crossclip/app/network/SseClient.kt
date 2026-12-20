package com.crossclip.app.network

import android.util.Log
import com.crossclip.app.util.DebugLogger
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class SseClient(
    private val onMessageReceived: (encrypted: String, hash: String, senderId: String) -> Unit,
    private val onConnectionChanged: (Boolean) -> Unit,
    private val onAuthRejected: (() -> Unit)? = null,
    private val onRateLimited: (() -> Unit)? = null
) {
    private val TAG = "CrossClipSSE"
    private val sessionGen = AtomicLong(0)
    @Volatile
    private var isClosed = false
    private var thread: Thread? = null
    @Volatile
    private var currentCall: Call? = null
    @Volatile
    private var currentResponse: okhttp3.Response? = null
    @Volatile
    var currentUrl: String = ""
        private set

    // 电脑端每 15 秒发送一次 ": keepalive" 心跳，读超时设为 35 秒兼顾移动网络/公网隧道偶发抖动
    private val client = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(35, TimeUnit.SECONDS)
        .connectionPool(okhttp3.ConnectionPool(2, 2, TimeUnit.MINUTES))
        .retryOnConnectionFailure(true)
        .build()

    fun connect(
        url: String,
        pinCode: String,
        deviceId: String = "android_phone",
        deviceName: String = "安卓手机"
    ) {
        disconnect(notifyChange = false)
        isClosed = false
        currentUrl = url
        val myGen = sessionGen.incrementAndGet()

        thread = Thread {
            Log.i(TAG, "正在建立 SSE 剪贴板加密长连接: $url")
            DebugLogger.log("SSE", "开始发起 SSE 加密长连接: $url (gen=$myGen)")
            var backoffMs = 1500L

            while (!isClosed && sessionGen.get() == myGen) {
                var call: Call? = null
                var response: okhttp3.Response? = null
                try {
                    val authCipher = HttpUploader.buildAuthCipher(pinCode, deviceId, deviceName, 18237)
                    val request = Request.Builder()
                        .url(url)
                        .header("Accept", "text/event-stream")
                        .header("Cache-Control", "no-cache")
                        .header("X-Auth-Cipher", authCipher)
                        .build()

                    call = client.newCall(request)
                    currentCall = call
                    response = call.execute()
                    currentResponse = response
                    if (sessionGen.get() != myGen || isClosed) {
                        break
                    }
                    if (response.isSuccessful) {
                        backoffMs = 1500L
                        onConnectionChanged(true)
                        DebugLogger.log("SSE", "SSE 长连接建立成功 ($url, 状态码: ${response.code})")
                        val source = response.body?.source()
                        if (source != null) {
                            while (!isClosed && sessionGen.get() == myGen && !source.exhausted()) {
                                val line = source.readUtf8Line() ?: break
                                if (isClosed || sessionGen.get() != myGen) break
                                if (line.startsWith("data: ")) {
                                    val data = line.substring(6).trim()
                                    if (data.isNotEmpty()) {
                                        try {
                                            val json = JSONObject(data)
                                            val enc = json.optString("encrypted", "")
                                            val hash = json.optString("hash", "")
                                            val sender = json.optString("sender_id", "电脑端")
                                            if (enc.isNotEmpty() && !isClosed && sessionGen.get() == myGen) {
                                                DebugLogger.log("SSE", "收到电脑端下发数据: hash=$hash, sender=$sender, 加密包长度=${enc.length}")
                                                onMessageReceived(enc, hash, sender)
                                            }
                                        } catch (e: Exception) {
                                            DebugLogger.log("SSE", "解析 data JSON 异常: ${e.message}")
                                        }
                                    }
                                } else if (line.startsWith(": ping") || line.startsWith(": keepalive")) {
                                    DebugLogger.log("SSE_PING", "收到电脑端保活心跳帧: $line")
                                }
                            }
                            DebugLogger.log("SSE", "电脑端 SSE 数据流已断开或退出 ($url)")
                            if (!isClosed && sessionGen.get() == myGen) {
                                onConnectionChanged(false)
                            }
                        }
                    } else if (response.code == 403) {
                        Log.w(TAG, "SSE 连接被拒绝 (403)，PIN 码不匹配")
                        DebugLogger.log("SSE", "SSE 连接被拒绝 (403)，PIN 码不匹配")
                        onAuthRejected?.invoke()
                        break
                    } else if (response.code == 429) {
                        Log.w(TAG, "SSE 连接触发限流锁定 (429)")
                        DebugLogger.log("SSE", "SSE 连接触发限流锁定 (429)")
                        onRateLimited?.invoke()
                        break
                    } else {
                        DebugLogger.log("SSE", "SSE 建立失败，HTTP 状态码: ${response.code}")
                        if (!isClosed && sessionGen.get() == myGen) {
                            onConnectionChanged(false)
                        }
                    }
                } catch (e: Exception) {
                    if (!isClosed && sessionGen.get() == myGen) {
                        Log.w(TAG, "SSE 连接异常断开: ${e.message}，将在 ${backoffMs}ms 后重试...")
                        DebugLogger.log("SSE", "SSE 异常断开 ($url): ${e.javaClass.simpleName}: ${e.message}，${backoffMs}ms 后重试")
                        onConnectionChanged(false)
                    }
                } finally {
                    try {
                        response?.close()
                    } catch (_: Exception) {}
                    if (currentResponse === response) {
                        currentResponse = null
                    }
                    if (currentCall === call) {
                        currentCall = null
                    }
                }
                if (!isClosed && sessionGen.get() == myGen) {
                    try {
                        Thread.sleep(backoffMs)
                    } catch (_: InterruptedException) {
                        break
                    }
                    backoffMs = (backoffMs * 2).coerceAtMost(15000L)
                }
            }
            DebugLogger.log("SSE", "SSE 接收循环退出 (gen=$myGen, isClosed=$isClosed)")
        }.apply {
            isDaemon = true
            name = "CrossClip-SSE-$myGen"
            start()
        }
    }

    fun disconnect(notifyChange: Boolean = true) {
        sessionGen.incrementAndGet()
        isClosed = true
        currentUrl = ""
        val callToCancel = currentCall
        val respToClose = currentResponse
        currentCall = null
        currentResponse = null
        try {
            callToCancel?.cancel()
        } catch (_: Exception) {}
        try {
            respToClose?.close()
        } catch (_: Exception) {}
        thread?.interrupt()
        thread = null
        if (notifyChange) {
            onConnectionChanged(false)
        }
        DebugLogger.log("SSE", "断开 SSE 长连接")
    }
}
