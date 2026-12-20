package com.crossclip.app.network

import android.util.Log
import com.crossclip.app.crypto.CryptoUtil
import com.crossclip.app.util.DebugLogger
import org.json.JSONObject
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 手机端纯回环 HTTP 服务（仅绑定 127.0.0.1:18237），强制校验 256-bit 随机 X-IPC-Token。
 * 彻底阻断同设备其他第三方 App 通过本机回环向电脑端注入剪贴板内容。
 */
class LocalHttpServer(
    private val port: Int = 18237,
    private val ipcToken: String,
    private val onLocalDaemonClipReceived: ((text: String) -> Unit)? = null
) {
    private val TAG = "LocalHttpServer"
    private var serverSocket: ServerSocket? = null
    private val isRunning = AtomicBoolean(false)
    private val threadPool = ThreadPoolExecutor(
        2,
        4,
        30L,
        TimeUnit.SECONDS,
        ArrayBlockingQueue(16),
        ThreadPoolExecutor.AbortPolicy()
    )
    private var acceptThread: Thread? = null

    fun start() {
        if (isRunning.getAndSet(true)) return

        acceptThread = Thread {
            try {
                serverSocket = ServerSocket(port, 16, InetAddress.getByName("127.0.0.1")).apply {
                    reuseAddress = true
                }
                DebugLogger.log("LOCAL_HTTP", "受保护回环服务已启动: 127.0.0.1:$port")

                while (isRunning.get()) {
                    val clientSocket = try {
                        serverSocket?.accept() ?: break
                    } catch (_: Exception) {
                        if (!isRunning.get()) break
                        continue
                    }
                    try {
                        threadPool.execute { handleClient(clientSocket) }
                    } catch (_: java.util.concurrent.RejectedExecutionException) {
                        try { clientSocket.close() } catch (_: Exception) {}
                    }
                }
            } catch (e: Exception) {
                if (isRunning.get()) {
                    Log.e(TAG, "回环服务异常退出: ${e.message}")
                    DebugLogger.log("LOCAL_HTTP", "回环服务异常退出: ${e.message}", e)
                }
            }
        }.apply {
            isDaemon = true
            name = "CrossClip-LoopbackServer"
            start()
        }
    }

    private fun readAsciiLine(input: java.io.InputStream, maxBytes: Int = 8192): String? {
        val sb = java.io.ByteArrayOutputStream(128)
        var readAny = false
        var count = 0
        while (true) {
            val b = input.read()
            if (b == -1) return if (readAny) sb.toString(Charsets.UTF_8.name()) else null
            readAny = true
            if (b == '\n'.code) break
            if (b != '\r'.code) {
                if (++count > maxBytes) throw IllegalArgumentException("Header line too long")
                sb.write(b)
            }
        }
        return sb.toString(Charsets.UTF_8.name())
    }

    private fun readExactBytes(input: java.io.InputStream, length: Int): ByteArray {
        if (length < 0 || length > MAX_BODY_BYTES) {
            throw IllegalArgumentException("Invalid body length")
        }
        val buf = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val read = input.read(buf, offset, length - offset)
            if (read == -1) break
            offset += read
        }
        return if (offset == length) buf else buf.copyOf(offset)
    }

    private fun handleClient(socket: Socket) {
        val remoteIp = socket.inetAddress?.hostAddress ?: ""
        try {
            if (remoteIp != "127.0.0.1" && remoteIp != "::1") {
                socket.close()
                return
            }
            socket.soTimeout = 3000
            val rawInput = socket.getInputStream()
            val outputStream = socket.getOutputStream()

            val requestLine = readAsciiLine(rawInput) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val path = parts[1]

            var contentLength = 0
            var providedToken = ""
            var headerCount = 0
            while (true) {
                val line = readAsciiLine(rawInput) ?: break
                if (line.isEmpty()) break
                if (++headerCount > 32) {
                    sendResponse(outputStream, 400, "{\"error\":\"too_many_headers\"}")
                    return
                }
                val idx = line.indexOf(':')
                if (idx > 0) {
                    val key = line.substring(0, idx).trim().lowercase()
                    val value = line.substring(idx + 1).trim()
                    when (key) {
                        "content-length" -> contentLength = value.toIntOrNull() ?: -1
                        "x-ipc-token" -> providedToken = value
                    }
                }
            }

            if (!CryptoUtil.constantTimeEquals(ipcToken, providedToken)) {
                sendResponse(outputStream, 403, "{\"error\":\"unauthorized\"}")
                return
            }

            if (contentLength < 0 || contentLength > MAX_BODY_BYTES) {
                sendResponse(outputStream, 413, "{\"error\":\"payload_too_large\"}")
                return
            }

            val body = if (contentLength > 0) {
                String(readExactBytes(rawInput, contentLength), Charsets.UTF_8)
            } else ""

            when {
                path == "/local_clip" && method == "POST" -> {
                    try {
                        val json = JSONObject(body)
                        val text = json.optString("text", "")
                        if (text.isNotEmpty()) {
                            onLocalDaemonClipReceived?.invoke(text)
                        }
                        sendResponse(outputStream, 200, "{\"status\":\"ok\"}")
                    } catch (_: Exception) {
                        sendResponse(outputStream, 400, "{\"error\":\"invalid_json\"}")
                    }
                }
                path == "/ping" -> sendResponse(outputStream, 200, "{\"status\":\"pong\"}")
                else -> sendResponse(outputStream, 404, "{\"error\":\"not_found\"}")
            }
        } catch (_: Exception) {
        } finally {
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private fun sendResponse(out: OutputStream, code: Int, jsonBody: String) {
        val statusText = when (code) {
            200 -> "OK"
            400 -> "Bad Request"
            403 -> "Forbidden"
            413 -> "Payload Too Large"
            else -> "Not Found"
        }
        val bodyBytes = jsonBody.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 $code $statusText\r\n" +
            "Content-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${bodyBytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.UTF_8))
        out.write(bodyBytes)
        out.flush()
    }

    fun stop() {
        isRunning.set(false)
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
        acceptThread?.interrupt()
        acceptThread = null
        threadPool.shutdownNow()
    }

    companion object {
        private const val MAX_BODY_BYTES = 2 * 1024 * 1024
    }
}
