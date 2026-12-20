package com.crossclip.app.service

import android.app.Notification
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.crossclip.app.crypto.CryptoUtil
import com.crossclip.app.network.HttpUploader
import com.crossclip.app.network.LanDiscovery
import com.crossclip.app.network.LocalHttpServer
import com.crossclip.app.network.NsdHelper
import com.crossclip.app.network.SseClient
import com.crossclip.app.shizuku.ShizukuClipboardManager
import com.crossclip.app.shizuku.ShizukuPrivilegeHelper
import com.crossclip.app.ui.MainActivity
import com.crossclip.app.util.DebugLogger
import java.util.ArrayDeque
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

class SyncForegroundService : Service() {

    private val TAG = "CrossClipService"

    data class DiscoveredDevice(
        val deviceId: String,
        val name: String,
        var ip: String,
        val httpPort: Int,
        var lastSeen: Long = System.currentTimeMillis()
    )

    companion object {
        const val CHANNEL_ID = "cross_clip_silent_v2"
        const val NOTIFICATION_ID = 1001
        const val ACTION_MANUAL_SEND = "com.crossclip.app.ACTION_MANUAL_SEND"
        const val DEFAULT_REMOTE_URL = ""

        @Volatile
        var instance: SyncForegroundService? = null
            private set
    }

    private lateinit var clipboardManager: ClipboardManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val recentHashes = ArrayDeque<String>(50)
    private val inFlightHashes = HashSet<String>()
    private val delayedReadRunnable180 = Runnable { readAndProcessLocalClipboard() }
    private val delayedReadRunnable450 = Runnable { readAndProcessLocalClipboard() }

    private lateinit var lanDiscovery: LanDiscovery
    private lateinit var nsdHelper: NsdHelper
    private lateinit var sseClient: SseClient
    private var localHttpServer: LocalHttpServer? = null

    // 局域网在线设备字典 (以 deviceId 为主键)
    private val discoveredDevices = java.util.concurrent.ConcurrentHashMap<String, DiscoveredDevice>()
    // 连接事务令牌，避免旧 IP 超时回调覆盖新连接状态
    private val connectTokenCounter = java.util.concurrent.atomic.AtomicLong(0)

    @Volatile
    var currentTargetDeviceId: String = ""
        private set
    @Volatile
    var lastSavedPcIp: String = ""
        private set
    @Volatile
    var currentPcIp: String = ""
        private set
    @Volatile
    var currentHttpPort: Int = 18236
        private set
    @Volatile
    var currentPcName: String = "未连接"
        private set
    @Volatile
    var pinCode: String = ""
        private set
    @Volatile
    var remoteUrl: String = DEFAULT_REMOTE_URL
        private set
    @Volatile
    var currentBaseUrl: String = ""
        private set
    @Volatile
    var currentChannelMode: String = ""
        private set
    @Volatile
    private var pendingBaseUrl: String = ""

    // 连接状态: 0=未连接/搜索中, 1=已连接, 2=PIN码错误, 3=限流锁定(429), -1=连接中
    @Volatile
    var connectionState: Int = 0
        private set

    private val consecutiveHeartbeatFailures = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile
    private var lastRemoteFallbackScheduledAt = 0L

    private var deviceId: String = "android_phone"
    private var deviceName: String = "安卓手机"
    private var autoSync: Boolean = true
    @Volatile
    private var selfTestWriteInProgress = false
    private var heartbeatExecutor: ScheduledExecutorService? = null
    private var screenStateReceiver: BroadcastReceiver? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private var heartbeatCount = 0L
    private var lastHeartbeatNotify = 0L
    private var lastSyncEvent = "等待剪贴板变化"

    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener {
        DebugLogger.log("CLIP_SYS", "原生 PrimaryClipChangedListener 触发")
        onLocalClipboardChanged()
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        DebugLogger.init(applicationContext)
        DebugLogger.log("SVC_LIFECYCLE", "SyncForegroundService.onCreate 服务创建")

        ShizukuClipboardManager.init(applicationContext)
        ShizukuPrivilegeHelper.applySystemWhitelists(applicationContext)

        clipboardManager = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboardManager.addPrimaryClipChangedListener(clipListener)

        // 注册 Shizuku 底层特权剪贴板变化监听
        ShizukuClipboardManager.registerListener {
            DebugLogger.log("CLIP_SHIZUKU", "Shizuku 底层特权监听回调触发")
            onLocalClipboardChanged()
        }
        // 轮询兜底：独立后台守护线程定期感知复制
        ShizukuClipboardManager.startPolling {
            onLocalClipboardChanged()
        }

        loadPreferences()
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification("正在建立双通道加密连接..."))

        // 启动本地微型 HTTP 服务端 (监听端口 18237)
        localHttpServer = LocalHttpServer(
            port = 18237,
            onWakeupReceived = { remoteIp, reqPcIp, reqPort, devId, devName ->
                acquireTransientWakeLock(3000L)
                val targetIp = reqPcIp.ifEmpty { remoteIp }
                val targetId = if (devId.isNotEmpty()) devId else "pc_${targetIp.replace('.', '_')}"
                val targetName = if (devName.isNotEmpty()) devName else "Windows 电脑"
                DebugLogger.log("SVC_WAKEUP", "收到电脑端主动唤醒通知: ip=$targetIp, port=$reqPort, id=$targetId, name=$targetName")
                onDeviceDiscovered(targetId, targetName, targetIp, reqPort)
            },
            onLocalDaemonClipReceived = { daemonClipText ->
                DebugLogger.log("CLIP_DAEMON", "收到独立 ClipShellDaemon (UID 2000) 推送的剪贴板变更")
                onLocalClipboardTextDetected(daemonClipText, "ClipShellDaemon")
            },
            onSyncReceived = { encrypted, hash, _ ->
                if (pinCode.isNotEmpty()) {
                    try {
                        val decrypted = CryptoUtil.decrypt(encrypted, pinCode)
                        if (CryptoUtil.computeHash(decrypted) == hash) {
                            onNetworkTextReceived(decrypted)
                        } else {
                            DebugLogger.log("LOCAL_HTTP", "解密文本 Hash 不匹配: 计算=${CryptoUtil.computeHash(decrypted)} vs 接收=$hash")
                        }
                    } catch (e: Exception) {
                        DebugLogger.log("LOCAL_HTTP", "解密对等推送剪贴板异常: ${e.message}", e)
                    }
                }
            }
        )
        localHttpServer?.start()

        // 必须先初始化 sseClient/lanDiscovery/nsdHelper，再注册网络与广播回调
        initNetwork()
        registerScreenStateReceiver()
        registerNetworkCallback()
        startHeartbeat()
    }

    private fun maybeUpdateHeartbeatNotification() {
        val now = System.currentTimeMillis()
        if (now - lastHeartbeatNotify < 15000) return
        lastHeartbeatNotify = now
        updateNotification("后台守护运行中 · 心跳 $heartbeatCount · $lastSyncEvent")
    }

    private fun startHeartbeat() {
        heartbeatExecutor?.shutdownNow()
        val executor = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "CrossClip-Heartbeat").apply { isDaemon = true }
        }
        heartbeatExecutor = executor
        executor.scheduleWithFixedDelay({
            heartbeatCount++
            DebugLogger.log("HEARTBEAT", "后台守护心跳计数: $heartbeatCount (state=$connectionState, mode=$currentChannelMode, url=$currentBaseUrl)")
            if (connectionState == 1 && currentBaseUrl.isNotEmpty() && pinCode.isNotEmpty()) {
                val activeUrl = currentBaseUrl
                HttpUploader.sendHeartbeatByUrl(activeUrl, pinCode, deviceId, deviceName, 18237) { ok, statusCode ->
                    if (activeUrl != currentBaseUrl) return@sendHeartbeatByUrl
                    if (ok && connectionState == 1) {
                        consecutiveHeartbeatFailures.set(0)
                        val now = System.currentTimeMillis()
                        if (!HttpUploader.isRemoteBaseUrl(activeUrl) && currentPcIp.isNotEmpty()) {
                            val devId = if (currentTargetDeviceId.isNotEmpty()) currentTargetDeviceId else "pc_${currentPcIp.replace('.', '_')}"
                            val dev = discoveredDevices[devId]
                            if (dev != null) {
                                dev.lastSeen = now
                            } else {
                                discoveredDevices[devId] = DiscoveredDevice(devId, currentPcName, currentPcIp, currentHttpPort, now)
                            }
                        }
                    } else if (statusCode == 403) {
                        DebugLogger.log("HEARTBEAT", "心跳鉴权失败 (403)，停止重连并提示核对 PIN")
                        handleAuthErrorState(2, "PIN 码已变更或不匹配，请重新输入")
                    } else if (statusCode == 429) {
                        DebugLogger.log("HEARTBEAT", "心跳触发限流锁定 (429)")
                        handleAuthErrorState(3, "尝试次数过多已锁定，请 5 分钟后重试")
                    } else if (!ok && connectionState == 1) {
                        val fails = consecutiveHeartbeatFailures.incrementAndGet()
                        DebugLogger.log("HEARTBEAT", "心跳超时/抖动 (第 $fails/3 次, url=$activeUrl)")
                        if (fails >= 3) {
                            DebugLogger.log("HEARTBEAT", "连续 3 次心跳失败，判定当前通道失活，切换通道或重连")
                            val wasLan = currentChannelMode == "LAN"
                            mainHandler.post {
                                updateNotification("通道重连中，正在切换可用链路...")
                            }
                            resetChannelAndReconnect("连续3次心跳超时", preferRemoteImmediately = wasLan && remoteUrl.isNotEmpty())
                        }
                    }
                }
            } else if (connectionState == 0 && pinCode.isNotEmpty()) {
                triggerFastReconnect("周期自愈")
            }
            mainHandler.post {
                maybeUpdateHeartbeatNotification()
            }
        }, 15, 15, TimeUnit.SECONDS)
    }

    private fun handleAuthErrorState(newState: Int, notifyMsg: String) {
        connectTokenCounter.incrementAndGet()
        consecutiveHeartbeatFailures.set(0)
        pendingBaseUrl = ""
        if (::sseClient.isInitialized) {
            sseClient.disconnect(notifyChange = false)
        }
        connectionState = newState
        if (::lanDiscovery.isInitialized) {
            lanDiscovery.isConnected = false
        }
        currentBaseUrl = ""
        currentChannelMode = ""
        mainHandler.post {
            updateNotification(notifyMsg)
        }
    }

    /**
     * 复位已失效通道状态并立即触发双通道重连（严格保留 403/429 鉴权拒绝态，避免错 PIN 死循环撞库）
     */
    private fun resetChannelAndReconnect(reason: String, preferRemoteImmediately: Boolean = false) {
        workerExecutor.execute {
            if (connectionState == 2 || connectionState == 3) {
                DebugLogger.log("FAST_RECONNECT", "当前处于鉴权拒绝/限流态 (state=$connectionState)，跳过自动复位重连 ($reason)")
                return@execute
            }
            connectTokenCounter.incrementAndGet()
            consecutiveHeartbeatFailures.set(0)
            pendingBaseUrl = ""
            if (::sseClient.isInitialized) {
                sseClient.disconnect(notifyChange = false)
            }
            if (currentPcIp.isNotEmpty() && currentChannelMode == "LAN") {
                lastSavedPcIp = currentPcIp
            }
            connectionState = 0
            if (::lanDiscovery.isInitialized) {
                lanDiscovery.isConnected = false
            }
            currentBaseUrl = ""
            currentChannelMode = ""
            triggerFastReconnect(reason, preferRemoteImmediately = preferRemoteImmediately)
        }
    }

    private fun isOnWifiOrEthernet(): Boolean {
        return try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        } catch (_: Exception) {
            false
        }
    }

    private fun hasActiveInternet(): Boolean {
        return try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (_: Exception) {
            false
        }
    }

    private val workerExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "CrossClip-Worker").apply { isDaemon = true }
    }

    /**
     * 双通道无感重连：Wi-Fi 下优先尝试局域网直连，1.6 秒未命中则无缝回退公网 HTTPS 通道；
     * 移动 4G/5G 流量下 0 延迟直连公网 HTTPS 通道。
     */
    fun triggerFastReconnect(reason: String, preferRemoteImmediately: Boolean = false) {
        workerExecutor.execute {
            if (pinCode.isEmpty() || connectionState == 1 || connectionState == 2 || connectionState == 3) {
                return@execute
            }
            val onWifi = isOnWifiOrEthernet()
            val hintIp = lastSavedPcIp.ifEmpty { currentPcIp }
            DebugLogger.log("FAST_RECONNECT", "触发双通道重连 ($reason): state=$connectionState, onWifi=$onWifi, hintIp=$hintIp, remoteUrl=$remoteUrl")

            if (!onWifi || preferRemoteImmediately) {
                if (remoteUrl.isNotEmpty()) {
                    if (connectionState == -1 && pendingBaseUrl == remoteUrl) {
                        return@execute
                    }
                    connectToEndpointInternal(remoteUrl, pinCode, isAuto = true, callback = null)
                }
                return@execute
            }

            // Wi-Fi 环境下优先探测局域网直连
            if (hintIp.isNotEmpty()) {
                val lanBase = HttpUploader.normalizeBaseUrl(hintIp, currentHttpPort)
                if (!(connectionState == -1 && pendingBaseUrl == lanBase)) {
                    connectToEndpointInternal(lanBase, pinCode, isAuto = true, callback = null)
                }
            }
            if (::lanDiscovery.isInitialized) {
                lanDiscovery.requestImmediateScan(hintIp)
            }

            // 若配置了公网穿透地址，1.6 秒内局域网未连上则无缝切公网 HTTPS 兜底（不打断已在进行的公网握手）
            if (remoteUrl.isNotEmpty()) {
                val now = System.currentTimeMillis()
                if (now - lastRemoteFallbackScheduledAt >= 1400L) {
                    lastRemoteFallbackScheduledAt = now
                    mainHandler.postDelayed({
                        workerExecutor.execute {
                            if (connectionState != 1 && connectionState != 2 && connectionState != 3
                                && remoteUrl.isNotEmpty() && pinCode.isNotEmpty()
                                && !(connectionState == -1 && pendingBaseUrl == remoteUrl)
                            ) {
                                DebugLogger.log("FAST_RECONNECT", "局域网未命中，无缝切换至公网穿透通道: $remoteUrl")
                                connectToEndpointInternal(remoteUrl, pinCode, isAuto = true, callback = null)
                            }
                        }
                    }, 1600L)
                }
            }
        }
    }

    private fun registerNetworkCallback() {
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    val onWifi = isOnWifiOrEthernet()
                    DebugLogger.log("NET_CALLBACK", "系统默认网络已就绪 (onAvailable, onWifi=$onWifi): $network")
                    val checkAndReconnect = Runnable {
                        workerExecutor.execute {
                            if (connectionState == 2 || connectionState == 3) return@execute
                            if (connectionState == 1 && currentBaseUrl.isNotEmpty() && pinCode.isNotEmpty()) {
                                val activeUrl = currentBaseUrl
                                HttpUploader.sendHeartbeatByUrl(activeUrl, pinCode, deviceId, deviceName, 18237) { ok, statusCode ->
                                    if (activeUrl != currentBaseUrl) return@sendHeartbeatByUrl
                                    if (statusCode == 403) {
                                        handleAuthErrorState(2, "PIN 码已变更或不匹配，请重新输入")
                                    } else if (statusCode == 429) {
                                        handleAuthErrorState(3, "尝试次数过多已锁定，请 5 分钟后重试")
                                    } else if (!ok) {
                                        DebugLogger.log("NET_CALLBACK", "网络切换后原通道探活失败 ($activeUrl)，无缝切通道重连")
                                        resetChannelAndReconnect("网络切换自动重连", preferRemoteImmediately = !isOnWifiOrEthernet())
                                    } else if (isOnWifiOrEthernet() && currentChannelMode == "REMOTE") {
                                        if (::lanDiscovery.isInitialized) {
                                            lanDiscovery.requestImmediateScan(lastSavedPcIp)
                                        }
                                    }
                                }
                            } else if (connectionState == 0 && pinCode.isNotEmpty()) {
                                triggerFastReconnect("默认网络恢复", preferRemoteImmediately = !isOnWifiOrEthernet())
                            }
                        }
                    }
                    checkAndReconnect.run()
                    mainHandler.postDelayed(checkAndReconnect, 900L)
                }

                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                    val hasWifi = networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                        networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                    val hasCell = networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                    if (hasCell && !hasWifi && connectionState == 1 && currentChannelMode == "LAN" && remoteUrl.isNotEmpty()) {
                        DebugLogger.log("NET_CALLBACK", "检测到已切蜂窝流量，从局域网平滑切换至公网通道")
                        resetChannelAndReconnect("切蜂窝流量秒切公网", preferRemoteImmediately = true)
                    }
                }

                override fun onLost(network: Network) {
                    DebugLogger.log("NET_CALLBACK", "原网络已断开 (onLost): $network，350ms 后检测备选网络")
                    mainHandler.postDelayed({
                        workerExecutor.execute {
                            // 绝不因网络波动抹除 403/429 鉴权拒绝态，防止错误 PIN 重新撞库
                            if (connectionState == 2 || connectionState == 3) {
                                DebugLogger.log("NET_CALLBACK", "处于鉴权拒绝/限流态 (state=$connectionState)，忽略 onLost 状态复位")
                                return@execute
                            }
                            val stillOnline = hasActiveInternet()
                            if (stillOnline) {
                                DebugLogger.log("NET_CALLBACK", "系统已切至其他可用网络（如 4G/5G），保留公网链路并立即重连")
                                if (currentChannelMode == "LAN" || connectionState != 1) {
                                    resetChannelAndReconnect("网络无缝接管", preferRemoteImmediately = !isOnWifiOrEthernet())
                                }
                            } else {
                                DebugLogger.log("NET_CALLBACK", "当前无任何可用网络，暂挂 SSE 等待恢复")
                                connectTokenCounter.incrementAndGet()
                                pendingBaseUrl = ""
                                if (::sseClient.isInitialized) {
                                    sseClient.disconnect(notifyChange = false)
                                }
                                if (currentPcIp.isNotEmpty() && currentChannelMode == "LAN") {
                                    lastSavedPcIp = currentPcIp
                                }
                                connectionState = 0
                                if (::lanDiscovery.isInitialized) {
                                    lanDiscovery.isConnected = false
                                }
                                currentBaseUrl = ""
                                currentChannelMode = ""
                                currentPcIp = ""
                                mainHandler.post {
                                    updateNotification("网络已断开，恢复 Wi-Fi 或流量后自动重连")
                                }
                            }
                        }
                    }, 350L)
                }
            }
            cm.registerDefaultNetworkCallback(callback)
            networkCallback = callback
            DebugLogger.log("NET_CALLBACK", "已注册 DefaultNetworkCallback 全网络监听（Wi-Fi + 4G/5G 流量）")
        } catch (e: Exception) {
            DebugLogger.log("NET_CALLBACK", "注册 NetworkCallback 失败: ${e.message}")
        }
    }

    private fun registerScreenStateReceiver() {
        try {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction("com.crossclip.app.WAKEUP")
            }
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    val action = intent?.action ?: return
                    workerExecutor.execute {
                        if (action == "com.crossclip.app.WAKEUP") {
                            DebugLogger.log("WAKEUP_PULSE", "收到 Shell (UID 2000) 守护心跳唤醒脉冲")
                            onLocalClipboardChanged()
                            if (connectionState == 1 && currentBaseUrl.isNotEmpty() && pinCode.isNotEmpty()) {
                                HttpUploader.sendHeartbeatByUrl(currentBaseUrl, pinCode, deviceId, deviceName, 18237)
                            } else if (connectionState != 1 && connectionState != 2 && connectionState != 3 && pinCode.isNotEmpty()) {
                                triggerFastReconnect("Shell 守护脉冲唤醒")
                            }
                            return@execute
                        }

                        if (action == Intent.ACTION_SCREEN_OFF) {
                            DebugLogger.log("SVC_SCREEN", "系统息屏，通知 Shizuku 暂停轮询")
                            ShizukuClipboardManager.pausePollingForScreenOff()
                            return@execute
                        }

                        DebugLogger.log("SVC_BROADCAST", "收到系统广播: $action")
                        if (action == Intent.ACTION_SCREEN_ON || action == Intent.ACTION_USER_PRESENT) {
                            ShizukuClipboardManager.resumePollingForScreenOn()
                            onLocalClipboardChanged()
                            if (connectionState == 1 && currentBaseUrl.isNotEmpty() && pinCode.isNotEmpty()) {
                                val activeUrl = currentBaseUrl
                                HttpUploader.sendHeartbeatByUrl(activeUrl, pinCode, deviceId, deviceName, 18237) { ok, statusCode ->
                                    if (activeUrl != currentBaseUrl) return@sendHeartbeatByUrl
                                    if (statusCode == 403) {
                                        handleAuthErrorState(2, "PIN 码已变更或不匹配，请重新输入")
                                    } else if (statusCode == 429) {
                                        handleAuthErrorState(3, "尝试次数过多已锁定，请 5 分钟后重试")
                                    } else if (!ok) {
                                        resetChannelAndReconnect("亮屏探活失败", preferRemoteImmediately = !isOnWifiOrEthernet() || currentChannelMode == "LAN")
                                    }
                                }
                            } else if (connectionState == 0 && pinCode.isNotEmpty()) {
                                triggerFastReconnect("手机亮屏/解锁")
                            }
                        }
                    }
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                registerReceiver(receiver, filter)
            }
            screenStateReceiver = receiver
            Log.i(TAG, "已动态注册屏幕与守护唤醒广播")
            DebugLogger.log("SVC", "已动态注册屏幕与守护唤醒广播")
        } catch (e: Exception) {
            Log.w(TAG, "注册屏幕广播失败: ${e.message}")
            DebugLogger.log("SVC", "注册屏幕广播失败: ${e.message}")
        }
    }

    /**
     * 在处理剪贴板互传的瞬态短暂持锁（最多 3 秒自动释放），防止数据收发途中被系统挂起，
     * 避免常驻持锁触发 MIUI/HyperOS 电量守护（PowerKeeper）的功耗查杀（SIGKILL）。
     */
    fun acquireTransientWakeLock(timeoutMs: Long = 3000L) {
        try {
            val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            val lock = powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "CrossClip::TransientSync"
            )
            lock.setReferenceCounted(false)
            lock.acquire(timeoutMs)
            DebugLogger.log("SVC_LOCK", "获取瞬态 WakeLock (${timeoutMs}ms 超时自动释放)")
        } catch (e: Exception) {
            DebugLogger.log("SVC_LOCK", "获取瞬态 WakeLock 失败: ${e.message}")
        }
    }

    private fun loadPreferences() {
        val sp = getSharedPreferences("cross_clip_config", Context.MODE_PRIVATE)
        deviceId = sp.getString("device_id", "android_" + Build.MODEL.replace(" ", "_")) ?: "android"
        deviceName = sp.getString("device_name", Build.MODEL) ?: "安卓手机"
        autoSync = sp.getBoolean("auto_sync", true)
        currentTargetDeviceId = sp.getString("last_device_id", "") ?: ""
        lastSavedPcIp = sp.getString("last_pc_ip", "") ?: ""
        currentHttpPort = sp.getInt("last_http_port", 18236)
        remoteUrl = if (sp.contains("remote_url")) {
            val saved = sp.getString("remote_url", "") ?: ""
            if (saved.isBlank()) "" else HttpUploader.normalizeBaseUrl(saved)
        } else {
            sp.edit().putString("remote_url", DEFAULT_REMOTE_URL).apply()
            DEFAULT_REMOTE_URL
        }
        val devPin = if (currentTargetDeviceId.isNotEmpty()) {
            sp.getString("pin_code_$currentTargetDeviceId", "") ?: ""
        } else ""
        pinCode = if (devPin.isNotEmpty()) devPin else (sp.getString("pin_code", "") ?: "")
        if (connectionState != 1) {
            currentPcIp = ""
            currentBaseUrl = ""
            currentChannelMode = ""
            currentPcName = "未连接"
        }
        DebugLogger.log("SVC_CONFIG", "加载配置: targetId=$currentTargetDeviceId, hintIp=$lastSavedPcIp, remoteUrl=$remoteUrl, port=$currentHttpPort, pin.len=${pinCode.length}, autoSync=$autoSync")
    }

    fun saveRemoteUrl(rawUrl: String): String {
        val normalized = if (rawUrl.isBlank()) "" else HttpUploader.normalizeBaseUrl(rawUrl)
        remoteUrl = normalized
        val sp = getSharedPreferences("cross_clip_config", Context.MODE_PRIVATE)
        sp.edit().putString("remote_url", normalized).apply()
        DebugLogger.log("SVC_CONFIG", "已更新公网穿透地址: $normalized")
        return normalized
    }

    private fun initNetwork() {
        // SSE 客户端：长连接监听电脑端复制下发的剪贴板内容
        sseClient = SseClient(
            onMessageReceived = { encrypted, hash, _ ->
                if (pinCode.isNotEmpty()) {
                    try {
                        val decrypted = CryptoUtil.decrypt(encrypted, pinCode)
                        if (CryptoUtil.computeHash(decrypted) == hash) {
                            onNetworkTextReceived(decrypted)
                        } else {
                            DebugLogger.log("SVC_NET", "解密文本 Hash 不匹配: 计算=${CryptoUtil.computeHash(decrypted)} vs 接收=$hash")
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "解密电脑端下发剪贴板异常: ${e.message}")
                        DebugLogger.log("SVC_NET", "解密电脑端下发剪贴板异常: ${e.message}", e)
                    }
                }
            },
            onConnectionChanged = { connected ->
                DebugLogger.log("SVC_NET", "SSE 连接状态变更: connected=$connected, mode=$currentChannelMode, url=$currentBaseUrl")
                if (connected) {
                    consecutiveHeartbeatFailures.set(0)
                    connectionState = 1
                    if (::lanDiscovery.isInitialized) {
                        lanDiscovery.isConnected = true
                    }
                } else {
                    val wasLan = currentChannelMode == "LAN"
                    if (connectionState == 1) {
                        connectionState = 0
                    }
                    if (::lanDiscovery.isInitialized) {
                        lanDiscovery.isConnected = false
                    }
                    if (pinCode.isNotEmpty() && connectionState != 2 && connectionState != 3 && wasLan && remoteUrl.isNotEmpty()) {
                        // 局域网 SSE 断流时立即切换到公网通道；若当前本就在公网通道，则交由 SseClient 自身退避重连，避免双层竞争
                        resetChannelAndReconnect("局域网 SSE 断开切公网", preferRemoteImmediately = true)
                    }
                }
                mainHandler.post {
                    val modeTag = if (currentChannelMode == "REMOTE") "公网通道" else "局域网"
                    val statusText = if (connected) "已连接 ($modeTag · ${currentPcName})" else "正在自动重连电脑..."
                    updateNotification(statusText)
                }
            },
            onAuthRejected = {
                DebugLogger.log("SVC_NET", "SSE 鉴权被拒绝 (403)，停止盲目重连并提示核对 PIN 码")
                handleAuthErrorState(2, "PIN 码已变更或不匹配，请重新输入")
            },
            onRateLimited = {
                DebugLogger.log("SVC_NET", "SSE 触发防爆破限流锁定 (429)")
                handleAuthErrorState(3, "尝试次数过多已锁定，请 5 分钟后重试")
            }
        )

        // 1. 原生 mDNS 零配置自动发现
        nsdHelper = NsdHelper(
            this,
            onDeviceFound = { devId, name, ip, port ->
                DebugLogger.log("DISCOVERY", "mDNS 发现设备: id=$devId, name=$name, ip=$ip, port=$port")
                onDeviceDiscovered(devId, name, ip, port)
            },
            onDeviceLost = { name ->
                DebugLogger.log("DISCOVERY", "mDNS 设备丢失: name=$name")
                if (currentPcName == name && currentChannelMode == "LAN") {
                    DebugLogger.log("DISCOVERY", "mDNS 报告局域网设备丢失，交由心跳/SSE 自检判定")
                }
            }
        )
        nsdHelper.startDiscovery()

        // 2. UDP 局域网广播 + 当前子网并发快速探测 (强力自发现)
        lanDiscovery = LanDiscovery(this) { devId, name, ip, httpPort ->
            DebugLogger.log("DISCOVERY", "UDP/并发探测发现设备: id=$devId, name=$name, ip=$ip, port=$httpPort")
            onDeviceDiscovered(devId, name, ip, httpPort)
        }
        lanDiscovery.startDiscovery(deviceId, deviceName, lastSavedPcIp)

        // 3. 启动即按当前网络触发双通道快速连接（含纯 4G/5G 流量秒连公网通道）
        if (pinCode.isNotEmpty()) {
            triggerFastReconnect("服务初始化", preferRemoteImmediately = !isOnWifiOrEthernet())
        }
    }

    fun getDiscoveredDeviceList(): List<DiscoveredDevice> {
        val now = System.currentTimeMillis()
        val it = discoveredDevices.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            // 若为当前正常连接中的电脑，保证其在线状态不被超时剔除
            if (connectionState == 1 && (entry.value.ip == currentPcIp || entry.key == currentTargetDeviceId)) {
                entry.value.lastSeen = now
                continue
            }
            // 其余设备 15 秒内无探活回应则判定离线，严格剔除
            if (now - entry.value.lastSeen > 15000L) {
                it.remove()
            }
        }
        return ArrayList(discoveredDevices.values)
    }

    /**
     * 当前目标电脑是否真实在线并被局域网探测到
     */
    fun isCurrentDeviceOnline(): Boolean {
        if (connectionState == 1) return true
        val target = discoveredDevices[currentTargetDeviceId]
        if (target != null && System.currentTimeMillis() - target.lastSeen < 15000L) {
            return true
        }
        return discoveredDevices.values.any { it.ip == currentPcIp && System.currentTimeMillis() - it.lastSeen < 15000L }
    }

    /**
     * 用户主动点击重新扫描时，强制切断旧连接并清空探测缓存，并按当前网络触发双通道重连
     */
    fun triggerRescan() {
        DebugLogger.log("DISCOVERY", "用户主动触发重新扫描，切断旧连接并清空缓存")
        connectTokenCounter.incrementAndGet()
        consecutiveHeartbeatFailures.set(0)
        pendingBaseUrl = ""
        sseClient.disconnect(notifyChange = false)
        connectionState = 0
        if (::lanDiscovery.isInitialized) {
            lanDiscovery.isConnected = false
        }
        currentPcIp = ""
        currentBaseUrl = ""
        currentChannelMode = ""
        currentPcName = "未连接"
        discoveredDevices.clear()
        try {
            nsdHelper.stopDiscovery()
            lanDiscovery.stopDiscovery()
        } catch (_: Exception) {}
        nsdHelper.startDiscovery()
        lanDiscovery.startDiscovery(deviceId, deviceName, lastSavedPcIp)
        if (pinCode.isNotEmpty()) {
            triggerFastReconnect("手动重新扫描", preferRemoteImmediately = !isOnWifiOrEthernet())
        }
    }

    /**
     * 清除本地持久化的历史电脑与 PIN 码记录
     */
    fun clearSavedHistory() {
        DebugLogger.log("SVC_ACTION", "清除保存的历史配置与当前连接")
        connectTokenCounter.incrementAndGet()
        consecutiveHeartbeatFailures.set(0)
        pendingBaseUrl = ""
        sseClient.disconnect(notifyChange = false)
        connectionState = 0
        if (::lanDiscovery.isInitialized) {
            lanDiscovery.isConnected = false
        }
        currentTargetDeviceId = ""
        currentPcIp = ""
        currentBaseUrl = ""
        currentChannelMode = ""
        lastSavedPcIp = ""
        currentPcName = "未连接"
        pinCode = ""
        discoveredDevices.clear()

        val sp = getSharedPreferences("cross_clip_config", Context.MODE_PRIVATE)
        sp.edit()
            .remove("last_pc_ip")
            .remove("last_device_id")
            .remove("pin_code")
            .apply()
        updateNotification("已清除历史配置，请重新配对")
        triggerRescan()
    }

    private fun onDeviceDiscovered(devId: String, name: String, ip: String, httpPort: Int) {
        val now = System.currentTimeMillis()
        
        // 物理 IP 强力归并去重：检索是否存在相同物理 IP 或相同 ID 的已有记录
        var foundKey: String? = null
        for ((k, v) in discoveredDevices) {
            if (v.ip == ip || k == devId) {
                foundKey = k
                break
            }
        }
        val finalDevId: String
        if (foundKey != null) {
            val oldItem = discoveredDevices.remove(foundKey)
            finalDevId = if (!devId.startsWith("pc_")) devId else (oldItem?.deviceId ?: devId)
            val finalName = if (name.isNotEmpty() && name != "Windows 电脑") name else (oldItem?.name ?: name)
            discoveredDevices[finalDevId] = DiscoveredDevice(finalDevId, finalName, ip, httpPort, now)
        } else {
            finalDevId = devId
            discoveredDevices[devId] = DiscoveredDevice(devId, name, ip, httpPort, now)
        }

        val lanBaseUrl = HttpUploader.normalizeBaseUrl(ip, httpPort)

        // 1. 若当前已连接：支持局域网动态 IP 漂移热重连，以及从公网通道静默升级为局域网直连
        if (connectionState == 1) {
            val isSameTarget = currentTargetDeviceId.isEmpty() || finalDevId == currentTargetDeviceId
            val shouldHotSwitch = isSameTarget && (
                (currentChannelMode == "LAN" && ip != currentPcIp) ||
                (currentChannelMode == "REMOTE" && isOnWifiOrEthernet())
            )
            if (shouldHotSwitch && pinCode.isNotEmpty()) {
                DebugLogger.log("DISCOVERY", "尝试热切换至局域网直连 ($currentChannelMode -> LAN $lanBaseUrl)")
                val token = connectTokenCounter.incrementAndGet()
                HttpUploader.verifyPinByUrl(lanBaseUrl, pinCode, deviceId, deviceName, 18237) { success, _, devName, retDevId, retRemote ->
                    if (token != connectTokenCounter.get()) return@verifyPinByUrl
                    mainHandler.post {
                        if (token != connectTokenCounter.get()) return@post
                        if (success) {
                            consecutiveHeartbeatFailures.set(0)
                            currentPcIp = ip
                            lastSavedPcIp = ip
                            currentHttpPort = httpPort
                            currentBaseUrl = lanBaseUrl
                            currentChannelMode = "LAN"
                            currentPcName = devName ?: name
                            if (!retDevId.isNullOrEmpty()) {
                                currentTargetDeviceId = retDevId
                            }
                            if (!retRemote.isNullOrEmpty() && remoteUrl.isEmpty()) {
                                saveRemoteUrl(retRemote)
                            }
                            val sp = getSharedPreferences("cross_clip_config", Context.MODE_PRIVATE)
                            sp.edit().putString("last_pc_ip", ip).apply()
                            sseClient.connect("$lanBaseUrl/events", pinCode, deviceId, deviceName)
                            updateNotification("已连接 (局域网 · $currentPcName)")
                        }
                    }
                }
            }
            return
        }

        // 2. 若未连接（且非 403/429 鉴权拒绝），检查是否为记忆中的目标电脑，若是则自动触发静默握手
        if (connectionState == 2 || connectionState == 3) return
        val sp = getSharedPreferences("cross_clip_config", Context.MODE_PRIVATE)
        val devPin = sp.getString("pin_code_$finalDevId", "") ?: ""
        val candidatePin = if (devPin.isNotEmpty()) devPin else pinCode

        val isTargetCandidate = (currentTargetDeviceId.isEmpty() || currentTargetDeviceId == finalDevId || lastSavedPcIp == ip)
        if (isTargetCandidate && candidatePin.isNotEmpty()) {
            if (connectionState == 0 || (connectionState == -1 && lanBaseUrl != pendingBaseUrl && pendingBaseUrl != remoteUrl)) {
                connectToEndpointInternal(lanBaseUrl, candidatePin, isAuto = true, hintDevId = finalDevId, hintDevName = name, callback = null)
            }
        }
    }

    fun selectTargetDevice(device: DiscoveredDevice) {
        if (currentTargetDeviceId == device.deviceId && currentPcIp == device.ip && connectionState == 1) return
        DebugLogger.log("SVC_ACTION", "切换目标电脑: ${device.name} (${device.ip})")

        // 优雅切断旧连接通道，废弃旧事务
        connectTokenCounter.incrementAndGet()
        pendingBaseUrl = ""
        sseClient.disconnect(notifyChange = false)
        connectionState = 0
        if (::lanDiscovery.isInitialized) {
            lanDiscovery.isConnected = false
        }
        currentBaseUrl = ""
        currentChannelMode = ""

        currentTargetDeviceId = device.deviceId
        currentPcIp = device.ip
        lastSavedPcIp = device.ip
        currentHttpPort = device.httpPort
        currentPcName = device.name

        val sp = getSharedPreferences("cross_clip_config", Context.MODE_PRIVATE)
        val devPin = sp.getString("pin_code_${device.deviceId}", "") ?: ""
        if (devPin.isNotEmpty()) {
            pinCode = devPin
        }

        sp.edit()
            .putString("last_device_id", device.deviceId)
            .putString("last_pc_ip", device.ip)
            .putInt("last_http_port", device.httpPort)
            .apply()

        updateNotification("已切换到目标电脑: ${device.name}")
    }

    fun disconnectCurrentPc() {
        DebugLogger.log("SVC_ACTION", "手动断开与电脑连接")
        connectTokenCounter.incrementAndGet()
        consecutiveHeartbeatFailures.set(0)
        pendingBaseUrl = ""
        sseClient.disconnect(notifyChange = false)
        connectionState = 0
        if (::lanDiscovery.isInitialized) {
            lanDiscovery.isConnected = false
        }
        currentBaseUrl = ""
        currentChannelMode = ""
        updateNotification("已断开连接")
    }

    /**
     * 统一连接入口：支持局域网 IP（自动补全 http://ip:18236）或公网穿透地址（如 https://clip.example.com）
     */
    fun connectWithEndpoint(
        endpointInput: String,
        pin: String,
        httpPort: Int = currentHttpPort,
        callback: (success: Boolean, statusCode: Int, name: String?) -> Unit
    ) {
        val baseUrl = HttpUploader.normalizeBaseUrl(endpointInput, httpPort)
        if (baseUrl.isEmpty()) {
            callback(false, -1, null)
            return
        }
        val isRemote = HttpUploader.isRemoteBaseUrl(baseUrl)
        pinCode = pin
        val sp = getSharedPreferences("cross_clip_config", Context.MODE_PRIVATE)
        val editor = sp.edit().putString("pin_code", pin)
        if (isRemote) {
            remoteUrl = baseUrl
            editor.putString("remote_url", baseUrl)
        } else {
            val host = HttpUploader.displayHost(baseUrl).substringBefore(":")
            lastSavedPcIp = host
            currentHttpPort = httpPort
            editor.putString("last_pc_ip", host).putInt("last_http_port", httpPort)
        }
        if (currentTargetDeviceId.isNotEmpty()) {
            editor.putString("pin_code_$currentTargetDeviceId", pin)
        }
        editor.apply()

        connectToEndpointInternal(baseUrl, pin, isAuto = false, callback = callback)
    }

    fun connectWithPin(
        ip: String,
        pin: String,
        httpPort: Int = currentHttpPort,
        callback: (success: Boolean, statusCode: Int, name: String?) -> Unit
    ) {
        connectWithEndpoint(ip, pin, httpPort, callback)
    }

    private fun connectToEndpointInternal(
        baseUrl: String,
        pin: String,
        isAuto: Boolean,
        hintDevId: String = "",
        hintDevName: String = "",
        callback: ((success: Boolean, statusCode: Int, name: String?) -> Unit)?
    ) {
        val normalized = HttpUploader.normalizeBaseUrl(baseUrl, currentHttpPort)
        if (normalized.isEmpty() || pin.isBlank()) {
            callback?.invoke(false, -1, null)
            return
        }
        val isRemote = HttpUploader.isRemoteBaseUrl(normalized)
        if (isAuto && connectionState == -1 && pendingBaseUrl == normalized) {
            return
        }
        val token = connectTokenCounter.incrementAndGet()
        pendingBaseUrl = normalized
        if (::sseClient.isInitialized) {
            sseClient.disconnect(notifyChange = false)
        }
        connectionState = -1
        DebugLogger.log("SVC_ACTION", "发起密文挑战握手 (token=$token, auto=$isAuto, remote=$isRemote): $normalized")

        HttpUploader.verifyPinByUrl(normalized, pin, deviceId, deviceName, 18237) { success, statusCode, devName, retDevId, retRemote ->
            if (token != connectTokenCounter.get()) {
                DebugLogger.log("SVC_NET", "丢弃过期握手回调 (token: $token)")
                return@verifyPinByUrl
            }
            mainHandler.post {
                if (token != connectTokenCounter.get()) return@post
                pendingBaseUrl = ""
                if (success) {
                    consecutiveHeartbeatFailures.set(0)
                    connectionState = 1
                    if (::lanDiscovery.isInitialized) {
                        lanDiscovery.isConnected = true
                    }
                    currentBaseUrl = normalized
                    currentChannelMode = if (isRemote) "REMOTE" else "LAN"
                    currentPcName = devName ?: hintDevName.ifEmpty { "Windows 电脑" }
                    pinCode = pin

                    val sp = getSharedPreferences("cross_clip_config", Context.MODE_PRIVATE)
                    val editor = sp.edit().putString("pin_code", pin)
                    val boundId = retDevId?.ifEmpty { null } ?: hintDevId.ifEmpty { null } ?: currentTargetDeviceId.ifEmpty { null }
                    if (!boundId.isNullOrEmpty()) {
                        currentTargetDeviceId = boundId
                        editor.putString("last_device_id", boundId)
                        editor.putString("pin_code_$boundId", pin)
                    }
                    if (isRemote) {
                        currentPcIp = HttpUploader.displayHost(normalized)
                        remoteUrl = normalized
                        editor.putString("remote_url", normalized)
                    } else {
                        val hostOnly = HttpUploader.displayHost(normalized).substringBefore(":")
                        currentPcIp = hostOnly
                        lastSavedPcIp = hostOnly
                        editor.putString("last_pc_ip", hostOnly)
                        editor.putInt("last_http_port", currentHttpPort)
                        if (!retRemote.isNullOrEmpty() && remoteUrl.isEmpty()) {
                            val normRemote = HttpUploader.normalizeBaseUrl(retRemote)
                            remoteUrl = normRemote
                            editor.putString("remote_url", normRemote)
                        }
                    }
                    editor.apply()

                    val modeTag = if (isRemote) "公网通道" else "局域网"
                    updateNotification("已连接 ($modeTag · $currentPcName)")
                    sseClient.connect("$normalized/events", pin, deviceId, deviceName)
                    callback?.invoke(true, 200, currentPcName)
                } else if (statusCode == 403) {
                    connectionState = 2
                    updateNotification("PIN 码不匹配，请核对电脑 6 位 PIN 码")
                    callback?.invoke(false, 403, null)
                } else if (statusCode == 429) {
                    connectionState = 3
                    updateNotification("尝试次数过多已锁定，请 5 分钟后重试")
                    callback?.invoke(false, 429, null)
                } else {
                    connectionState = 0
                    if (!isAuto) {
                        // 手动连接局域网 IP 失败时，若配置了公网地址且当前目标不是公网地址，不弹报错前先留给回调提示
                        updateNotification("无法连接到目标地址")
                    } else if (!isRemote && remoteUrl.isNotEmpty()) {
                        // 自动连接局域网失败时，立刻无缝回退到公网穿透通道
                        DebugLogger.log("SVC_NET", "自动连接局域网失败 ($normalized)，立即回退公网通道: $remoteUrl")
                        connectToEndpointInternal(remoteUrl, pin, isAuto = true, callback = null)
                    }
                    callback?.invoke(false, statusCode, null)
                }
            }
        }
    }

    private fun onLocalClipboardChanged() {
        if (!autoSync || selfTestWriteInProgress) return
        readAndProcessLocalClipboard()
        // 针对浏览器/WebView 复制链接时存在数毫秒写入延迟或分阶段写入的情况，安排 180ms 与 450ms 二次补读
        mainHandler.removeCallbacks(delayedReadRunnable180)
        mainHandler.removeCallbacks(delayedReadRunnable450)
        mainHandler.postDelayed(delayedReadRunnable180, 180L)
        mainHandler.postDelayed(delayedReadRunnable450, 450L)
    }

    private fun readAndProcessLocalClipboard() {
        if (!autoSync || selfTestWriteInProgress) return
        try {
            var text: String? = null
            var readSource = "none"
            if (ShizukuClipboardManager.isReady()) {
                text = ShizukuClipboardManager.readClipboard()
                readSource = if (ShizukuClipboardManager.isDaemonAliveOnly()) "ClipShellDaemon" else "Shizuku"
            }
            if (text.isNullOrEmpty()) {
                val clip = clipboardManager.primaryClip
                text = ShizukuClipboardManager.extractTextFromClipData(clip)
                if (!text.isNullOrEmpty()) {
                    readSource = "SystemClip"
                }
            }
            if (!text.isNullOrEmpty()) {
                onLocalClipboardTextDetected(text, readSource)
            }
        } catch (e: Exception) {
            Log.e(TAG, "读取剪贴板异常: ${e.message}")
            DebugLogger.log("CLIP_DETECT", "读取剪贴板异常: ${e.javaClass.simpleName}: ${e.message}", e)
        }
    }

    private fun onLocalClipboardTextDetected(text: String, readSource: String, retryAttempt: Int = 0) {
        if (!autoSync || selfTestWriteInProgress || text.isEmpty()) return
        val hash = CryptoUtil.computeHash(text)
        synchronized(recentHashes) {
            if (recentHashes.contains(hash) || inFlightHashes.contains(hash)) {
                return
            }
            inFlightHashes.add(hash)
        }
        val preview = if (text.length > 20) text.take(20) + "..." else text
        Log.i(TAG, "检测到本地复制 ($readSource)，正在静默自动同步至电脑...")
        lastSyncEvent = "手机复制: 长度 ${text.length}"
        DebugLogger.log("CLIP_DETECT", "检测到本地新剪贴板 [$readSource]: 长度=${text.length}, hash=$hash, 预览=[$preview]")
        doBroadcastText(text) { success ->
            synchronized(recentHashes) {
                inFlightHashes.remove(hash)
                if (success) {
                    if (!recentHashes.contains(hash)) {
                        recentHashes.add(hash)
                        if (recentHashes.size > 50) recentHashes.removeFirst()
                    }
                }
            }
            if (!success) {
                DebugLogger.log("SVC_SEND", "自动同步未送达 (hash=$hash, retry=$retryAttempt)，复位当前通道并安排退避补发")
                if (pinCode.isNotEmpty() && connectionState != 2 && connectionState != 3) {
                    resetChannelAndReconnect("自动同步未送达自愈", preferRemoteImmediately = remoteUrl.isNotEmpty())
                }
                if (retryAttempt < 2) {
                    val delayMs = if (retryAttempt == 0) 800L else 2200L
                    mainHandler.postDelayed({
                        onLocalClipboardTextDetected(text, "$readSource-Retry${retryAttempt + 1}", retryAttempt = retryAttempt + 1)
                    }, delayMs)
                }
            }
        }
    }

    private fun doBroadcastText(text: String, onComplete: ((Boolean) -> Unit)? = null) {
        acquireTransientWakeLock(3000L)
        if (pinCode.isEmpty() || connectionState == 2 || connectionState == 3) {
            DebugLogger.log("SVC_SEND", "未配置 PIN 或处于鉴权拒绝态，跳过自动同步")
            onComplete?.invoke(false)
            return
        }
        val primaryUrl = currentBaseUrl.ifEmpty { remoteUrl }
        if (primaryUrl.isEmpty()) {
            DebugLogger.log("SVC_SEND", "当前无可用局域网或公网通道，跳过自动同步")
            onComplete?.invoke(false)
            return
        }
        DebugLogger.log("SVC_SEND", "触发自动同步到 PC ($primaryUrl)")
        HttpUploader.sendClipboardByUrl(primaryUrl, text, deviceId, pinCode) { success ->
            if (!success && !HttpUploader.isRemoteBaseUrl(primaryUrl) && remoteUrl.isNotEmpty()) {
                DebugLogger.log("SVC_SEND", "局域网发送失败，立即通过公网穿透通道应急补发 ($remoteUrl)")
                HttpUploader.sendClipboardByUrl(remoteUrl, text, deviceId, pinCode) { fallbackOk ->
                    DebugLogger.log("SVC_SEND", "公网应急补发结果: $fallbackOk")
                    if (fallbackOk && currentChannelMode == "LAN") {
                        resetChannelAndReconnect("局域网失效自动切公网", preferRemoteImmediately = true)
                    }
                    onComplete?.invoke(fallbackOk)
                }
            } else {
                DebugLogger.log("SVC_SEND", "自动同步结果: $success")
                onComplete?.invoke(success)
            }
        }
    }

    private fun onNetworkTextReceived(text: String) {
        acquireTransientWakeLock(3000L)
        val hash = CryptoUtil.computeHash(text)
        synchronized(recentHashes) {
            recentHashes.add(hash)
            if (recentHashes.size > 50) recentHashes.removeFirst()
        }

        val preview = if (text.length > 20) text.take(20) + "..." else text
        DebugLogger.log("CLIP_RECV", "收到电脑端下发剪贴板: 长度=${text.length}, hash=$hash, 预览=[$preview]")

        mainHandler.post {
            // 1. 优先尝试 Shizuku 特权静默写入
            if (ShizukuClipboardManager.isReady()) {
                val written = ShizukuClipboardManager.writeClipboard(text)
                if (written) {
                    Log.i(TAG, "已通过 Shizuku 成功静默写入系统剪贴板")
                    lastSyncEvent = "电脑复制: 已写入"
                    DebugLogger.log("CLIP_WRITE", "已通过 Shizuku 成功写入系统剪贴板")
                    return@post
                }
                Log.w(TAG, "Shizuku 写入失败，切换到前台兜底写入")
                DebugLogger.log("CLIP_WRITE", "Shizuku 写入失败，切换到前台兜底")
            }

            // 2. 降级方案：常规直接写入
            try {
                val clipData = ClipData.newPlainText("CrossClip", text)
                clipboardManager.setPrimaryClip(clipData)
                DebugLogger.log("CLIP_WRITE", "普通 setPrimaryClip 写入完成")
            } catch (e: Exception) {
                DebugLogger.log("CLIP_WRITE", "普通 setPrimaryClip 异常: ${e.message}")
            }
        }
    }

    fun sendTextManual(text: String, callback: ((Boolean) -> Unit)? = null) {
        if (text.isNotEmpty()) {
            val hash = CryptoUtil.computeHash(text)
            synchronized(recentHashes) {
                recentHashes.add(hash)
                if (recentHashes.size > 50) recentHashes.removeFirst()
            }
            val targetUrl = currentBaseUrl.ifEmpty { remoteUrl }
            if (targetUrl.isEmpty() || pinCode.isEmpty()) {
                Toast.makeText(applicationContext, "尚未连接电脑，请输入电脑显示的 6 位 PIN 码", Toast.LENGTH_SHORT).show()
                callback?.invoke(false)
                return
            }

            DebugLogger.log("SVC_MANUAL", "手动发送剪贴板 (长度 ${text.length}) -> $targetUrl")
            HttpUploader.sendClipboardByUrl(targetUrl, text, deviceId, pinCode) { success ->
                if (!success && !HttpUploader.isRemoteBaseUrl(targetUrl) && remoteUrl.isNotEmpty()) {
                    HttpUploader.sendClipboardByUrl(remoteUrl, text, deviceId, pinCode) { fallbackOk ->
                        mainHandler.post {
                            if (fallbackOk) {
                                Toast.makeText(applicationContext, "已通过公网通道发送至电脑", Toast.LENGTH_SHORT).show()
                                callback?.invoke(true)
                            } else {
                                Toast.makeText(applicationContext, "发送失败，请确认电脑端已启动且 PIN 码正确", Toast.LENGTH_SHORT).show()
                                callback?.invoke(false)
                            }
                        }
                    }
                } else {
                    mainHandler.post {
                        if (success) {
                            Toast.makeText(applicationContext, "已发送至电脑", Toast.LENGTH_SHORT).show()
                            callback?.invoke(true)
                        } else {
                            Toast.makeText(applicationContext, "发送失败，请确认电脑端已启动且 PIN 码正确", Toast.LENGTH_SHORT).show()
                            callback?.invoke(false)
                        }
                    }
                }
            }
        }
    }

    fun sendCurrentClipboardManual() {
        try {
            var text: String? = null
            if (ShizukuClipboardManager.isReady()) {
                text = ShizukuClipboardManager.readClipboard()
            }
            if (text.isNullOrEmpty()) {
                val clip = clipboardManager.primaryClip
                text = ShizukuClipboardManager.extractTextFromClipData(clip)
            }
            val finalText = text
            if (!finalText.isNullOrEmpty()) {
                sendTextManual(finalText)
            } else {
                Toast.makeText(applicationContext, "当前剪贴板为空或无读取权限", Toast.LENGTH_SHORT).show()
            }
        } catch (e: Exception) {
            Toast.makeText(applicationContext, "读取剪贴板异常: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    fun setSelfTestWriteMode(enabled: Boolean) {
        selfTestWriteInProgress = enabled
        DebugLogger.log("SVC_MODE", "设置自检写入屏蔽状态: $enabled")
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            // 彻底删除历史版本残留的高优先级通知渠道
            try {
                nm?.deleteNotificationChannel("cross_clip_sync_channel")
                nm?.deleteNotificationChannel("cross_clip_channel")
            } catch (_: Exception) {}

            val channel = NotificationChannel(
                CHANNEL_ID,
                "CrossClip 静默守护",
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                description = "保持后台剪贴板极速互传，可在系统设置中直接关闭"
                setShowBadge(false)
                enableLights(false)
                enableVibration(false)
                setSound(null, null)
                lockscreenVisibility = Notification.VISIBILITY_SECRET
            }
            nm?.createNotificationChannel(channel)
        }
    }

    fun hideForegroundNotification() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
            DebugLogger.log("SVC_NOTIFY", "已隐藏通知中心常驻通知")
        } catch (e: Exception) {
            DebugLogger.log("SVC_NOTIFY", "隐藏常驻通知异常: ${e.message}")
        }
    }

    private fun buildNotification(status: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("CrossClip 剪贴板互传")
            .setContentText(status)
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .setContentIntent(pendingIntent)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .setOngoing(true)
            .setSilent(true)
            .build()
    }

    private fun updateNotification(status: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(status))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: "NORMAL_START"
        DebugLogger.log("SVC_LIFECYCLE", "SyncForegroundService.onStartCommand: action=$action, flags=$flags, startId=$startId")
        loadPreferences()
        if (connectionState != 1 && pinCode.isNotEmpty()) {
            triggerFastReconnect("onStartCommand:$action")
        }
        if (intent?.action == ACTION_MANUAL_SEND) {
            sendCurrentClipboardManual()
        }
        return START_STICKY
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        DebugLogger.logTrimMemory(level)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        DebugLogger.log("SVC_LIFECYCLE", "SyncForegroundService.onTaskRemoved (用户从最近任务划掉应用)")
        try {
            val restartIntent = Intent(applicationContext, SyncForegroundService::class.java)
            val pendingIntent = PendingIntent.getService(
                applicationContext,
                3,
                restartIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val alarmManager = getSystemService(Context.ALARM_SERVICE) as AlarmManager
            alarmManager.set(
                AlarmManager.RTC_WAKEUP,
                System.currentTimeMillis() + 1000,
                pendingIntent
            )
            Log.i(TAG, "任务被移除，已调度 1 秒后自动重启后台服务")
            DebugLogger.log("SVC_LIFECYCLE", "已通过 AlarmManager 调度 1 秒后自动拉起服务")
        } catch (e: Exception) {
            Log.w(TAG, "onTaskRemoved 重启调度失败: ${e.message}")
            DebugLogger.log("SVC_LIFECYCLE", "onTaskRemoved 重启调度失败: ${e.message}")
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        super.onDestroy()
        DebugLogger.log("SVC_LIFECYCLE", "SyncForegroundService.onDestroy 服务销毁")

        try {
            screenStateReceiver?.let { unregisterReceiver(it) }
        } catch (_: Exception) {}
        screenStateReceiver = null

        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            networkCallback?.let { cm?.unregisterNetworkCallback(it) }
        } catch (_: Exception) {}
        networkCallback = null

        heartbeatExecutor?.shutdownNow()
        heartbeatExecutor = null

        clipboardManager.removePrimaryClipChangedListener(clipListener)
        ShizukuClipboardManager.unregisterListener()
        ShizukuClipboardManager.stopPolling()
        nsdHelper.stopDiscovery()
        lanDiscovery.stopDiscovery()
        sseClient.disconnect()
        localHttpServer?.stop()
        localHttpServer = null
        instance = null
    }
}
