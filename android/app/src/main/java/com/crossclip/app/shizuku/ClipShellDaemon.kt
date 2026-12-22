package com.crossclip.app.shizuku

import android.content.ClipData
import android.os.Binder
import android.os.Build
import android.os.DeadObjectException
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.RemoteException
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 18240 本地回环二进制帧协议与双向 HMAC-SHA256 挑战握手编解码器。
 * 纯 JDK 实现（零 Android 运行时依赖），供 ClipShellDaemon、ShizukuPrivilegeHelper 与 JVM 单元测试共用。
 *
 * 帧格式（大端序）：[1B op][4B reqId][4B payloadLen (0..2MB)][payload]
 */
data class DaemonFrame(
    val op: Byte,
    val reqId: Int,
    val payload: ByteArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DaemonFrame) return false
        return op == other.op && reqId == other.reqId && payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int {
        var result = op.toInt()
        result = 31 * result + reqId
        result = 31 * result + payload.contentHashCode()
        return result
    }
}

data class DaemonAuthInfo(
    val version: Int,
    val uid: Int,
    val pid: Int
)

object DaemonFrameCodec {

    const val LEGACY_DAEMON_PORT = 18239
    const val DAEMON_PORT = 18240
    const val DAEMON_VERSION = 4

    const val FRAME_HEADER_SIZE = 9
    const val MAX_FRAME_PAYLOAD_BYTES = 2 * 1024 * 1024
    const val HANDSHAKE_TIMEOUT_MS = 3000
    const val PUSH_ACK_TIMEOUT_MS = 1000L

    const val NONCE_SIZE = 16
    const val HMAC_SIZE = 32
    const val CHALLENGE_PAYLOAD_SIZE = NONCE_SIZE + HMAC_SIZE
    const val AUTH_OK_PAYLOAD_SIZE = 12

    // 双向 HMAC 握手帧
    const val OP_HELLO: Byte = 0x00
    const val OP_CHALLENGE: Byte = 0x10
    const val OP_AUTH: Byte = 0x20
    const val OP_AUTH_OK: Byte = 0x30

    // 业务帧
    const val OP_CLIP_PUSH: Byte = 0x01
    const val OP_CLIP_PUSH_ACK: Byte = 0x11
    const val OP_CLIP_WRITE: Byte = 0x02
    const val OP_CLIP_WRITE_ACK: Byte = 0x12
    const val OP_CLIP_READ: Byte = 0x04
    const val OP_CLIP_READ_RESP: Byte = 0x14
    const val OP_GRACEFUL_SHUTDOWN: Byte = 0x06
    const val OP_SHUTDOWN_DAEMON: Byte = 0x07
    const val OP_PING: Byte = 0x08
    const val OP_PONG: Byte = 0x18

    val EMPTY_BYTES = ByteArray(0)

    private val DAEMON_DOMAIN_PREFIX = "daemon:".toByteArray(Charsets.UTF_8)
    private val APP_DOMAIN_PREFIX = "app:".toByteArray(Charsets.UTF_8)
    private val defaultRandom = SecureRandom()

    fun generateNonce(random: SecureRandom = defaultRandom): ByteArray {
        val nonce = ByteArray(NONCE_SIZE)
        random.nextBytes(nonce)
        return nonce
    }

    fun encodeFrame(op: Byte, reqId: Int, payload: ByteArray = EMPTY_BYTES): ByteArray {
        if (payload.size > MAX_FRAME_PAYLOAD_BYTES) {
            throw IllegalArgumentException("Payload too large: ${payload.size}")
        }
        val out = ByteArray(FRAME_HEADER_SIZE + payload.size)
        out[0] = op
        putIntBE(out, 1, reqId)
        putIntBE(out, 5, payload.size)
        if (payload.isNotEmpty()) {
            System.arraycopy(payload, 0, out, FRAME_HEADER_SIZE, payload.size)
        }
        return out
    }

    @Throws(IOException::class)
    fun writeFrame(output: OutputStream, op: Byte, reqId: Int, payload: ByteArray = EMPTY_BYTES) {
        if (payload.size > MAX_FRAME_PAYLOAD_BYTES) {
            throw IllegalArgumentException("Payload too large: ${payload.size}")
        }
        val header = ByteArray(FRAME_HEADER_SIZE)
        header[0] = op
        putIntBE(header, 1, reqId)
        putIntBE(header, 5, payload.size)
        output.write(header)
        if (payload.isNotEmpty()) {
            output.write(payload)
        }
        output.flush()
    }

    /**
     * 读取一帧完整二进制消息。
     * 若在帧起始字节遇到 EOF 返回 null；若帧头或载荷被截断抛 EOFException；
     * 若 payloadLen 越界（< 0 或 > maxPayloadBytes）抛 IllegalArgumentException。
     */
    @Throws(IOException::class)
    fun readFrame(
        input: InputStream,
        maxPayloadBytes: Int = MAX_FRAME_PAYLOAD_BYTES
    ): DaemonFrame? {
        val first = input.read()
        if (first == -1) return null

        val header = ByteArray(FRAME_HEADER_SIZE)
        header[0] = first.toByte()
        readExact(input, header, 1, FRAME_HEADER_SIZE - 1, "Truncated frame header")

        val op = header[0]
        val reqId = readIntBE(header, 1)
        val payloadLen = readIntBE(header, 5)
        if (payloadLen < 0 || payloadLen > maxPayloadBytes) {
            throw IllegalArgumentException("Invalid frame payload length: $payloadLen")
        }

        val payload = if (payloadLen == 0) {
            EMPTY_BYTES
        } else {
            ByteArray(payloadLen).also { buf ->
                readExact(input, buf, 0, payloadLen, "Truncated frame payload")
            }
        }
        return DaemonFrame(op, reqId, payload)
    }

    fun computeDaemonProof(ipcToken: String, appNonce: ByteArray): ByteArray {
        require(ipcToken.isNotEmpty()) { "ipcToken must not be empty" }
        require(appNonce.size == NONCE_SIZE) { "appNonce must be $NONCE_SIZE bytes" }
        return hmacSha256(ipcToken.toByteArray(Charsets.UTF_8), DAEMON_DOMAIN_PREFIX, appNonce)
    }

    fun computeAppProof(ipcToken: String, daemonNonce: ByteArray): ByteArray {
        require(ipcToken.isNotEmpty()) { "ipcToken must not be empty" }
        require(daemonNonce.size == NONCE_SIZE) { "daemonNonce must be $NONCE_SIZE bytes" }
        return hmacSha256(ipcToken.toByteArray(Charsets.UTF_8), APP_DOMAIN_PREFIX, daemonNonce)
    }

    fun buildChallengePayload(ipcToken: String, appNonce: ByteArray, daemonNonce: ByteArray): ByteArray {
        require(daemonNonce.size == NONCE_SIZE) { "daemonNonce must be $NONCE_SIZE bytes" }
        val proof = computeDaemonProof(ipcToken, appNonce)
        val out = ByteArray(CHALLENGE_PAYLOAD_SIZE)
        System.arraycopy(daemonNonce, 0, out, 0, NONCE_SIZE)
        System.arraycopy(proof, 0, out, NONCE_SIZE, HMAC_SIZE)
        return out
    }

    fun verifyChallengeAndExtractDaemonNonce(
        ipcToken: String,
        appNonce: ByteArray,
        challengePayload: ByteArray
    ): ByteArray? {
        if (ipcToken.isEmpty() || appNonce.size != NONCE_SIZE || challengePayload.size != CHALLENGE_PAYLOAD_SIZE) {
            return null
        }
        val daemonNonce = challengePayload.copyOfRange(0, NONCE_SIZE)
        val receivedProof = challengePayload.copyOfRange(NONCE_SIZE, CHALLENGE_PAYLOAD_SIZE)
        val expectedProof = computeDaemonProof(ipcToken, appNonce)
        return if (MessageDigest.isEqual(expectedProof, receivedProof)) daemonNonce else null
    }

    fun verifyAppAuth(ipcToken: String, daemonNonce: ByteArray, authPayload: ByteArray): Boolean {
        if (ipcToken.isEmpty() || daemonNonce.size != NONCE_SIZE || authPayload.size != HMAC_SIZE) {
            return false
        }
        val expectedProof = computeAppProof(ipcToken, daemonNonce)
        return MessageDigest.isEqual(expectedProof, authPayload)
    }

    fun encodeAuthOkPayload(version: Int, uid: Int, pid: Int): ByteArray {
        val out = ByteArray(AUTH_OK_PAYLOAD_SIZE)
        putIntBE(out, 0, version)
        putIntBE(out, 4, uid)
        putIntBE(out, 8, pid)
        return out
    }

    fun decodeAuthOkPayload(payload: ByteArray): DaemonAuthInfo? {
        if (payload.size != AUTH_OK_PAYLOAD_SIZE) return null
        return DaemonAuthInfo(
            version = readIntBE(payload, 0),
            uid = readIntBE(payload, 4),
            pid = readIntBE(payload, 8)
        )
    }

    /**
     * App 客户端双向 HMAC-SHA256 挑战握手：
     * 1. 发 HELLO(appNonce)
     * 2. 收 CHALLENGE(daemonNonce || HMAC(ipcToken, "daemon:" || appNonce)) 并校验
     * 3. 校验通过后发 AUTH(HMAC(ipcToken, "app:" || daemonNonce))
     * 4. 收 AUTH_OK(version, uid, pid)
     * 任意一步失败立即抛出 SecurityException / IOException，永不明文发送 ipcToken。
     */
    @Throws(IOException::class, SecurityException::class)
    fun performClientHandshake(
        input: InputStream,
        output: OutputStream,
        ipcToken: String,
        random: SecureRandom = defaultRandom
    ): DaemonAuthInfo {
        if (ipcToken.isEmpty()) throw SecurityException("Missing ipcToken")

        val appNonce = generateNonce(random)
        writeFrame(output, OP_HELLO, 0, appNonce)

        val challengeFrame = readFrame(input, CHALLENGE_PAYLOAD_SIZE)
            ?: throw EOFException("Daemon closed before CHALLENGE")
        if (challengeFrame.op != OP_CHALLENGE) {
            throw SecurityException("Unexpected handshake op from daemon: ${challengeFrame.op}")
        }
        val daemonNonce = verifyChallengeAndExtractDaemonNonce(ipcToken, appNonce, challengeFrame.payload)
            ?: throw SecurityException("Daemon HMAC challenge verification failed")

        val appProof = computeAppProof(ipcToken, daemonNonce)
        writeFrame(output, OP_AUTH, 0, appProof)

        val authOkFrame = readFrame(input, AUTH_OK_PAYLOAD_SIZE)
            ?: throw EOFException("Daemon closed before AUTH_OK")
        if (authOkFrame.op != OP_AUTH_OK) {
            throw SecurityException("Daemon rejected authentication: op=${authOkFrame.op}")
        }
        return decodeAuthOkPayload(authOkFrame.payload)
            ?: throw SecurityException("Malformed AUTH_OK payload")
    }

    /**
     * Daemon 服务端双向 HMAC-SHA256 挑战握手。
     * 任意一步校验失败返回 false，由调用方立刻关闭 Socket。
     */
    @Throws(IOException::class)
    fun performServerHandshake(
        input: InputStream,
        output: OutputStream,
        ipcToken: String,
        version: Int,
        uid: Int,
        pid: Int,
        random: SecureRandom = defaultRandom
    ): Boolean {
        if (ipcToken.isEmpty()) return false

        val helloFrame = readFrame(input, NONCE_SIZE) ?: return false
        if (helloFrame.op != OP_HELLO || helloFrame.payload.size != NONCE_SIZE) {
            return false
        }

        val daemonNonce = generateNonce(random)
        val challengePayload = buildChallengePayload(ipcToken, helloFrame.payload, daemonNonce)
        writeFrame(output, OP_CHALLENGE, 0, challengePayload)

        val authFrame = readFrame(input, HMAC_SIZE) ?: return false
        if (authFrame.op != OP_AUTH || !verifyAppAuth(ipcToken, daemonNonce, authFrame.payload)) {
            return false
        }

        val authOkPayload = encodeAuthOkPayload(version, uid, pid)
        writeFrame(output, OP_AUTH_OK, 0, authOkPayload)
        return true
    }

    private fun hmacSha256(key: ByteArray, prefix: ByteArray, body: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        mac.update(prefix)
        mac.update(body)
        return mac.doFinal()
    }

    @Throws(IOException::class)
    private fun readExact(input: InputStream, buf: ByteArray, offset: Int, length: Int, eofMsg: String) {
        var pos = offset
        val end = offset + length
        while (pos < end) {
            val n = input.read(buf, pos, end - pos)
            if (n == -1) throw EOFException(eofMsg)
            pos += n
        }
    }

    private fun putIntBE(dst: ByteArray, offset: Int, value: Int) {
        dst[offset] = (value ushr 24).toByte()
        dst[offset + 1] = (value ushr 16).toByte()
        dst[offset + 2] = (value ushr 8).toByte()
        dst[offset + 3] = value.toByte()
    }

    private fun readIntBE(src: ByteArray, offset: Int): Int {
        return ((src[offset].toInt() and 0xFF) shl 24) or
            ((src[offset + 1].toInt() and 0xFF) shl 16) or
            ((src[offset + 2].toInt() and 0xFF) shl 8) or
            (src[offset + 3].toInt() and 0xFF)
    }
}

/**
 * 运行在 UID 2000 (com.android.shell) 下的独立自存活剪贴板守护进程（v4 二进制回环长连）。
 *
 * - 端口 18240 单条持久化二进制长连 + 双向 HMAC-SHA256 挑战鉴权（永不传输明文 Token）
 * - 彻底消灭每 5 秒 sh -c pidof 轮询，改由长连意外 EOF 毫秒级触发指数退避拉活
 * - CLIP_PUSH 1000ms ACK 超时自动执行一次 am broadcast 解冻被 Freezer 冻结的主进程
 * - 支持 0x06 GRACEFUL_SHUTDOWN 暂停自动拉起与解冻，直到 App 下次主动连入并完成握手
 * - 拉起/重连前检查 java.class.path 指向的 base.apk 是否仍存在，0 fork 根治覆盖安装/卸载残留
 */
object ClipShellDaemon {

    const val LEGACY_DAEMON_PORT = DaemonFrameCodec.LEGACY_DAEMON_PORT
    const val DAEMON_PORT = DaemonFrameCodec.DAEMON_PORT
    const val DAEMON_VERSION = DaemonFrameCodec.DAEMON_VERSION

    private val PACKAGE_NAME_REGEX = Regex("^[a-zA-Z0-9._]+$")
    private const val SHELL_PACKAGE = "com.android.shell"
    private const val LISTENER_CLASS = "android.content.IOnPrimaryClipChangedListener"
    private const val LISTENER_STUB_CLASS = "android.content.IOnPrimaryClipChangedListener\$Stub"
    private const val LISTENER_DESCRIPTOR = "android.content.IOnPrimaryClipChangedListener"
    private const val METHOD_GET = "getPrimaryClip"
    private const val METHOD_SET = "setPrimaryClip"
    private const val METHOD_LISTENER = "addPrimaryClipChangedListener"
    private const val FAST_POLL_INTERVAL_MS = 800L
    private const val LOW_POWER_POLL_INTERVAL_MS = 30_000L
    private const val WAKEUP_BROADCAST_COOLDOWN_MS = 2_000L
    private val RESTART_BACKOFF_DELAYS_MS = longArrayOf(2_000L, 5_000L, 15_000L, 30_000L)
    private const val RESTART_LOW_FREQ_DELAY_MS = 60_000L
    private val HEX_CHARS = "0123456789abcdef".toCharArray()

    private enum class PollMode {
        NONE,
        FAST_800MS,
        LOW_POWER_30S
    }

    private class ClipboardProxyCache(
        val rawBinder: IBinder,
        val invokeClass: Class<*>,
        val proxy: Any
    )

    private class CachedGetCall(
        val method: Method,
        val args: Array<Any?>
    )

    private class CachedSetCall(
        val method: Method,
        private val argTemplate: Array<Any?>,
        private val clipDataIndices: IntArray
    ) {
        fun buildArgs(clipData: ClipData): Array<Any?> {
            val copy = argTemplate.copyOf()
            for (idx in clipDataIndices) {
                copy[idx] = clipData
            }
            return copy
        }

        companion object {
            fun from(method: Method, matchedArgs: Array<Any?>): CachedSetCall {
                val paramTypes = method.parameterTypes
                val indices = ArrayList<Int>(1)
                val template = matchedArgs.copyOf()
                for (i in paramTypes.indices) {
                    if (paramTypes[i] == ClipData::class.java) {
                        indices.add(i)
                        template[i] = null
                    }
                }
                return CachedSetCall(method, template, indices.toIntArray())
            }
        }
    }

    private class PowerManagerCache(
        val rawBinder: IBinder,
        val proxy: Any,
        val isInteractiveMethod: Method
    )

    private class PendingPushAck {
        val latch = CountDownLatch(1)
        val acknowledged = AtomicBoolean(false)

        fun complete(ok: Boolean) {
            acknowledged.set(ok)
            latch.countDown()
        }
    }

    private class ClientSession(
        val socket: Socket,
        val input: BufferedInputStream,
        val output: BufferedOutputStream
    ) {
        val closed = AtomicBoolean(false)
        val replacedByNewConnection = AtomicBoolean(false)
        val gracefulClosed = AtomicBoolean(false)
        val pendingPushAcks = ConcurrentHashMap<Int, PendingPushAck>()

        fun close() {
            if (!closed.compareAndSet(false, true)) return
            for (pending in pendingPushAcks.values) {
                pending.complete(false)
            }
            pendingPushAcks.clear()
            try {
                socket.close()
            } catch (_: Throwable) {}
        }
    }

    private val isRunning = AtomicBoolean(true)
    private val suppressAutoRestart = AtomicBoolean(false)
    private val hashStateLock = Any()
    private val writeGeneration = AtomicLong(0L)
    private val pushReqIdGenerator = AtomicInteger(1)
    private val activeSession = AtomicReference<ClientSession?>(null)
    private val serverSocketRef = AtomicReference<ServerSocket?>(null)
    private val lastWakeupBroadcastMs = AtomicLong(0L)

    @Volatile
    private var lastKnownHash = ""
    @Volatile
    private var targetAppPackage = "com.crossclip.app"
    @Volatile
    private var ipcToken = ""
    @Volatile
    private var listenerBinderRef: IBinder? = null
    @Volatile
    private var listenerRegistered = false
    @Volatile
    private var receivedRealCallback = false

    private val clipboardLock = Any()
    private val powerLock = Any()
    @Volatile
    private var cachedGetServiceMethod: Method? = null
    @Volatile
    private var cachedClipboardProxy: ClipboardProxyCache? = null
    @Volatile
    private var cachedGetCall: CachedGetCall? = null
    @Volatile
    private var cachedSetCall: CachedSetCall? = null
    @Volatile
    private var cachedPowerManager: PowerManagerCache? = null

    @Volatile
    private var clipExecutor: ScheduledExecutorService? = null
    @Volatile
    private var frameWriterExecutor: java.util.concurrent.ExecutorService? = null
    @Volatile
    private var restartExecutor: ScheduledExecutorService? = null

    private val pendingCallbackCheck = AtomicBoolean(false)
    private var fastPollListenerRetryTicks = 0
    @Volatile
    private var pollFuture: ScheduledFuture<*>? = null
    private var pollMode: PollMode = PollMode.NONE

    private val restartLock = Any()
    private var restartFuture: ScheduledFuture<*>? = null
    private var consecutiveRestartFailures = 0

    /**
     * 检查当前进程 classpath 指向的 APK 是否依然存在。
     * 覆盖安装后旧路径下的 base.apk 会被系统移除，卸载后亦不存在；
     * 通过纯文件 stat 0 fork 根治旧守护进程误拉与卸载残留。
     */
    fun checkClassPathApkExists(classPath: String?): Boolean {
        if (classPath.isNullOrBlank()) return true
        val trimmed = classPath.trim()
        if (!trimmed.contains(File.pathSeparatorChar)) {
            return File(trimmed).exists()
        }
        val entries = trimmed.split(File.pathSeparatorChar)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (entries.isEmpty()) return true
        val apkEntries = entries.filter { it.endsWith(".apk", ignoreCase = true) }
        if (apkEntries.isEmpty()) return true
        return apkEntries.any { File(it).exists() }
    }

    private fun exitIfApkMissing(reason: String): Boolean {
        val cp = System.getProperty("java.class.path") ?: ""
        if (cp.isNotBlank() && !checkClassPathApkExists(cp)) {
            System.err.println("[ClipShellDaemon] $reason: APK 路径已失效 ($cp)，优雅自退出")
            requestSelfExit()
            return true
        }
        return false
    }

    private fun requestSelfExit() {
        suppressAutoRestart.set(true)
        if (isRunning.compareAndSet(true, false)) {
            cancelPendingRestart()
            activeSession.getAndSet(null)?.close()
            try {
                serverSocketRef.getAndSet(null)?.close()
            } catch (_: Throwable) {}
        }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        if (args.isNotEmpty() && PACKAGE_NAME_REGEX.matches(args[0].trim())) {
            targetAppPackage = args[0].trim()
        }
        ipcToken = (System.getenv("CROSSCLIP_IPC_TOKEN") ?: "").trim()
        if (ipcToken.length < 32) {
            System.err.println("[ClipShellDaemon] 缺少有效 CROSSCLIP_IPC_TOKEN，拒绝无鉴权启动")
            return
        }
        if (exitIfApkMissing("启动自检")) {
            return
        }

        bypassHiddenApiRestrictions()

        @Suppress("DEPRECATION")
        if (Looper.myLooper() == null) {
            Looper.prepareMainLooper()
        }

        // 平滑版本迁移：先清理旧版 18239 HTTP 守护进程，再通知可能已存在的 18240 实例优雅退出
        shutdownLegacyHttpDaemon18239()
        shutdownExistingBinaryDaemon18240()

        val serverSocket = bindDaemonServerSocket() ?: return
        serverSocketRef.set(serverSocket)

        println(
            "[ClipShellDaemon] v$DAEMON_VERSION 已在 UID=${android.os.Process.myUid()} PID=${android.os.Process.myPid()} " +
                "启动，监听 127.0.0.1:$DAEMON_PORT"
        )

        // 初始化初始剪贴板哈希，避免刚启动时误触发一次旧剪贴板同步
        try {
            val initText = readSystemClipboardInternal()
            if (!initText.isNullOrEmpty()) {
                lastKnownHash = sha256(initText)
            }
        } catch (_: Throwable) {}

        // 1. 单线程串行剪贴板执行器（统一承载系统回调、读写请求与亮屏 30s 兜底）
        val serialClipExecutor = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "ClipShellDaemon-Clip").apply { isDaemon = true }
        }
        clipExecutor = serialClipExecutor

        // 2. 单线程串行帧写入器（保证所有发往客户端的帧严格顺序写入，零交错）
        val serialWriter = Executors.newSingleThreadExecutor { r ->
            Thread(r, "ClipShellDaemon-Writer").apply { isDaemon = true }
        }
        frameWriterExecutor = serialWriter

        // 3. 事件驱动拉活执行器（仅在意外 EOF / 冻结解冻时按需触发，零周期 pidof 轮询）
        val eventRestartExecutor = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "ClipShellDaemon-Restart").apply { isDaemon = true }
        }
        restartExecutor = eventRestartExecutor

        // 4. 注册系统级 IOnPrimaryClipChangedListener 回调
        listenerRegistered = registerSystemClipListener()

        // 5. 默认 800ms 快速轮询，收到真实系统回调后自动切入 30s 亮屏兜底模式
        serialClipExecutor.execute {
            val initialMode = if (listenerRegistered && receivedRealCallback) {
                PollMode.LOW_POWER_30S
            } else {
                PollMode.FAST_800MS
            }
            switchPollModeOnClipThread(initialMode)
        }

        // 6. 接受来自 CrossClip 主进程的 127.0.0.1:18240 二进制长连（有界握手池防止慢连接阻塞 accept）
        val handshakePool = java.util.concurrent.ThreadPoolExecutor(
            1,
            4,
            30L,
            TimeUnit.SECONDS,
            java.util.concurrent.ArrayBlockingQueue(8),
            { r -> Thread(r, "ClipShellDaemon-Conn").apply { isDaemon = true } },
            java.util.concurrent.ThreadPoolExecutor.AbortPolicy()
        )

        while (isRunning.get()) {
            try {
                val client = serverSocket.accept()
                try {
                    handshakePool.execute {
                        handleBinaryClient(client)
                    }
                } catch (_: java.util.concurrent.RejectedExecutionException) {
                    try { client.close() } catch (_: Throwable) {}
                }
            } catch (_: Throwable) {
                if (!isRunning.get()) break
            }
        }

        cleanupAllResources(serialClipExecutor, serialWriter, eventRestartExecutor, handshakePool, serverSocket)
    }

    private fun bindDaemonServerSocket(): ServerSocket? {
        var lastError: Throwable? = null
        repeat(3) { attempt ->
            try {
                return ServerSocket(DAEMON_PORT, 8, InetAddress.getByName("127.0.0.1")).apply {
                    reuseAddress = true
                }
            } catch (e: Throwable) {
                lastError = e
                if (attempt < 2) {
                    try { Thread.sleep(180) } catch (_: InterruptedException) {}
                }
            }
        }
        System.err.println("[ClipShellDaemon] 绑定本地端口 $DAEMON_PORT 失败: ${lastError?.message}")
        return null
    }

    private fun cleanupAllResources(
        serialClipExecutor: ScheduledExecutorService,
        serialWriter: java.util.concurrent.ExecutorService,
        eventRestartExecutor: ScheduledExecutorService,
        handshakePool: java.util.concurrent.ExecutorService,
        serverSocket: ServerSocket
    ) {
        try {
            pollFuture?.cancel(false)
            cancelPendingRestart()
            activeSession.getAndSet(null)?.close()
            serialClipExecutor.shutdownNow()
            clipExecutor = null
            serialWriter.shutdownNow()
            frameWriterExecutor = null
            eventRestartExecutor.shutdownNow()
            restartExecutor = null
            handshakePool.shutdownNow()
            serverSocket.close()
        } catch (_: Throwable) {}
    }

    private fun bypassHiddenApiRestrictions() {
        try {
            val vmRuntimeClass = Class.forName("dalvik.system.VMRuntime")
            val getRuntime = vmRuntimeClass.getDeclaredMethod("getRuntime")
            getRuntime.isAccessible = true
            val runtime = getRuntime.invoke(null)
            val setExemptions = vmRuntimeClass.getDeclaredMethod("setHiddenApiExemptions", Array<String>::class.java)
            setExemptions.isAccessible = true
            setExemptions.invoke(runtime, arrayOf("L"))
        } catch (_: Throwable) {}

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                org.lsposed.hiddenapibypass.HiddenApiBypass.addHiddenApiExemptions("L")
            }
        } catch (_: Throwable) {}
    }

    /**
     * 平滑迁移：向旧版 HTTP 守护进程端口 18239 发一次 POST /shutdown（200ms 超时忽略失败）。
     */
    private fun shutdownLegacyHttpDaemon18239() {
        try {
            val url = URL("http://127.0.0.1:$LEGACY_DAEMON_PORT/shutdown")
            val conn = url.openConnection() as HttpURLConnection
            conn.connectTimeout = 200
            conn.readTimeout = 200
            conn.requestMethod = "POST"
            if (ipcToken.isNotEmpty()) {
                conn.setRequestProperty("X-IPC-Token", ipcToken)
            }
            conn.responseCode
            conn.disconnect()
        } catch (_: Throwable) {}
    }

    /**
     * 向已有 18240 二进制守护进程完成双向 HMAC 握手后发送 0x07 SHUTDOWN_DAEMON。
     */
    private fun shutdownExistingBinaryDaemon18240() {
        var sock: Socket? = null
        try {
            sock = Socket()
            sock.tcpNoDelay = true
            sock.connect(InetSocketAddress("127.0.0.1", DAEMON_PORT), 250)
            sock.soTimeout = 400
            val input = BufferedInputStream(sock.getInputStream())
            val output = BufferedOutputStream(sock.getOutputStream())
            DaemonFrameCodec.performClientHandshake(input, output, ipcToken)
            DaemonFrameCodec.writeFrame(output, DaemonFrameCodec.OP_SHUTDOWN_DAEMON, 0)
            try { Thread.sleep(150) } catch (_: InterruptedException) {}
        } catch (_: Throwable) {
        } finally {
            try { sock?.close() } catch (_: Throwable) {}
        }
    }

    private fun handleBinaryClient(socket: Socket) {
        if (exitIfApkMissing("收到重连前检查")) {
            try { socket.close() } catch (_: Throwable) {}
            return
        }
        val remoteAddr = socket.inetAddress?.hostAddress ?: ""
        if (remoteAddr != "127.0.0.1" && remoteAddr != "::1") {
            try { socket.close() } catch (_: Throwable) {}
            return
        }

        var session: ClientSession? = null
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = DaemonFrameCodec.HANDSHAKE_TIMEOUT_MS
            val input = BufferedInputStream(socket.getInputStream(), 8192)
            val output = BufferedOutputStream(socket.getOutputStream(), 8192)

            val authOk = DaemonFrameCodec.performServerHandshake(
                input = input,
                output = output,
                ipcToken = ipcToken,
                version = DAEMON_VERSION,
                uid = android.os.Process.myUid(),
                pid = android.os.Process.myPid()
            )
            if (!authOk) {
                try { socket.close() } catch (_: Throwable) {}
                return
            }

            // 握手成功后切换为静默阻塞读，零 CPU 轮询
            socket.soTimeout = 0
            val newSession = ClientSession(socket, input, output)
            session = newSession

            // 替换旧活动连接（标记为正常替换，防止旧连接退出时误触发 EOF 拉起）
            val previous = activeSession.getAndSet(newSession)
            if (previous != null) {
                previous.replacedByNewConnection.set(true)
                previous.close()
            }

            // App 主动连入并完成双向鉴权：恢复自动拉活状态并重置退避计数
            suppressAutoRestart.set(false)
            resetRestartBackoffOnConnected()

            // 连回后在剪贴板线程补检一次：确保解冻/拉起期间挂起的剪贴板变化立即补推，同时若监听未注册则顺带补注册
            clipExecutor?.let { exec ->
                if (isRunning.get() && !exec.isShutdown) {
                    try {
                        exec.execute {
                            if (!listenerRegistered || listenerBinderRef == null) {
                                listenerRegistered = registerSystemClipListener()
                                if (listenerRegistered && receivedRealCallback) {
                                    switchPollModeOnClipThread(PollMode.LOW_POWER_30S)
                                }
                            }
                            checkClipboardAndNotify()
                        }
                    } catch (_: Throwable) {}
                }
            }

            // 持续读取来自 App 的业务帧
            while (isRunning.get() && !newSession.closed.get()) {
                val frame = DaemonFrameCodec.readFrame(input) ?: break
                handleAuthenticatedFrame(newSession, frame)
            }
        } catch (_: Throwable) {
        } finally {
            val finishedSession = session
            if (finishedSession != null) {
                finishedSession.close()
                val wasActive = activeSession.compareAndSet(finishedSession, null)
                if (wasActive &&
                    isRunning.get() &&
                    !finishedSession.replacedByNewConnection.get() &&
                    !finishedSession.gracefulClosed.get() &&
                    !suppressAutoRestart.get()
                ) {
                    // 意外 EOF：毫秒级触发事件驱动拉起（带指数退避与 APK 存在检查）
                    onUnexpectedSessionEof()
                }
            } else {
                try { socket.close() } catch (_: Throwable) {}
            }
        }
    }

    private fun handleAuthenticatedFrame(session: ClientSession, frame: DaemonFrame) {
        when (frame.op) {
            DaemonFrameCodec.OP_CLIP_PUSH_ACK -> {
                session.pendingPushAcks.remove(frame.reqId)?.complete(true)
            }

            DaemonFrameCodec.OP_PING -> {
                writeFrameAsync(session, DaemonFrameCodec.OP_PONG, frame.reqId)
            }

            DaemonFrameCodec.OP_CLIP_READ -> {
                val reqId = frame.reqId
                val exec = clipExecutor
                if (exec == null || exec.isShutdown) {
                    writeFrameAsync(session, DaemonFrameCodec.OP_CLIP_READ_RESP, reqId)
                    return
                }
                try {
                    exec.execute {
                        val text = try {
                            readSystemClipboardInternal() ?: ""
                        } catch (_: Throwable) {
                            ""
                        }
                        writeFrameAsync(
                            session,
                            DaemonFrameCodec.OP_CLIP_READ_RESP,
                            reqId,
                            text.toByteArray(Charsets.UTF_8)
                        )
                    }
                } catch (_: Throwable) {
                    writeFrameAsync(session, DaemonFrameCodec.OP_CLIP_READ_RESP, reqId)
                }
            }

            DaemonFrameCodec.OP_CLIP_WRITE -> {
                val reqId = frame.reqId
                val text = String(frame.payload, Charsets.UTF_8)
                val exec = clipExecutor
                if (exec == null || exec.isShutdown) {
                    writeFrameAsync(session, DaemonFrameCodec.OP_CLIP_WRITE_ACK, reqId, byteArrayOf(0))
                    return
                }
                try {
                    exec.execute {
                        val ok = try {
                            writeSystemClipboardWithVerify(text)
                        } catch (_: Throwable) {
                            false
                        }
                        writeFrameAsync(
                            session,
                            DaemonFrameCodec.OP_CLIP_WRITE_ACK,
                            reqId,
                            byteArrayOf(if (ok) 1 else 0)
                        )
                    }
                } catch (_: Throwable) {
                    writeFrameAsync(session, DaemonFrameCodec.OP_CLIP_WRITE_ACK, reqId, byteArrayOf(0))
                }
            }

            DaemonFrameCodec.OP_GRACEFUL_SHUTDOWN -> {
                // App 显式要求静默暂停：停止 EOF 拉起与 am broadcast 解冻，直到下次主动连入握手恢复
                suppressAutoRestart.set(true)
                session.gracefulClosed.set(true)
                cancelPendingRestart()
            }

            DaemonFrameCodec.OP_SHUTDOWN_DAEMON -> {
                // 优雅退出整个守护进程
                session.gracefulClosed.set(true)
                requestSelfExit()
            }
        }
    }

    private fun writeFrameAsync(
        session: ClientSession,
        op: Byte,
        reqId: Int,
        payload: ByteArray = DaemonFrameCodec.EMPTY_BYTES
    ) {
        val writer = frameWriterExecutor ?: return
        if (!isRunning.get() || writer.isShutdown || session.closed.get()) return
        try {
            writer.execute {
                writeFrameOnWriterThread(session, op, reqId, payload)
            }
        } catch (_: Throwable) {}
    }

    private fun writeFrameSync(
        session: ClientSession,
        op: Byte,
        reqId: Int,
        payload: ByteArray,
        timeoutMs: Long = 500L
    ): Boolean {
        val writer = frameWriterExecutor ?: return false
        if (!isRunning.get() || writer.isShutdown || session.closed.get()) return false
        return try {
            val future = writer.submit<Boolean> {
                writeFrameOnWriterThread(session, op, reqId, payload)
            }
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
            false
        }
    }

    private fun writeFrameOnWriterThread(
        session: ClientSession,
        op: Byte,
        reqId: Int,
        payload: ByteArray
    ): Boolean {
        if (session.closed.get()) return false
        return try {
            DaemonFrameCodec.writeFrame(session.output, op, reqId, payload)
            true
        } catch (_: Throwable) {
            session.close()
            false
        }
    }

    // --- 事件驱动拉活与解冻（彻底替代每 5 秒 pidof 轮询）---

    private fun resetRestartBackoffOnConnected() {
        synchronized(restartLock) {
            consecutiveRestartFailures = 0
            restartFuture?.cancel(false)
            restartFuture = null
        }
    }

    private fun cancelPendingRestart() {
        synchronized(restartLock) {
            restartFuture?.cancel(false)
            restartFuture = null
        }
    }

    private fun onUnexpectedSessionEof() {
        if (!isRunning.get() || suppressAutoRestart.get()) return
        if (exitIfApkMissing("EOF 拉活前检查")) return
        val exec = restartExecutor ?: return
        if (exec.isShutdown) return

        synchronized(restartLock) {
            if (restartFuture != null && !restartFuture!!.isDone) {
                return
            }
            consecutiveRestartFailures = 0
            restartFuture = exec.schedule({
                performEventDrivenRestartStep()
            }, 0L, TimeUnit.MILLISECONDS)
        }
    }

    private fun performEventDrivenRestartStep() {
        if (!isRunning.get() || suppressAutoRestart.get()) return
        if (activeSession.get() != null) {
            resetRestartBackoffOnConnected()
            return
        }
        if (exitIfApkMissing("拉起主服务前检查")) return

        launchSyncForegroundService()

        val exec = restartExecutor ?: return
        if (!isRunning.get() || exec.isShutdown || suppressAutoRestart.get()) return

        synchronized(restartLock) {
            if (activeSession.get() != null || suppressAutoRestart.get() || !isRunning.get()) {
                consecutiveRestartFailures = 0
                restartFuture = null
                return
            }
            val delayMs = if (consecutiveRestartFailures < RESTART_BACKOFF_DELAYS_MS.size) {
                RESTART_BACKOFF_DELAYS_MS[consecutiveRestartFailures]
            } else {
                RESTART_LOW_FREQ_DELAY_MS
            }
            consecutiveRestartFailures++
            restartFuture = exec.schedule({
                performEventDrivenRestartStep()
            }, delayMs, TimeUnit.MILLISECONDS)
        }
    }

    private fun waitProcessSafe(proc: java.lang.Process, timeoutSec: Long) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            proc.waitFor(timeoutSec, TimeUnit.SECONDS)
        } else {
            proc.waitFor()
        }
    }

    private fun launchSyncForegroundService() {
        val startAction = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            "start-foreground-service"
        } else {
            "startservice"
        }
        try {
            val proc = Runtime.getRuntime().exec(
                arrayOf(
                    "/system/bin/am",
                    startAction,
                    "-n",
                    "$targetAppPackage/com.crossclip.app.service.SyncForegroundService",
                    "-f",
                    "0x10000020"
                )
            )
            waitProcessSafe(proc, 3L)
        } catch (_: Throwable) {
            try {
                val proc = Runtime.getRuntime().exec(
                    arrayOf(
                        "am",
                        startAction,
                        "-n",
                        "$targetAppPackage/com.crossclip.app.service.SyncForegroundService",
                        "-f",
                        "0x10000020"
                    )
                )
                waitProcessSafe(proc, 3L)
            } catch (_: Throwable) {}
        }
    }

    private fun sendWakeupBroadcastWithCooldown() {
        if (!isRunning.get() || suppressAutoRestart.get()) return
        if (exitIfApkMissing("发送解冻广播前检查")) return
        val now = System.currentTimeMillis()
        val prev = lastWakeupBroadcastMs.get()
        if (now - prev < WAKEUP_BROADCAST_COOLDOWN_MS) return
        if (!lastWakeupBroadcastMs.compareAndSet(prev, now)) return

        try {
            val proc = Runtime.getRuntime().exec(
                arrayOf(
                    "/system/bin/am",
                    "broadcast",
                    "-a",
                    "com.crossclip.app.WAKEUP",
                    "-p",
                    targetAppPackage,
                    "-f",
                    "0x10000020",
                    "--receiver-foreground"
                )
            )
            waitProcessSafe(proc, 2L)
        } catch (_: Throwable) {
            try {
                val proc = Runtime.getRuntime().exec(
                    arrayOf(
                        "am",
                        "broadcast",
                        "-a",
                        "com.crossclip.app.WAKEUP",
                        "-p",
                        targetAppPackage,
                        "-f",
                        "0x10000020",
                        "--receiver-foreground"
                    )
                )
                waitProcessSafe(proc, 2L)
            } catch (_: Throwable) {}
        }
    }

    // --- 系统 IClipboard / IPowerManager 缓存代理与回调（保留 Wave 1 已验证逻辑）---

    private fun getSystemServiceBinder(serviceName: String): IBinder? {
        return try {
            val getService = cachedGetServiceMethod ?: Class.forName("android.os.ServiceManager")
                .getDeclaredMethod("getService", String::class.java)
                .apply { isAccessible = true }
                .also { cachedGetServiceMethod = it }
            getService.invoke(null, serviceName) as? IBinder
        } catch (_: Throwable) {
            null
        }
    }

    private fun isBinderAliveSafe(binder: IBinder): Boolean {
        return try {
            binder.isBinderAlive
        } catch (_: Throwable) {
            false
        }
    }

    private fun isBinderRemoteException(t: Throwable): Boolean {
        var cur: Throwable? = t
        var depth = 0
        while (cur != null && depth < 8) {
            if (cur is DeadObjectException || cur is RemoteException) {
                return true
            }
            cur = if (cur is InvocationTargetException) cur.targetException else cur.cause
            depth++
        }
        return false
    }

    private fun findZeroArgMethod(clazz: Class<*>, name: String): Method? {
        clazz.declaredMethods.firstOrNull { it.name == name && it.parameterTypes.isEmpty() }?.let { return it }
        clazz.methods.firstOrNull { it.name == name && it.parameterTypes.isEmpty() }?.let { return it }
        return null
    }

    private fun clearClipboardCache() {
        synchronized(clipboardLock) {
            cachedClipboardProxy = null
            cachedGetCall = null
            cachedSetCall = null
        }
    }

    private fun getClipboardProxy(forceRefresh: Boolean = false): ClipboardProxyCache? {
        if (!forceRefresh) {
            val cached = cachedClipboardProxy
            if (cached != null && isBinderAliveSafe(cached.rawBinder)) {
                return cached
            }
        }
        return synchronized(clipboardLock) {
            if (!forceRefresh) {
                val cached = cachedClipboardProxy
                if (cached != null && isBinderAliveSafe(cached.rawBinder)) {
                    return@synchronized cached
                }
            }
            cachedClipboardProxy = null
            cachedGetCall = null
            cachedSetCall = null
            try {
                val rawBinder = getSystemServiceBinder("clipboard") ?: return@synchronized null
                val stubClass = Class.forName("android.content.IClipboard\$Stub")
                val asInterface = stubClass.getDeclaredMethod("asInterface", IBinder::class.java)
                asInterface.isAccessible = true
                val proxy = asInterface.invoke(null, rawBinder) ?: return@synchronized null
                val invokeClass = proxy.javaClass.declaredMethods
                    .firstOrNull { it.name == METHOD_GET || it.name == METHOD_SET }
                    ?.declaringClass ?: proxy.javaClass
                ClipboardProxyCache(rawBinder, invokeClass, proxy).also {
                    cachedClipboardProxy = it
                }
            } catch (_: Throwable) {
                null
            }
        }
    }

    private fun getPowerManagerCache(forceRefresh: Boolean = false): PowerManagerCache? {
        if (!forceRefresh) {
            val cached = cachedPowerManager
            if (cached != null && isBinderAliveSafe(cached.rawBinder)) {
                return cached
            }
        }
        return synchronized(powerLock) {
            if (!forceRefresh) {
                val cached = cachedPowerManager
                if (cached != null && isBinderAliveSafe(cached.rawBinder)) {
                    return@synchronized cached
                }
            }
            cachedPowerManager = null
            try {
                val rawBinder = getSystemServiceBinder("power") ?: return@synchronized null
                val stubClass = Class.forName("android.os.IPowerManager\$Stub")
                val asInterface = stubClass.getDeclaredMethod("asInterface", IBinder::class.java)
                asInterface.isAccessible = true
                val proxy = asInterface.invoke(null, rawBinder) ?: return@synchronized null
                val method = findZeroArgMethod(proxy.javaClass, "isInteractive")
                    ?: findZeroArgMethod(proxy.javaClass, "isScreenOn")
                    ?: return@synchronized null
                method.isAccessible = true
                PowerManagerCache(rawBinder, proxy, method).also {
                    cachedPowerManager = it
                }
            } catch (_: Throwable) {
                null
            }
        }
    }

    private fun isScreenInteractive(allowRetry: Boolean = true): Boolean {
        val cache = getPowerManagerCache(forceRefresh = !allowRetry) ?: return true
        return try {
            (cache.isInteractiveMethod.invoke(cache.proxy) as? Boolean) ?: true
        } catch (_: Throwable) {
            synchronized(powerLock) {
                cachedPowerManager = null
            }
            if (allowRetry) {
                isScreenInteractive(allowRetry = false)
            } else {
                true
            }
        }
    }

    private fun extractClipDataText(clip: ClipData): String? {
        for (i in 0 until clip.itemCount) {
            val item = clip.getItemAt(i) ?: continue
            val direct = item.text?.toString()
            if (!direct.isNullOrEmpty()) return direct
            val uriStr = item.uri?.toString()
            if (!uriStr.isNullOrEmpty()) return uriStr
            val coerced = try {
                item.coerceToText(null)?.toString()
            } catch (_: Throwable) {
                null
            }
            if (!coerced.isNullOrEmpty()) return coerced
        }
        return null
    }

    private fun readSystemClipboardInternal(): String? {
        val proxyCache = getClipboardProxy(forceRefresh = false) ?: return null
        val cachedGet = cachedGetCall
        if (cachedGet != null) {
            try {
                val res = cachedGet.method.invoke(proxyCache.proxy, *cachedGet.args)
                return if (res is ClipData && res.itemCount > 0) {
                    val text = extractClipDataText(res)
                    if (!text.isNullOrEmpty()) text else null
                } else {
                    null
                }
            } catch (_: Throwable) {
                clearClipboardCache()
                return readSystemClipboardByFullProbe(forceRefreshProxy = true)
            }
        }
        return readSystemClipboardByFullProbe(forceRefreshProxy = false)
    }

    private fun readSystemClipboardByFullProbe(forceRefreshProxy: Boolean): String? {
        val proxyCache = getClipboardProxy(forceRefresh = forceRefreshProxy) ?: return null
        var sawRemoteError = false
        val methods = proxyCache.invokeClass.declaredMethods.filter { it.name == METHOD_GET }
        for (method in methods) {
            method.isAccessible = true
            for (args in buildCandidatesForDaemon(method, null, null)) {
                val argsArray = args.toTypedArray()
                try {
                    val res = method.invoke(proxyCache.proxy, *argsArray)
                    if (res is ClipData && res.itemCount > 0) {
                        val text = extractClipDataText(res)
                        if (!text.isNullOrEmpty()) {
                            cachedGetCall = CachedGetCall(method, argsArray)
                            return text
                        }
                    }
                } catch (e: Throwable) {
                    if (isBinderRemoteException(e)) {
                        sawRemoteError = true
                    }
                }
            }
        }
        if (sawRemoteError && !forceRefreshProxy) {
            clearClipboardCache()
            return readSystemClipboardByFullProbe(forceRefreshProxy = true)
        }
        return null
    }

    private fun writeSystemClipboardWithVerify(text: String): Boolean {
        if (text.isEmpty()) return false
        val clipData = ClipData.newPlainText("CrossClip", text)
        val targetHash = sha256(text)

        val myGen: Long
        val prevHash: String
        synchronized(hashStateLock) {
            myGen = writeGeneration.incrementAndGet()
            prevHash = lastKnownHash
            lastKnownHash = targetHash
        }

        val ok = performWriteWithVerify(clipData, text)
        synchronized(hashStateLock) {
            if (writeGeneration.get() == myGen) {
                lastKnownHash = if (ok) targetHash else prevHash
            }
        }
        return ok
    }

    private fun performWriteWithVerify(clipData: ClipData, text: String): Boolean {
        val proxyCache = getClipboardProxy(forceRefresh = false) ?: return false
        val cachedSet = cachedSetCall
        if (cachedSet != null) {
            try {
                val args = cachedSet.buildArgs(clipData)
                cachedSet.method.invoke(proxyCache.proxy, *args)
                val readBack = readSystemClipboardInternal()
                if (readBack == text) {
                    return true
                }
            } catch (_: Throwable) {}
            clearClipboardCache()
            return performWriteByFullProbe(clipData, text, forceRefreshProxy = true)
        }
        return performWriteByFullProbe(clipData, text, forceRefreshProxy = false)
    }

    private fun performWriteByFullProbe(
        clipData: ClipData,
        text: String,
        forceRefreshProxy: Boolean
    ): Boolean {
        val proxyCache = getClipboardProxy(forceRefresh = forceRefreshProxy) ?: return false
        var sawRemoteError = false
        val methods = proxyCache.invokeClass.declaredMethods.filter { it.name == METHOD_SET }
        for (method in methods) {
            method.isAccessible = true
            for (args in buildCandidatesForDaemon(method, clipData, null)) {
                val argsArray = args.toTypedArray()
                try {
                    method.invoke(proxyCache.proxy, *argsArray)
                    val readBack = readSystemClipboardInternal()
                    if (readBack == text) {
                        cachedSetCall = CachedSetCall.from(method, argsArray)
                        return true
                    }
                } catch (e: Throwable) {
                    if (isBinderRemoteException(e)) {
                        sawRemoteError = true
                    }
                }
            }
        }
        if (sawRemoteError && !forceRefreshProxy) {
            clearClipboardCache()
            return performWriteByFullProbe(clipData, text, forceRefreshProxy = true)
        }
        return false
    }

    private fun registerSystemClipListener(forceRefreshProxy: Boolean = false): Boolean {
        val proxyCache = getClipboardProxy(forceRefresh = forceRefreshProxy) ?: return false
        val invokeClass = proxyCache.invokeClass
        val proxy = proxyCache.proxy
        return try {
            val binder = object : Binder() {
                override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                    if (code == IBinder.FIRST_CALL_TRANSACTION) {
                        try {
                            data.enforceInterface(LISTENER_DESCRIPTOR)
                        } catch (_: Throwable) {}
                        if (listenerBinderRef === this) {
                            dispatchSystemClipCallback()
                        }
                        reply?.writeNoException()
                        return true
                    }
                    return super.onTransact(code, data, reply, flags)
                }
            }

            val listenerProxy: Any = try {
                val stubClass = Class.forName(LISTENER_STUB_CLASS)
                val asInterface = stubClass.getDeclaredMethod("asInterface", IBinder::class.java)
                asInterface.isAccessible = true
                asInterface.invoke(null, binder)
            } catch (_: Throwable) {
                val listenerMethod = invokeClass.declaredMethods.firstOrNull { it.name == METHOD_LISTENER }
                val listenerIf = listenerMethod?.parameterTypes?.firstOrNull {
                    it.isInterface && (it.name == LISTENER_CLASS || it.name.contains("PrimaryClipChanged"))
                } ?: return false
                Proxy.newProxyInstance(
                    listenerIf.classLoader,
                    arrayOf(listenerIf, IBinder::class.java)
                ) { _, method, _ ->
                    if (method.name == "asBinder") binder else null
                }
            } ?: return false

            var sawRemoteError = false
            val methods = invokeClass.declaredMethods.filter { it.name == METHOD_LISTENER }
            for (method in methods) {
                method.isAccessible = true
                for (args in buildCandidatesForDaemon(method, null, listenerProxy)) {
                    try {
                        method.invoke(proxy, *args.toTypedArray())
                        listenerBinderRef = binder
                        return true
                    } catch (e: Throwable) {
                        if (isBinderRemoteException(e)) {
                            sawRemoteError = true
                        }
                    }
                }
            }
            if (sawRemoteError && !forceRefreshProxy) {
                clearClipboardCache()
                return registerSystemClipListener(forceRefreshProxy = true)
            }
            false
        } catch (_: Throwable) {
            false
        }
    }

    private fun dispatchSystemClipCallback() {
        val executor = clipExecutor ?: return
        if (!isRunning.get() || executor.isShutdown) return
        if (!pendingCallbackCheck.compareAndSet(false, true)) {
            return
        }
        try {
            executor.execute {
                pendingCallbackCheck.set(false)
                try {
                    handleRealSystemCallback()
                } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {
            pendingCallbackCheck.set(false)
        }
    }

    private fun handleRealSystemCallback() {
        receivedRealCallback = true
        if (listenerRegistered && receivedRealCallback && pollMode != PollMode.LOW_POWER_30S) {
            switchPollModeOnClipThread(PollMode.LOW_POWER_30S)
        }
        checkClipboardAndNotify()
    }

    private fun switchPollModeOnClipThread(targetMode: PollMode) {
        val executor = clipExecutor ?: return
        if (!isRunning.get() || executor.isShutdown) return
        val existing = pollFuture
        if (pollMode == targetMode && existing != null && !existing.isCancelled) return

        existing?.cancel(false)
        pollFuture = null
        pollMode = targetMode

        pollFuture = when (targetMode) {
            PollMode.FAST_800MS -> executor.scheduleWithFixedDelay({
                try {
                    if (!listenerRegistered || listenerBinderRef == null) {
                        if (++fastPollListenerRetryTicks >= 15) {
                            fastPollListenerRetryTicks = 0
                            listenerRegistered = registerSystemClipListener()
                        }
                    }
                    checkClipboardAndNotify()
                } catch (_: Throwable) {}
            }, FAST_POLL_INTERVAL_MS, FAST_POLL_INTERVAL_MS, TimeUnit.MILLISECONDS)

            PollMode.LOW_POWER_30S -> executor.scheduleWithFixedDelay({
                try {
                    runLowPowerFallbackCheck()
                } catch (_: Throwable) {}
            }, LOW_POWER_POLL_INTERVAL_MS, LOW_POWER_POLL_INTERVAL_MS, TimeUnit.MILLISECONDS)

            PollMode.NONE -> null
        }
    }

    private fun runLowPowerFallbackCheck() {
        // 息屏时直接跳过，0 次剪贴板读取与哈希
        if (!isScreenInteractive()) {
            return
        }
        if (exitIfApkMissing("亮屏兜底自检")) {
            return
        }
        val detectedMissedChange = checkClipboardAndNotify()
        if (detectedMissedChange) {
            receivedRealCallback = false
            switchPollModeOnClipThread(PollMode.FAST_800MS)
            listenerRegistered = registerSystemClipListener()
        }
    }

    private fun checkClipboardAndNotify(): Boolean {
        val genBefore = writeGeneration.get()
        val text = readSystemClipboardInternal() ?: return false
        if (text.isEmpty()) return false
        val hash = sha256(text)

        val shouldNotify = synchronized(hashStateLock) {
            if (writeGeneration.get() != genBefore) {
                return false
            }
            hash != lastKnownHash
        }
        if (!shouldNotify) {
            return false
        }

        if (notifyMainAppClipChanged(text)) {
            synchronized(hashStateLock) {
                if (writeGeneration.get() == genBefore) {
                    lastKnownHash = hash
                }
            }
        }
        return true
    }

    /**
     * 通过 18240 持久化二进制长连推送 CLIP_PUSH，并等待 App 在 1000ms 内回复 CLIP_PUSH_ACK。
     * 若 ACK 超时说明主进程被系统 Freezer 冻结（尚未触发 EOF），若未处于 GRACEFUL_SHUTDOWN 则执行一次 am broadcast 解冻。
     */
    private fun notifyMainAppClipChanged(text: String): Boolean {
        val payload = text.toByteArray(Charsets.UTF_8)
        if (payload.size > DaemonFrameCodec.MAX_FRAME_PAYLOAD_BYTES) {
            return true // 超出 2MB 上限忽略并标记已处理，避免反复重试
        }

        val session = activeSession.get()
        if (session == null || session.closed.get()) {
            if (!suppressAutoRestart.get()) {
                sendWakeupBroadcastWithCooldown()
                onUnexpectedSessionEof()
            }
            return false
        }

        val reqId = pushReqIdGenerator.incrementAndGet()
        val pendingAck = PendingPushAck()
        session.pendingPushAcks[reqId] = pendingAck
        try {
            val wrote = writeFrameSync(session, DaemonFrameCodec.OP_CLIP_PUSH, reqId, payload, timeoutMs = 500L)
            if (!wrote) {
                if (!suppressAutoRestart.get()) {
                    sendWakeupBroadcastWithCooldown()
                }
                return false
            }
            val completedInTime = pendingAck.latch.await(DaemonFrameCodec.PUSH_ACK_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            if (completedInTime && pendingAck.acknowledged.get()) {
                return true
            }
            // 1000ms ACK 超时：主进程疑似被冻结（未触发 EOF），执行一次前台解冻广播
            if (!suppressAutoRestart.get()) {
                sendWakeupBroadcastWithCooldown()
            }
            return false
        } catch (_: InterruptedException) {
            return false
        } finally {
            session.pendingPushAcks.remove(reqId)
        }
    }

    private fun buildCandidatesForDaemon(
        method: Method,
        clipData: ClipData?,
        listener: Any?
    ): List<List<Any?>> {
        val choices = ArrayList<List<Any?>>(method.parameterTypes.size)
        var stringIdx = 0
        var intIdx = 0

        for (param in method.parameterTypes) {
            val list: List<Any?> = when {
                param == ClipData::class.java -> listOf(clipData)
                param == String::class.java -> {
                    stringIdx++
                    if (stringIdx == 1) listOf(SHELL_PACKAGE, targetAppPackage, null)
                    else listOf(null, SHELL_PACKAGE)
                }
                param == Int::class.javaPrimitiveType || param == java.lang.Integer::class.java -> {
                    intIdx++
                    if (intIdx == 1) listOf(0) else listOf(0)
                }
                param == Boolean::class.javaPrimitiveType || param == java.lang.Boolean::class.java ->
                    listOf(false, true)
                param == Long::class.javaPrimitiveType || param == java.lang.Long::class.java ->
                    listOf(0L)
                param.isInterface -> {
                    if (listener != null && (param.name == LISTENER_CLASS || param.name.contains("PrimaryClipChanged"))) {
                        listOf(listener)
                    } else {
                        listOf(null)
                    }
                }
                else -> listOf(null)
            }
            choices.add(list)
        }

        val result = LinkedHashSet<List<Any?>>()
        if (choices.isEmpty()) {
            result.add(emptyList())
            return result.toList()
        }
        val base = IntArray(choices.size)
        result.add(choices.indices.map { i -> choices[i][base[i]] })
        for (i in choices.indices) {
            for (j in 1 until choices[i].size) {
                val alt = base.copyOf()
                alt[i] = j
                result.add(choices.indices.map { k -> choices[k][alt[k]] })
            }
        }
        return result.toList()
    }

    private fun sha256(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val bytes = digest.digest(text.toByteArray(Charsets.UTF_8))
        val chars = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            chars[i * 2] = HEX_CHARS[v ushr 4]
            chars[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(chars)
    }
}
