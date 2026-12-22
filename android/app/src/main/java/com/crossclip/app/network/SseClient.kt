package com.crossclip.app.network

import android.util.Log
import com.crossclip.app.crypto.CryptoUtil
import com.crossclip.app.util.DebugLogger
import okhttp3.Call
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

class SseClient(
    private val onTextReceived: (text: String, seq: Long, bootId: String, senderId: String) -> Unit,
    private val onConnectionChanged: (Boolean) -> Unit,
    private val onAuthRejected: (() -> Unit)? = null,
    private val onRateLimited: (() -> Unit)? = null
) {
    private val TAG = "CrossClipSSE"
    private val sessionGen = AtomicLong(0)
    private val lastReceivedSeq = AtomicLong(0)
    @Volatile
    private var currentBootId: String = ""
    private val seenNonces = ConcurrentHashMap<String, Long>()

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

    @Synchronized
    fun resetSeq(newSeq: Long = 0L, newBootId: String = "") {
        lastReceivedSeq.set(newSeq.coerceAtLeast(0L))
        currentBootId = newBootId
        seenNonces.clear()
    }

    private fun checkAndRecordNonce(nonce: String): Boolean {
        val trimmed = nonce.trim()
        if (trimmed.length !in 16..128) return false
        val now = System.currentTimeMillis()
        val cutoff = now - NONCE_TTL_MS
        if (seenNonces.size > 512) {
            seenNonces.entries.removeIf { it.value < cutoff }
        }
        if (seenNonces.size >= MAX_SEEN_NONCES) {
            seenNonces.entries.removeIf { it.value < cutoff }
            if (seenNonces.size >= MAX_SEEN_NONCES) {
                return false
            }
        }
        var accepted = false
        seenNonces.compute(trimmed) { _, prev ->
            if (prev == null || prev < cutoff) {
                accepted = true
                now
            } else {
                prev
            }
        }
        return accepted
    }

    @Synchronized
    fun connect(
        baseEventsUrl: String,
        secretKey: String,
        deviceId: String = "android_phone",
        deviceName: String = "安卓手机",
        initialLastSeq: Long = 0L,
        expectedBootId: String = ""
    ) {
        disconnectInternal(notifyChange = false)
        isClosed = false
        currentUrl = baseEventsUrl
        if (expectedBootId.isNotEmpty() && currentBootId.isNotEmpty() && expectedBootId != currentBootId) {
            lastReceivedSeq.set(initialLastSeq.coerceAtLeast(0L))
            currentBootId = expectedBootId
            seenNonces.clear()
        } else {
            if (expectedBootId.isNotEmpty()) currentBootId = expectedBootId
            if (initialLastSeq > lastReceivedSeq.get()) {
                lastReceivedSeq.set(initialLastSeq)
            }
        }
        val myGen = sessionGen.incrementAndGet()

        thread = Thread {
            Log.i(TAG, "正在建立 v2 SSE 加密长连接: $baseEventsUrl")
            DebugLogger.log("SSE", "发起 v2 SSE 长连接: $baseEventsUrl (gen=$myGen, lastSeq=${lastReceivedSeq.get()})")
            var backoffMs = 1500L

            while (!isClosed && sessionGen.get() == myGen) {
                var call: Call? = null
                var response: okhttp3.Response? = null
                try {
                    val (authCipher, _) = HttpUploader.buildAuthCipher(
                        secretKey,
                        CryptoUtil.AAD_AUTH_EVENTS,
                        deviceId,
                        deviceName
                    )
                    val seqNow = lastReceivedSeq.get()
                    val finalUrl = if (seqNow > 0) "$baseEventsUrl?last_seq=$seqNow" else baseEventsUrl
                    val reqBuilder = Request.Builder()
                        .url(finalUrl)
                        .header("Accept", "text/event-stream")
                        .header("Cache-Control", "no-cache")
                        .header("X-Auth-Cipher", authCipher)
                    if (seqNow > 0) {
                        reqBuilder.header("Last-Event-ID", seqNow.toString())
                    }

                    val req = reqBuilder.build()
                    val (sseClient, usedWifiBinding) = HttpUploader.createSseClientForUrl(baseEventsUrl, allowWifiBinding = true)
                    val initialCall = sseClient.newCall(req)
                    call = initialCall
                    currentCall = initialCall
                    val activeResponse = try {
                        initialCall.execute()
                    } catch (e: IOException) {
                        if (usedWifiBinding && !isClosed && sessionGen.get() == myGen) {
                            DebugLogger.log("SSE", "Wi-Fi 绑定 SSE 失败，回退普通 lanClient: ${e.message}")
                            val (fallbackClient, _) = HttpUploader.createSseClientForUrl(baseEventsUrl, allowWifiBinding = false)
                            val fallbackCall = fallbackClient.newCall(req)
                            call = fallbackCall
                            currentCall = fallbackCall
                            fallbackCall.execute()
                        } else {
                            throw e
                        }
                    }
                    response = activeResponse
                    currentResponse = activeResponse
                    if (sessionGen.get() != myGen || isClosed) break

                    if (activeResponse.isSuccessful) {
                        backoffMs = 1500L
                        onConnectionChanged(true)
                        DebugLogger.log("SSE", "v2 SSE 建立成功 ($finalUrl)")
                        val source = activeResponse.body?.source()
                        if (source != null) {
                            while (!isClosed && sessionGen.get() == myGen && !source.exhausted()) {
                                val line = try {
                                    source.readUtf8LineStrict(MAX_SSE_LINE_BYTES)
                                } catch (_: java.io.EOFException) {
                                    break
                                }
                                if (isClosed || sessionGen.get() != myGen) break
                                if (line.startsWith("data: ")) {
                                    val data = line.substring(6).trim()
                                    if (data.isNotEmpty()) {
                                        handleIncomingFrame(data, secretKey, myGen)
                                    }
                                }
                            }
                            DebugLogger.log("SSE", "SSE 数据流断开 ($baseEventsUrl)")
                            if (!isClosed && sessionGen.get() == myGen) {
                                onConnectionChanged(false)
                            }
                        }
                    } else if (activeResponse.code == 403) {
                        DebugLogger.log("SSE", "SSE 鉴权失败 (403)")
                        onAuthRejected?.invoke()
                        break
                    } else if (activeResponse.code == 429) {
                        DebugLogger.log("SSE", "SSE 触发防爆破限流 (429)")
                        onRateLimited?.invoke()
                        break
                    } else {
                        DebugLogger.log("SSE", "SSE 建立失败 HTTP ${activeResponse.code}")
                        if (!isClosed && sessionGen.get() == myGen) {
                            onConnectionChanged(false)
                        }
                    }
                } catch (e: Exception) {
                    if (!isClosed && sessionGen.get() == myGen) {
                        DebugLogger.log("SSE", "SSE 异常断开 ($baseEventsUrl): ${e.message}，${backoffMs}ms 后重试")
                        onConnectionChanged(false)
                    }
                } finally {
                    try { response?.close() } catch (_: Exception) {}
                    if (currentResponse === response) currentResponse = null
                    if (currentCall === call) currentCall = null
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
        }.apply {
            isDaemon = true
            name = "CrossClip-SSE-$myGen"
            start()
        }
    }

    private fun handleIncomingFrame(rawJson: String, secretKey: String, myGen: Long) {
        try {
            val envelope = JSONObject(rawJson)
            if (envelope.optInt("v", 1) != 2) return
            val outerSeq = envelope.optLong("seq", 0L)
            val senderId = envelope.optString("sender_id", "").trim()
            val encrypted = envelope.optString("encrypted", "").trim()
            if (outerSeq <= 0L || senderId.isEmpty() || encrypted.isEmpty()) return

            // 使用绑定了 seq 的 sseClipAad 解密，外层 seq 被篡改将直接 GCM 鉴权失败
            val decryptedJson = CryptoUtil.decryptWithDomain(
                encrypted,
                secretKey,
                CryptoUtil.DOMAIN_CLIP,
                CryptoUtil.sseClipAad(senderId, outerSeq)
            )
            val inner = JSONObject(decryptedJson)
            val innerSeq = inner.optLong("seq", -1L)
            val innerBootId = inner.optString("boot_id", "").trim()
            val text = inner.optString("text", "")
            val ts = inner.optLong("ts", 0L)
            val nonce = inner.optString("nonce", "")

            if (innerSeq != outerSeq) return

            val now = System.currentTimeMillis()
            if (kotlin.math.abs(now - ts) > 300_000L) {
                DebugLogger.log("SSE", "丢弃超时剪贴板帧")
                return
            }
            if (!checkAndRecordNonce(nonce)) {
                DebugLogger.log("SSE", "拦截重放剪贴板帧")
                return
            }

            // 检测到桌面端重启（boot_id 变更）时自动重置本地 seq 基线，彻底防止重启后丢消息
            if (innerBootId.isNotEmpty() && currentBootId.isNotEmpty() && innerBootId != currentBootId) {
                currentBootId = innerBootId
                lastReceivedSeq.set(0L)
            } else if (innerBootId.isNotEmpty() && currentBootId.isEmpty()) {
                currentBootId = innerBootId
            }

            if (innerSeq <= lastReceivedSeq.get()) {
                return
            }
            lastReceivedSeq.set(innerSeq)

            if (!isClosed && sessionGen.get() == myGen && text.isNotEmpty()) {
                DebugLogger.log("SSE", "解密下发剪贴板成功: seq=$innerSeq, len=${text.length}")
                onTextReceived(text, innerSeq, innerBootId, senderId)
            }
        } catch (e: Exception) {
            DebugLogger.log("SSE", "解密下发剪贴板失败: ${e.javaClass.simpleName}")
        }
    }

    @Synchronized
    fun disconnect(notifyChange: Boolean = true) {
        disconnectInternal(notifyChange)
    }

    private fun disconnectInternal(notifyChange: Boolean) {
        sessionGen.incrementAndGet()
        isClosed = true
        currentUrl = ""
        val callToCancel = currentCall
        val respToClose = currentResponse
        currentCall = null
        currentResponse = null
        try { callToCancel?.cancel() } catch (_: Exception) {}
        try { respToClose?.close() } catch (_: Exception) {}
        thread?.interrupt()
        thread = null
        if (notifyChange) {
            onConnectionChanged(false)
        }
    }

    companion object {
        private const val NONCE_TTL_MS = 360_000L
        private const val MAX_SEEN_NONCES = 2048
        private const val MAX_SSE_LINE_BYTES = 4L * 1024L * 1024L
    }
}
