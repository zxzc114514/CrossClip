package com.crossclip.app.shizuku

import android.content.Context
import android.os.Looper
import android.os.Process
import android.util.Log
import com.crossclip.app.util.DebugLogger
import rikka.shizuku.Shizuku
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.InputStreamReader
import java.lang.reflect.Method
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Shizuku 特权白名单注入、UID 2000 独立守护进程启动器，以及端口 18240 单条持久化二进制长连客户端。
 */
object ShizukuPrivilegeHelper {

    private const val TAG = "ShizukuPrivilege"
    private val RECONNECT_BACKOFF_MS = longArrayOf(500L, 1_000L, 2_000L, 5_000L, 15_000L)

    private val shellExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "CrossClip-ShizukuShell").apply { isDaemon = true }
    }
    private val clientWriteExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "CrossClip-DaemonWriter").apply { isDaemon = true }
    }

    private val hasApplied = AtomicBoolean(false)
    private val lastWhitelistAppliedAtMs = AtomicLong(0L)
    private val daemonStartPending = AtomicBoolean(false)
    private val lastDaemonStartAtMs = AtomicLong(0L)
    private val clientEnabled = AtomicBoolean(false)
    private val daemonConnected = AtomicBoolean(false)
    private val reqIdGenerator = AtomicInteger(1)
    private val activeSession = AtomicReference<ClientSession?>(null)

    private val loopLock = Any()
    private val reconnectSignal = Object()
    private val connectWaitSignal = Object()
    private var clientLoopThread: Thread? = null

    @Volatile
    private var ipcToken: String = ""
    @Volatile
    private var clipPushCallback: ((String) -> Unit)? = null
    @Volatile
    private var connectionChangedCallback: ((Boolean) -> Unit)? = null

    private class PendingResponse {
        val latch = CountDownLatch(1)
        @Volatile
        var frame: DaemonFrame? = null

        fun complete(resp: DaemonFrame?) {
            frame = resp
            latch.countDown()
        }
    }

    private class ClientSession(
        val socket: Socket,
        val input: BufferedInputStream,
        val output: BufferedOutputStream,
        val authInfo: DaemonAuthInfo
    ) {
        val closed = AtomicBoolean(false)
        val pendingResponses = ConcurrentHashMap<Int, PendingResponse>()

        fun close() {
            if (!closed.compareAndSet(false, true)) return
            for (pending in pendingResponses.values) {
                pending.complete(null)
            }
            pendingResponses.clear()
            try {
                socket.close()
            } catch (_: Throwable) {}
        }
    }

    fun setIpcToken(token: String) {
        val trimmed = token.trim()
        if (trimmed.length >= 32) {
            ipcToken = trimmed
            triggerImmediateReconnect()
        }
    }

    /**
     * 内存态瞬时返回 18240 二进制长连是否已握手就绪，可在主线程安全调用（零网络 I/O）。
     */
    fun isDaemonConnected(): Boolean {
        val s = activeSession.get()
        return daemonConnected.get() && s != null && !s.closed.get()
    }

    /**
     * 启动指向 127.0.0.1:18240 的单条持久化二进制长连客户端。
     */
    fun startDaemonClient(
        onClipPush: (String) -> Unit,
        onConnectionChanged: ((Boolean) -> Unit)? = null
    ) {
        clipPushCallback = onClipPush
        connectionChangedCallback = onConnectionChanged
        clientEnabled.set(true)
        synchronized(loopLock) {
            val existing = clientLoopThread
            if (existing == null || !existing.isAlive) {
                clientLoopThread = Thread({ runClientLoop() }, "CrossClip-DaemonClient").apply {
                    isDaemon = true
                    start()
                }
            }
        }
        triggerImmediateReconnect()
    }

    /**
     * 停止本地客户端循环并释放长连接（不发送 GRACEFUL_SHUTDOWN，用于系统回收服务清理资源）。
     */
    fun stopDaemonClient() {
        clientEnabled.set(false)
        clipPushCallback = null
        connectionChangedCallback = null
        activeSession.getAndSet(null)?.close()
        setDaemonConnectedState(false, notify = false)
        triggerImmediateReconnect()
    }

    /**
     * 向 18240 Daemon 发送 0x06 GRACEFUL_SHUTDOWN 帧，告知 Daemon 暂停 EOF 拉起与解冻广播，
     * 直到 App 下次主动连入并完成握手才恢复。可在任意线程（含主线程）安全调用。
     */
    fun sendGracefulShutdown() {
        clientEnabled.set(false)
        val session = activeSession.getAndSet(null)
        setDaemonConnectedState(false, notify = true)
        if (session == null || session.closed.get()) {
            triggerImmediateReconnect()
            return
        }
        try {
            clientWriteExecutor.execute {
                try {
                    if (!session.closed.get()) {
                        DaemonFrameCodec.writeFrame(
                            session.output,
                            DaemonFrameCodec.OP_GRACEFUL_SHUTDOWN,
                            reqIdGenerator.incrementAndGet()
                        )
                    }
                } catch (_: Throwable) {
                } finally {
                    session.close()
                }
            }
        } catch (_: Throwable) {
            session.close()
        }
        triggerImmediateReconnect()
    }

    fun triggerImmediateReconnect() {
        synchronized(reconnectSignal) {
            reconnectSignal.notifyAll()
        }
    }

    private fun setDaemonConnectedState(connected: Boolean, notify: Boolean) {
        val changed = daemonConnected.getAndSet(connected) != connected
        if (connected) {
            synchronized(connectWaitSignal) {
                connectWaitSignal.notifyAll()
            }
        }
        if (changed && notify) {
            try {
                connectionChangedCallback?.invoke(connected)
            } catch (_: Throwable) {}
        }
    }

    private fun runClientLoop() {
        var backoffIdx = 0
        while (clientEnabled.get()) {
            val token = ipcToken
            if (token.length < 32) {
                sleepInterruptible(1000L)
                continue
            }

            var session: ClientSession? = null
            try {
                val socket = Socket()
                socket.tcpNoDelay = true
                socket.connect(InetSocketAddress("127.0.0.1", DaemonFrameCodec.DAEMON_PORT), 800)
                socket.soTimeout = DaemonFrameCodec.HANDSHAKE_TIMEOUT_MS

                val input = BufferedInputStream(socket.getInputStream(), 8192)
                val output = BufferedOutputStream(socket.getOutputStream(), 8192)

                val authInfo = DaemonFrameCodec.performClientHandshake(input, output, token)
                if (authInfo.version < DaemonFrameCodec.DAEMON_VERSION) {
                    // 发现旧版本二进制守护进程：发送优雅退出指令后等待重启
                    try {
                        DaemonFrameCodec.writeFrame(output, DaemonFrameCodec.OP_SHUTDOWN_DAEMON, 0)
                    } catch (_: Throwable) {}
                    try { socket.close() } catch (_: Throwable) {}
                    sleepInterruptible(500L)
                    continue
                }

                if (!clientEnabled.get()) {
                    try { socket.close() } catch (_: Throwable) {}
                    break
                }

                socket.soTimeout = 0
                val newSession = ClientSession(socket, input, output, authInfo)
                session = newSession
                activeSession.getAndSet(newSession)?.close()
                backoffIdx = 0
                setDaemonConnectedState(true, notify = true)
                DebugLogger.log(
                    "SHIZUKU_DAEMON",
                    "18240 二进制长连握手成功 (v${authInfo.version}, uid=${authInfo.uid}, pid=${authInfo.pid})"
                )

                while (clientEnabled.get() && !newSession.closed.get()) {
                    val frame = DaemonFrameCodec.readFrame(input) ?: break
                    handleDaemonFrame(newSession, frame)
                }
            } catch (e: SecurityException) {
                DebugLogger.log("SHIZUKU_DAEMON", "18240 双向 HMAC 握手校验失败，已关闭连接: ${e.message}")
            } catch (_: Throwable) {
            } finally {
                val ended = session
                if (ended != null) {
                    ended.close()
                    if (activeSession.compareAndSet(ended, null)) {
                        setDaemonConnectedState(false, notify = true)
                    }
                } else {
                    setDaemonConnectedState(false, notify = true)
                }
            }

            if (!clientEnabled.get()) break
            val delay = RECONNECT_BACKOFF_MS[backoffIdx.coerceAtMost(RECONNECT_BACKOFF_MS.lastIndex)]
            if (backoffIdx < RECONNECT_BACKOFF_MS.lastIndex) backoffIdx++
            sleepInterruptible(delay)
        }
    }

    private fun sleepInterruptible(ms: Long) {
        synchronized(reconnectSignal) {
            if (!clientEnabled.get()) return
            try {
                reconnectSignal.wait(ms)
            } catch (_: InterruptedException) {}
        }
    }

    private fun handleDaemonFrame(session: ClientSession, frame: DaemonFrame) {
        when (frame.op) {
            DaemonFrameCodec.OP_CLIP_PUSH -> {
                // 立即在单线程写执行器回发 CLIP_PUSH_ACK，防止上层耗时导致 Daemon 1000ms 超时误判冻结
                val reqId = frame.reqId
                writeFrameAsync(session, DaemonFrameCodec.OP_CLIP_PUSH_ACK, reqId, byteArrayOf(1))
                val text = String(frame.payload, Charsets.UTF_8)
                if (text.isNotEmpty()) {
                    try {
                        clipPushCallback?.invoke(text)
                    } catch (_: Throwable) {}
                }
            }

            DaemonFrameCodec.OP_CLIP_READ_RESP,
            DaemonFrameCodec.OP_CLIP_WRITE_ACK,
            DaemonFrameCodec.OP_PONG -> {
                session.pendingResponses.remove(frame.reqId)?.complete(frame)
            }
        }
    }

    private fun writeFrameAsync(
        session: ClientSession,
        op: Byte,
        reqId: Int,
        payload: ByteArray = DaemonFrameCodec.EMPTY_BYTES
    ) {
        if (session.closed.get()) return
        try {
            clientWriteExecutor.execute {
                writeFrameOnWriterThread(session, op, reqId, payload)
            }
        } catch (_: Throwable) {}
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

    private fun isMainThread(): Boolean = Looper.myLooper() == Looper.getMainLooper()

    private fun awaitActiveSession(maxWaitMs: Long): ClientSession? {
        activeSession.get()?.takeIf { !it.closed.get() }?.let { return it }
        if (!clientEnabled.get() || maxWaitMs <= 0L) return null
        triggerImmediateReconnect()
        val deadline = System.currentTimeMillis() + maxWaitMs
        synchronized(connectWaitSignal) {
            while (clientEnabled.get()) {
                val cur = activeSession.get()
                if (cur != null && !cur.closed.get()) return cur
                val remain = deadline - System.currentTimeMillis()
                if (remain <= 0L) break
                try {
                    connectWaitSignal.wait(remain)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
        return activeSession.get()?.takeIf { !it.closed.get() }
    }

    private fun sendRequestAndAwait(
        op: Byte,
        expectedRespOp: Byte,
        payload: ByteArray = DaemonFrameCodec.EMPTY_BYTES,
        timeoutMs: Long = 800L
    ): DaemonFrame? {
        if (isMainThread()) {
            Log.w(TAG, "阻止在主线程执行 18240 守护进程同步请求 (op=$op)")
            return null
        }
        val session = awaitActiveSession(400L) ?: return null
        val reqId = reqIdGenerator.incrementAndGet()
        val pending = PendingResponse()
        session.pendingResponses[reqId] = pending
        try {
            val wrote = try {
                clientWriteExecutor.submit<Boolean> {
                    writeFrameOnWriterThread(session, op, reqId, payload)
                }.get(400L, TimeUnit.MILLISECONDS)
            } catch (_: Throwable) {
                false
            }
            if (!wrote) {
                return null
            }
            val ok = pending.latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            if (!ok) return null
            val resp = pending.frame
            return if (resp != null && resp.op == expectedRespOp) resp else null
        } catch (_: InterruptedException) {
            return null
        } finally {
            session.pendingResponses.remove(reqId)
        }
    }

    /**
     * 检查运行于 UID 2000 的独立守护进程 ClipShellDaemon (18240, v4) 是否在线。
     * 主线程或 forceCheck=false 时仅读取内存态连接状态，彻底杜绝 NetworkOnMainThreadException。
     */
    fun isShellDaemonAlive(forceCheck: Boolean = false): Boolean {
        if (!forceCheck || isMainThread()) {
            return isDaemonConnected()
        }
        if (isDaemonConnected()) {
            val pong = sendRequestAndAwait(
                op = DaemonFrameCodec.OP_PING,
                expectedRespOp = DaemonFrameCodec.OP_PONG,
                timeoutMs = 400L
            )
            if (pong != null) return true
            activeSession.getAndSet(null)?.close()
            setDaemonConnectedState(false, notify = true)
        }
        if (clientEnabled.get()) {
            val reconnected = awaitActiveSession(500L)
            if (reconnected != null) return true
        }
        // 兜底：若客户端未启动（如极早期探测），执行一次短连双向 HMAC + PING 验证
        val token = ipcToken
        if (token.length < 32) return false
        var sock: Socket? = null
        return try {
            sock = Socket()
            sock.tcpNoDelay = true
            sock.connect(InetSocketAddress("127.0.0.1", DaemonFrameCodec.DAEMON_PORT), 250)
            sock.soTimeout = 400
            val input = BufferedInputStream(sock.getInputStream())
            val output = BufferedOutputStream(sock.getOutputStream())
            val info = DaemonFrameCodec.performClientHandshake(input, output, token)
            if (info.version < DaemonFrameCodec.DAEMON_VERSION) return false
            val reqId = reqIdGenerator.incrementAndGet()
            DaemonFrameCodec.writeFrame(output, DaemonFrameCodec.OP_PING, reqId)
            val resp = DaemonFrameCodec.readFrame(input)
            resp != null && resp.op == DaemonFrameCodec.OP_PONG && resp.reqId == reqId
        } catch (_: Throwable) {
            false
        } finally {
            try { sock?.close() } catch (_: Throwable) {}
        }
    }

    /**
     * 通过 18240 二进制长连读取系统剪贴板（必须在后台线程调用）。
     */
    fun readClipboardViaDaemon(): String? {
        val resp = sendRequestAndAwait(
            op = DaemonFrameCodec.OP_CLIP_READ,
            expectedRespOp = DaemonFrameCodec.OP_CLIP_READ_RESP,
            timeoutMs = 800L
        ) ?: return null
        if (resp.payload.isEmpty()) return null
        val text = String(resp.payload, Charsets.UTF_8)
        return text.ifEmpty { null }
    }

    /**
     * 通过 18240 二进制长连写入系统剪贴板并等待 Daemon 回读校验结果（必须在后台线程调用）。
     */
    fun writeClipboardViaDaemon(text: String): Boolean {
        if (text.isEmpty()) return false
        val payload = text.toByteArray(Charsets.UTF_8)
        if (payload.size > DaemonFrameCodec.MAX_FRAME_PAYLOAD_BYTES) return false
        val resp = sendRequestAndAwait(
            op = DaemonFrameCodec.OP_CLIP_WRITE,
            expectedRespOp = DaemonFrameCodec.OP_CLIP_WRITE_ACK,
            payload = payload,
            timeoutMs = 1200L
        ) ?: return false
        return resp.payload.isNotEmpty() && resp.payload[0] == 1.toByte()
    }

    /**
     * 平滑迁移：向旧版 HTTP 守护进程端口 18239 发一次 POST /shutdown（200ms 超时忽略失败）。
     */
    fun shutdownLegacyDaemon18239() {
        try {
            val url = URL("http://127.0.0.1:${DaemonFrameCodec.LEGACY_DAEMON_PORT}/shutdown")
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
     * 自动通过 Shizuku 执行底层 Shell 命令将应用注入系统白名单并启动独立 ClipShellDaemon 守护进程。
     */
    fun applySystemWhitelists(context: Context, force: Boolean = false) {
        if (!ShizukuClipboardManager.isShizukuBinderReady()) {
            Log.w(TAG, "Shizuku Binder 尚未就绪，跳过特权白名单注入")
            return
        }
        // 等待 SyncForegroundService 写入有效 ipcToken 后再启动注入与拉起，防止 MainActivity 抢跑置位
        if (ipcToken.length < 32) {
            return
        }

        if (!force && hasApplied.getAndSet(true)) {
            startClipShellDaemon(context)
            return
        }

        val pkg = context.packageName
        val pid = Process.myPid()
        shellExecutor.execute {
            try {
                if (System.currentTimeMillis() - lastWhitelistAppliedAtMs.get() < 10_000L) {
                    startClipShellDaemon(context)
                    return@execute
                }
                Log.i(TAG, "开始执行 Shizuku 系统级白名单与剪贴板特权赋权...")
                DebugLogger.log("SHIZUKU_PRIV", "开始执行系统级白名单与防冻结注入 (包名: $pkg, PID: $pid)")

                val commands = listOf(
                    "cmd deviceidle whitelist +$pkg",
                    "dumpsys deviceidle whitelist +$pkg",
                    "cmd appops set $pkg RUN_IN_BACKGROUND allow",
                    "cmd appops set $pkg RUN_ANY_IN_BACKGROUND allow",
                    "cmd appops set $pkg READ_CLIPBOARD allow",
                    "cmd appops set $pkg WRITE_CLIPBOARD allow",
                    "cmd appops set $pkg WAKE_LOCK allow",
                    "cmd appops set $pkg START_FOREGROUND allow",
                    "cmd appops set $pkg SYSTEM_ALERT_WINDOW allow",
                    "cmd appops set $pkg AUTO_REVOKE_PERMISSIONS_IF_UNUSED ignore",
                    "cmd appops set $pkg 10008 allow",
                    "cmd appops set $pkg 10021 allow",
                    "cmd appops set $pkg 10022 allow",
                    "cmd appops set $pkg 10020 allow",
                    "cmd appops set $pkg 10029 allow",
                    "am broadcast -a miui.intent.action.AUTOSTART_ENABLE --es extra_pkgname $pkg",
                    "content insert --uri content://com.miui.powerkeeper.configure/scene --bind pkg:s:$pkg --bind bg_control:i:0",
                    "content update --uri content://com.miui.powerkeeper.configure/scene --bind bg_control:i:0 --where \"pkg='$pkg'\"",
                    "settings put global miui_freeze_disabled_packages $pkg",
                    "settings put system miui_freeze_disabled_packages $pkg",
                    "settings put secure miui_freeze_disabled_packages $pkg"
                )

                var successCount = 0
                for (cmd in commands) {
                    val (exitCode, out, err) = runShellCommandWithDetails(cmd)
                    if (exitCode == 0) {
                        successCount++
                        DebugLogger.log("SHIZUKU_CMD", "OK (code $exitCode) -> [$cmd] ${if (out.isNotEmpty()) ": $out" else ""}")
                    } else {
                        DebugLogger.log("SHIZUKU_CMD", "WARN (code $exitCode) -> [$cmd] stdout=[$out] stderr=[$err]")
                    }
                }

                lastWhitelistAppliedAtMs.set(System.currentTimeMillis())
                DebugLogger.log("SHIZUKU_PRIV", "特权白名单注入完成: $successCount/${commands.size} 成功")
                startClipShellDaemon(context)
            } catch (e: Throwable) {
                Log.e(TAG, "执行 Shizuku 特权注入异常: ${e.javaClass.simpleName}: ${e.message}")
                DebugLogger.log("SHIZUKU_PRIV", "特权注入异常: ${e.javaClass.simpleName}: ${e.message}", e)
            }
        }
    }

    /**
     * 在 UID 2000 (Shell) 下启动脱离父进程的独立守护进程 ClipShellDaemon (v4, 端口 18240)。
     */
    fun startClipShellDaemon(context: Context) {
        if (ipcToken.length < 32) {
            DebugLogger.log("SHIZUKU_DAEMON", "缺少有效 IPC Token，跳过守护进程启动")
            return
        }
        if (!daemonStartPending.compareAndSet(false, true)) {
            return
        }
        val pkg = context.packageName
        val apkPath = context.applicationInfo.sourceDir
        shellExecutor.execute {
            try {
                val now = System.currentTimeMillis()
                if (isShellDaemonAlive(forceCheck = true)) {
                    DebugLogger.log("SHIZUKU_DAEMON", "ClipShellDaemon v${DaemonFrameCodec.DAEMON_VERSION} 已在线")
                    return@execute
                }
                // 3 秒内刚拉起过且未就绪，避免并发队列二次 pkill 杀掉正在冷启动的守护进程
                if (now - lastDaemonStartAtMs.get() < 3_000L) {
                    triggerImmediateReconnect()
                    return@execute
                }

                // 平滑迁移：先清理可能残留的旧版 18239 HTTP 守护进程
                shutdownLegacyDaemon18239()

                runShellCommandWithDetails("pkill -f crossclip_shell_daemon >/dev/null 2>&1 || true")
                Thread.sleep(150)

                lastDaemonStartAtMs.set(System.currentTimeMillis())
                val cmd = "IFS= read -r CROSSCLIP_IPC_TOKEN && export CROSSCLIP_IPC_TOKEN && " +
                    "nohup app_process -Djava.class.path=\"$apkPath\" /system/bin " +
                    "--nice-name=crossclip_shell_daemon com.crossclip.app.shizuku.ClipShellDaemon \"$pkg\" " +
                    "</dev/null >/dev/null 2>&1 &"
                val res = runShellCommandWithDetails(cmd, stdinInput = "$ipcToken\n")

                // 分步轮询等待 app_process 冷启动与端口绑定就绪（最长 1.8 秒，连通即返）
                var alive = false
                for (attempt in 0 until 6) {
                    Thread.sleep(300)
                    triggerImmediateReconnect()
                    if (isShellDaemonAlive(forceCheck = true)) {
                        alive = true
                        break
                    }
                }
                DebugLogger.log(
                    "SHIZUKU_DAEMON",
                    "拉起独立 ClipShellDaemon v${DaemonFrameCodec.DAEMON_VERSION}: exitCode=${res.exitCode}, 在线=$alive"
                )
            } catch (e: Exception) {
                DebugLogger.log("SHIZUKU_DAEMON", "启动 ClipShellDaemon 异常: ${e.message}")
            } finally {
                daemonStartPending.set(false)
            }
        }
    }

    private data class CommandResult(val exitCode: Int, val stdout: String, val stderr: String)

    private fun runShellCommandWithDetails(command: String, stdinInput: String? = null): CommandResult {
        return try {
            val method: Method = Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java
            )
            method.isAccessible = true
            val process = method.invoke(null, arrayOf("sh", "-c", command), null, null) as java.lang.Process

            if (stdinInput != null) {
                try {
                    process.outputStream.use { os ->
                        os.write(stdinInput.toByteArray(Charsets.UTF_8))
                        os.flush()
                    }
                } catch (_: Exception) {}
            }

            val stdoutBuilder = StringBuilder()
            val stderrBuilder = StringBuilder()

            val stdoutThread = Thread {
                try {
                    val reader = BufferedReader(InputStreamReader(process.inputStream))
                    var line: String?
                    while (reader.readLine().also { line = it } != null) {
                        stdoutBuilder.append(line).append("\n")
                    }
                } catch (_: Exception) {}
            }
            val stderrThread = Thread {
                try {
                    val reader = BufferedReader(InputStreamReader(process.errorStream))
                    var line: String?
                    while (reader.readLine().also { line = it } != null) {
                        stderrBuilder.append(line).append("\n")
                    }
                } catch (_: Exception) {}
            }

            stdoutThread.start()
            stderrThread.start()

            val exitCode = process.waitFor()
            stdoutThread.join(1000)
            stderrThread.join(1000)

            CommandResult(exitCode, stdoutBuilder.toString().trim(), stderrBuilder.toString().trim())
        } catch (e: Throwable) {
            CommandResult(-1, "", "${e.javaClass.simpleName}: ${e.message}")
        }
    }
}
