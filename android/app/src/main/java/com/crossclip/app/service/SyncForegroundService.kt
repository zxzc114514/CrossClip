package com.crossclip.app.service

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.service.quicksettings.TileService
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.crossclip.app.crypto.CryptoUtil
import com.crossclip.app.network.AuthHandshakeResult
import com.crossclip.app.network.HttpUploader
import com.crossclip.app.network.LanDiscovery
import com.crossclip.app.network.LocalHttpServer
import com.crossclip.app.network.NsdHelper
import com.crossclip.app.network.SseClient
import com.crossclip.app.shizuku.ShizukuClipboardManager
import com.crossclip.app.shizuku.ShizukuPrivilegeHelper
import com.crossclip.app.storage.PairingPayload
import com.crossclip.app.storage.PairingProfile
import com.crossclip.app.storage.PairingStore
import com.crossclip.app.tile.SendClipTileService
import com.crossclip.app.ui.MainActivity
import com.crossclip.app.util.DebugLogger
import java.util.ArrayDeque
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class SyncForegroundService : Service() {

    data class DiscoveredDevice(
        val deviceId: String,
        val name: String,
        var ip: String,
        val httpPort: Int,
        var lastSeen: Long = System.currentTimeMillis()
    )

    data class ServiceSnapshot(
        val isPaired: Boolean,
        val connectionState: Int, // 0=未连接/搜索中, 1=已连接, 2=密钥失效(403), 3=限流(429), -1=握手中
        val channelMode: String,  // "LAN", "REMOTE", ""
        val pcName: String,
        val activeHost: String,
        val remoteUrl: String,
        val lastSavedPcIp: String,
        val knownLanIps: List<String>,
        val keyFingerprint: String,
        val lanUnreachableInCurrentWifi: Boolean,
        val secureStorageReady: Boolean,
        val autoSync: Boolean,
        val lastSyncEvent: String,
        val discoveredDevices: List<DiscoveredDevice>
    )

    fun interface StateListener {
        fun onStateChanged(snapshot: ServiceSnapshot)
    }

    companion object {
        const val CHANNEL_ID = "cross_clip_silent_v2"
        const val ALERT_CHANNEL_ID = "cross_clip_auth_alert_v2"
        const val NOTIFICATION_ID = 1001
        const val AUTH_ALERT_NOTIFICATION_ID = 1002
        const val ACTION_MANUAL_SEND = "com.crossclip.app.ACTION_MANUAL_SEND"
        const val EXTRA_LAUNCH_QR_SCAN = "com.crossclip.app.EXTRA_LAUNCH_QR_SCAN"
        private const val RATE_LIMIT_AUTO_RECOVER_MS = 305_000L

        @Volatile
        var instance: SyncForegroundService? = null
            private set

        private val stateListeners = CopyOnWriteArraySet<StateListener>()

        fun addStateListener(listener: StateListener) {
            stateListeners.add(listener)
            instance?.notifyStateListeners()
        }

        fun removeStateListener(listener: StateListener) {
            stateListeners.remove(listener)
        }
    }

    private lateinit var clipboardManager: ClipboardManager
    private lateinit var pairingStore: PairingStore
    private val mainHandler = Handler(Looper.getMainLooper())
    private val recentHashes = ArrayDeque<String>(50)
    private val inFlightHashes = HashSet<String>()
    private val delayedReadRunnable180 = Runnable { readAndProcessLocalClipboard() }
    private val delayedReadRunnable450 = Runnable { readAndProcessLocalClipboard() }
    private val rateLimitRecoverRunnable = Runnable {
        workerExecutor.execute {
            if (connectionState == 3 && profile.isPaired()) {
                DebugLogger.log("SVC_NET", "429 限流锁定期满，自动恢复重连")
                connectionState = 0
                notifyStateListeners()
                triggerFastReconnect("429 限流解冻恢复", preferRemoteImmediately = !isOnWifiOrEthernet())
            }
        }
    }

    private lateinit var lanDiscovery: LanDiscovery
    private lateinit var nsdHelper: NsdHelper
    private lateinit var sseClient: SseClient
    private var localHttpServer: LocalHttpServer? = null

    private val discoveredDevices = java.util.concurrent.ConcurrentHashMap<String, DiscoveredDevice>()
    private val connectTokenCounter = AtomicLong(0)
    private val lanUpgradeInFlight = AtomicBoolean(false)

    @Volatile
    private var profile: PairingProfile = PairingProfile()
    @Volatile
    var currentPcIp: String = ""
        private set
    @Volatile
    var currentBaseUrl: String = ""
        private set
    @Volatile
    var currentChannelMode: String = ""
        private set
    @Volatile
    private var pendingBaseUrl: String = ""
    @Volatile
    var connectionState: Int = 0
        private set
    @Volatile
    private var lanUnreachableForCurrentNetwork = false
    @Volatile
    private var lastRemoteFallbackScheduledAt = 0L

    private var deviceId: String = "android_phone"
    private var deviceName: String = "安卓手机"
    private var autoSync: Boolean = true
    @Volatile
    private var selfTestWriteInProgress = false
    @Volatile
    private var lastSyncEvent = "等待剪贴板变化"

    private var watchdogExecutor: ScheduledExecutorService? = null
    private var screenStateReceiver: BroadcastReceiver? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private val workerExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "CrossClip-Worker").apply { isDaemon = true }
    }

    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener {
        DebugLogger.log("CLIP_SYS", "原生 PrimaryClipChangedListener 触发")
        onLocalClipboardChanged()
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        DebugLogger.init(applicationContext)
        DebugLogger.log("SVC_LIFECYCLE", "SyncForegroundService.onCreate (v2)")

        pairingStore = PairingStore(applicationContext)
        val ipcToken = pairingStore.getOrCreateIpcToken()
        ShizukuPrivilegeHelper.setIpcToken(ipcToken)
        ShizukuClipboardManager.init(applicationContext)
        ShizukuPrivilegeHelper.applySystemWhitelists(applicationContext)

        clipboardManager = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboardManager.addPrimaryClipChangedListener(clipListener)

        ShizukuClipboardManager.registerListener {
            DebugLogger.log("CLIP_SHIZUKU", "Shizuku 特权监听回调触发")
            onLocalClipboardChanged()
        }
        ShizukuClipboardManager.startPolling {
            onLocalClipboardChanged()
        }

        loadPreferences()
        createNotificationChannels()
        startForeground(
            NOTIFICATION_ID,
            buildNotification(if (profile.isPaired()) "正在建立 256-bit 加密通道..." else "等待扫码配对电脑")
        )

        // 受 256-bit X-IPC-Token 双向鉴权保护的纯回环 127.0.0.1:18237 守护回调服务
        localHttpServer = LocalHttpServer(
            port = 18237,
            ipcToken = ipcToken,
            onLocalDaemonClipReceived = { daemonClipText ->
                DebugLogger.log("CLIP_DAEMON", "收到已鉴权 ClipShellDaemon 剪贴板变更")
                onLocalClipboardTextDetected(daemonClipText, "ClipShellDaemon")
            }
        )
        localHttpServer?.start()

        initNetwork()
        registerScreenStateReceiver()
        registerNetworkCallback()
        startLowPowerWatchdog()
        notifyStateListeners()
    }

    fun getSnapshot(): ServiceSnapshot {
        val prof = profile
        val host = when {
            connectionState == 1 && currentBaseUrl.isNotEmpty() -> HttpUploader.displayHost(currentBaseUrl)
            prof.remoteUrl.isNotEmpty() -> HttpUploader.displayHost(prof.remoteUrl)
            prof.lastSavedPcIp.isNotEmpty() -> prof.lastSavedPcIp
            else -> ""
        }
        return ServiceSnapshot(
            isPaired = prof.isPaired(),
            connectionState = connectionState,
            channelMode = currentChannelMode,
            pcName = prof.deviceName.ifEmpty { "未配对电脑" },
            activeHost = host,
            remoteUrl = prof.remoteUrl,
            lastSavedPcIp = prof.lastSavedPcIp,
            knownLanIps = prof.lanIps,
            keyFingerprint = prof.fingerprint(),
            lanUnreachableInCurrentWifi = lanUnreachableForCurrentNetwork,
            secureStorageReady = pairingStore.isSecureStorageReady,
            autoSync = autoSync,
            lastSyncEvent = lastSyncEvent,
            discoveredDevices = getDiscoveredDeviceList()
        )
    }

    private fun notifyStateListeners() {
        val snap = getSnapshot()
        mainHandler.post {
            for (listener in stateListeners) {
                try {
                    listener.onStateChanged(snap)
                } catch (_: Exception) {}
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                try {
                    TileService.requestListeningState(
                        applicationContext,
                        ComponentName(applicationContext, SendClipTileService::class.java)
                    )
                } catch (_: Exception) {}
            }
        }
    }

    private fun startLowPowerWatchdog() {
        watchdogExecutor?.shutdownNow()
        val executor = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "CrossClip-Watchdog").apply { isDaemon = true }
        }
        watchdogExecutor = executor
        executor.scheduleWithFixedDelay({
            if (connectionState == 0 && profile.isPaired()) {
                triggerFastReconnect("低功耗周期自愈")
            }
        }, 45, 45, TimeUnit.SECONDS)
    }

    private fun loadPreferences() {
        val sp = getSharedPreferences("cross_clip_config", Context.MODE_PRIVATE)
        deviceId = sp.getString("device_id", "android_" + Build.MODEL.replace(" ", "_")) ?: "android"
        deviceName = sp.getString("device_name", Build.MODEL) ?: "安卓手机"
        autoSync = sp.getBoolean("auto_sync", true)
        profile = pairingStore.loadProfile()
        DebugLogger.log(
            "SVC_CONFIG",
            "加载 v2 配置: paired=${profile.isPaired()}, devId=${profile.deviceId}, fp=${profile.fingerprint()}, autoSync=$autoSync"
        )
    }

    fun applyPairingPayload(
        payload: PairingPayload,
        callback: ((success: Boolean, statusCode: Int, name: String?) -> Unit)? = null
    ) {
        workerExecutor.execute {
            DebugLogger.log("PAIRING", "导入 v2 配对信息: name=${payload.deviceName}, id=${payload.deviceId}")
            connectTokenCounter.incrementAndGet()
            pendingBaseUrl = ""
            lanUnreachableForCurrentNetwork = false
            lanUpgradeInFlight.set(false)
            mainHandler.removeCallbacks(rateLimitRecoverRunnable)
            if (::sseClient.isInitialized) {
                sseClient.disconnect(notifyChange = false)
                sseClient.resetSeq()
            }
            profile = pairingStore.savePairing(payload)
            connectionState = 0
            currentBaseUrl = ""
            currentChannelMode = ""
            currentPcIp = ""
            cancelAuthAlertNotification()
            notifyStateListeners()

            val onWifi = isOnWifiOrEthernet()
            val lanCandidates = buildLanCandidates(profile)
            if (onWifi && lanCandidates.isNotEmpty()) {
                HttpUploader.probeLanIpsParallel(
                    lanIps = lanCandidates,
                    httpPort = profile.httpPort,
                    expectedDeviceId = profile.deviceId,
                    onHit = { ip, _, _, port ->
                        workerExecutor.execute {
                            val lanBase = HttpUploader.normalizeBaseUrl(ip, port)
                            connectToEndpointInternal(lanBase, profile.secretKey, isAuto = false, callback = callback)
                        }
                    },
                    onAllFailed = {
                        workerExecutor.execute {
                            lanUnreachableForCurrentNetwork = true
                            if (profile.remoteUrl.isNotEmpty()) {
                                connectToEndpointInternal(profile.remoteUrl, profile.secretKey, isAuto = false, callback = callback)
                            } else {
                                mainHandler.post { callback?.invoke(false, -1, null) }
                            }
                        }
                    }
                )
            } else if (profile.remoteUrl.isNotEmpty()) {
                connectToEndpointInternal(profile.remoteUrl, profile.secretKey, isAuto = false, callback = callback)
            } else if (lanCandidates.isNotEmpty()) {
                val lanBase = HttpUploader.normalizeBaseUrl(lanCandidates.first(), profile.httpPort)
                connectToEndpointInternal(lanBase, profile.secretKey, isAuto = false, callback = callback)
            } else {
                mainHandler.post { callback?.invoke(false, -1, null) }
            }
        }
    }

    fun saveRemoteUrl(rawUrl: String): String {
        val normalized = if (rawUrl.isBlank()) "" else HttpUploader.normalizeRemoteHttpsUrl(rawUrl)
        profile = pairingStore.updateRuntimeEndpoints(remoteUrl = normalized)
        notifyStateListeners()
        return normalized
    }

    fun clearSavedHistory() {
        workerExecutor.execute {
            DebugLogger.log("SVC_ACTION", "清除配对密钥与连接状态")
            connectTokenCounter.incrementAndGet()
            pendingBaseUrl = ""
            lanUnreachableForCurrentNetwork = false
            lanUpgradeInFlight.set(false)
            mainHandler.removeCallbacks(rateLimitRecoverRunnable)
            if (::sseClient.isInitialized) {
                sseClient.disconnect(notifyChange = false)
                sseClient.resetSeq()
            }
            connectionState = 0
            if (::lanDiscovery.isInitialized) {
                lanDiscovery.isConnected = false
            }
            currentPcIp = ""
            currentBaseUrl = ""
            currentChannelMode = ""
            discoveredDevices.clear()
            pairingStore.clearPairing()
            profile = pairingStore.loadProfile()
            cancelAuthAlertNotification()
            mainHandler.post { updateNotification("已解除配对，请扫码重新连接电脑") }
            notifyStateListeners()
        }
    }

    fun disconnectCurrentPc() {
        workerExecutor.execute {
            DebugLogger.log("SVC_ACTION", "手动断开当前连接")
            connectTokenCounter.incrementAndGet()
            pendingBaseUrl = ""
            lanUpgradeInFlight.set(false)
            if (::sseClient.isInitialized) {
                sseClient.disconnect(notifyChange = false)
            }
            connectionState = 0
            if (::lanDiscovery.isInitialized) {
                lanDiscovery.isConnected = false
            }
            currentBaseUrl = ""
            currentChannelMode = ""
            mainHandler.post { updateNotification("已手动断开连接") }
            notifyStateListeners()
        }
    }

    fun triggerRescan() {
        workerExecutor.execute {
            DebugLogger.log("DISCOVERY", "用户主动刷新双通道")
            connectTokenCounter.incrementAndGet()
            pendingBaseUrl = ""
            lanUnreachableForCurrentNetwork = false
            lanUpgradeInFlight.set(false)
            mainHandler.removeCallbacks(rateLimitRecoverRunnable)
            if (::sseClient.isInitialized) {
                sseClient.disconnect(notifyChange = false)
            }
            connectionState = 0
            if (::lanDiscovery.isInitialized) {
                lanDiscovery.isConnected = false
            }
            currentPcIp = ""
            currentBaseUrl = ""
            currentChannelMode = ""
            discoveredDevices.clear()
            notifyStateListeners()

            try {
                nsdHelper.stopDiscovery()
                lanDiscovery.stopDiscovery()
            } catch (_: Exception) {}
            nsdHelper.startDiscovery()
            lanDiscovery.startDiscovery(deviceId, deviceName, buildLanCandidates(profile), profile.httpPort)
            if (profile.isPaired()) {
                triggerFastReconnect("用户手动刷新", preferRemoteImmediately = !isOnWifiOrEthernet())
            }
        }
    }

    private fun buildLanCandidates(prof: PairingProfile): List<String> {
        val list = mutableListOf<String>()
        if (prof.lastSavedPcIp.isNotEmpty()) list.add(prof.lastSavedPcIp)
        list.addAll(prof.lanIps)
        return list.filter { HttpUploader.isPrivateLanIpv4(it) }.distinct()
    }

    /**
     * 安全处理 403/429：
     * 若错误来自未加密的局域网 HTTP 通道，且配置了可信 HTTPS 公网地址，先回退 HTTPS 二次核实，
     * 防止同局域网恶意主机伪造 403/429 永久锁死全局同步通道。
     */
    private fun handleAuthOrRateError(
        fromRemote: Boolean,
        statusCode: Int,
        fallbackSecretKey: String
    ) {
        workerExecutor.execute {
            val prof = profile
            if (!fromRemote && prof.remoteUrl.isNotEmpty() && prof.isPaired()) {
                DebugLogger.log(
                    "SVC_SEC",
                    "局域网 HTTP 返回 $statusCode，为防同网段伪造锁死，转交 HTTPS 公网通道核验"
                )
                lanUnreachableForCurrentNetwork = true
                connectToEndpointInternal(prof.remoteUrl, fallbackSecretKey, isAuto = true, callback = null)
                return@execute
            }

            connectTokenCounter.incrementAndGet()
            pendingBaseUrl = ""
            lanUpgradeInFlight.set(false)
            if (::sseClient.isInitialized) {
                sseClient.disconnect(notifyChange = false)
            }
            if (::lanDiscovery.isInitialized) {
                lanDiscovery.isConnected = false
            }
            currentBaseUrl = ""
            currentChannelMode = ""

            if (statusCode == 403) {
                connectionState = 2
                mainHandler.removeCallbacks(rateLimitRecoverRunnable)
                mainHandler.post {
                    updateNotification("配对密钥已更新，请重新扫码")
                    postAuthExpiredAlertNotification()
                }
            } else {
                connectionState = 3
                mainHandler.removeCallbacks(rateLimitRecoverRunnable)
                mainHandler.postDelayed(rateLimitRecoverRunnable, RATE_LIMIT_AUTO_RECOVER_MS)
                mainHandler.post {
                    updateNotification("尝试次数过多已锁定，5 分钟后自动恢复")
                }
            }
            notifyStateListeners()
        }
    }

    private fun resetChannelAndReconnect(reason: String, preferRemoteImmediately: Boolean = false) {
        workerExecutor.execute {
            if (connectionState == 2 || connectionState == 3) return@execute
            connectTokenCounter.incrementAndGet()
            pendingBaseUrl = ""
            lanUpgradeInFlight.set(false)
            if (::sseClient.isInitialized) {
                sseClient.disconnect(notifyChange = false)
            }
            connectionState = 0
            if (::lanDiscovery.isInitialized) {
                lanDiscovery.isConnected = false
            }
            currentBaseUrl = ""
            currentChannelMode = ""
            notifyStateListeners()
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

    fun triggerFastReconnect(reason: String, preferRemoteImmediately: Boolean = false) {
        workerExecutor.execute {
            val prof = profile
            if (!prof.isPaired() || connectionState == 1 || connectionState == 2 || connectionState == 3) {
                return@execute
            }
            val onWifi = isOnWifiOrEthernet()
            val lanCandidates = buildLanCandidates(prof)
            DebugLogger.log(
                "FAST_RECONNECT",
                "触发双通道重连 ($reason): onWifi=$onWifi, lanUnreachable=$lanUnreachableForCurrentNetwork, lanCandidates=$lanCandidates"
            )

            if (!onWifi || preferRemoteImmediately || (lanUnreachableForCurrentNetwork && prof.remoteUrl.isNotEmpty())) {
                if (prof.remoteUrl.isNotEmpty() && !(connectionState == -1 && pendingBaseUrl == prof.remoteUrl)) {
                    connectToEndpointInternal(prof.remoteUrl, prof.secretKey, isAuto = true, callback = null)
                }
                return@execute
            }

            if (lanCandidates.isNotEmpty()) {
                HttpUploader.probeLanIpsParallel(
                    lanIps = lanCandidates,
                    httpPort = prof.httpPort,
                    expectedDeviceId = prof.deviceId,
                    onHit = { ip, _, _, port ->
                        workerExecutor.execute {
                            if (connectionState != 1 && connectionState != 2 && connectionState != 3) {
                                val lanBase = HttpUploader.normalizeBaseUrl(ip, port)
                                connectToEndpointInternal(lanBase, prof.secretKey, isAuto = true, callback = null)
                            }
                        }
                    },
                    onAllFailed = {}
                )
            }

            if (::lanDiscovery.isInitialized) {
                lanDiscovery.requestImmediateScan(lanCandidates, prof.httpPort)
            }

            if (prof.remoteUrl.isNotEmpty()) {
                val now = System.currentTimeMillis()
                if (now - lastRemoteFallbackScheduledAt >= 1200L) {
                    lastRemoteFallbackScheduledAt = now
                    mainHandler.postDelayed({
                        workerExecutor.execute {
                            val latestProf = profile
                            if (connectionState != 1 && connectionState != 2 && connectionState != 3
                                && latestProf.isPaired() && latestProf.remoteUrl.isNotEmpty()
                                && !(connectionState == -1 && pendingBaseUrl == latestProf.remoteUrl)
                            ) {
                                DebugLogger.log("FAST_RECONNECT", "局域网 1.5s 未命中，无缝切公网保通")
                                connectToEndpointInternal(latestProf.remoteUrl, latestProf.secretKey, isAuto = true, callback = null)
                            }
                        }
                    }, 1500L)
                }
            }
        }
    }

    private fun attemptSilentLanUpgrade(lanIps: List<String>, httpPort: Int, targetDeviceId: String) {
        if (!isOnWifiOrEthernet() || currentChannelMode != "REMOTE" || connectionState != 1) return
        if (lanUnreachableForCurrentNetwork || lanIps.isEmpty()) return
        if (!lanUpgradeInFlight.compareAndSet(false, true)) return

        DebugLogger.log("LAN_UPGRADE", "公网引导收到实时内网坐标 $lanIps，开始精准单点探活升回 LAN")
        HttpUploader.probeLanIpsParallel(
            lanIps = lanIps,
            httpPort = httpPort,
            expectedDeviceId = targetDeviceId,
            onHit = { ip, _, devName, port ->
                workerExecutor.execute {
                    if (connectionState != 1 || currentChannelMode != "REMOTE" || !isOnWifiOrEthernet()) {
                        lanUpgradeInFlight.set(false)
                        return@execute
                    }
                    val lanBase = HttpUploader.normalizeBaseUrl(ip, port)
                    DebugLogger.log("LAN_UPGRADE", "精准探活命中 $lanBase，静默热切回局域网直连")
                    hotSwitchToLan(lanBase, ip, port, devName)
                }
            },
            onAllFailed = {
                lanUpgradeInFlight.set(false)
                lanUnreachableForCurrentNetwork = true
                DebugLogger.log("LAN_UPGRADE", "内网坐标不可达（疑似 AP 隔离），安静停留 256-bit 加密公网通道")
                notifyStateListeners()
            }
        )
    }

    private fun hotSwitchToLan(lanBase: String, ip: String, port: Int, fallbackName: String) {
        val prof = profile
        if (!prof.isPaired()) {
            lanUpgradeInFlight.set(false)
            return
        }
        val token = connectTokenCounter.incrementAndGet()
        HttpUploader.verifyAuthByUrl(lanBase, prof.secretKey, deviceId, deviceName) { res ->
            workerExecutor.execute {
                lanUpgradeInFlight.set(false)
                if (token != connectTokenCounter.get()) return@execute
                if (res.success) {
                    applyHandshakeSuccess(lanBase, isRemote = false, res = res, fallbackName = fallbackName, overrideIp = ip, overridePort = port)
                } else {
                    DebugLogger.log("LAN_UPGRADE", "局域网热切握手失败 (${res.statusCode})，继续保持公网加密连接")
                }
            }
        }
    }

    private fun connectToEndpointInternal(
        baseUrl: String,
        secretKey: String,
        isAuto: Boolean,
        callback: ((success: Boolean, statusCode: Int, name: String?) -> Unit)?
    ) {
        val normalized = HttpUploader.normalizeBaseUrl(baseUrl, profile.httpPort)
        if (normalized.isEmpty() || !CryptoUtil.isValidMasterKey(secretKey)) {
            mainHandler.post { callback?.invoke(false, -1, null) }
            return
        }
        val isRemote = HttpUploader.isRemoteBaseUrl(normalized)
        if (isAuto && connectionState == -1 && pendingBaseUrl == normalized) return

        val token = connectTokenCounter.incrementAndGet()
        pendingBaseUrl = normalized
        if (::sseClient.isInitialized) {
            sseClient.disconnect(notifyChange = false)
        }
        connectionState = -1
        notifyStateListeners()

        HttpUploader.verifyAuthByUrl(normalized, secretKey, deviceId, deviceName) { res ->
            workerExecutor.execute {
                if (token != connectTokenCounter.get()) return@execute
                pendingBaseUrl = ""
                when {
                    res.success -> {
                        applyHandshakeSuccess(normalized, isRemote, res)
                        mainHandler.post { callback?.invoke(true, 200, profile.deviceName) }
                    }
                    res.statusCode == 403 || res.statusCode == 429 -> {
                        handleAuthOrRateError(isRemote, res.statusCode, secretKey)
                        mainHandler.post { callback?.invoke(false, res.statusCode, null) }
                    }
                    else -> {
                        connectionState = 0
                        notifyStateListeners()
                        if (isAuto && !isRemote && profile.remoteUrl.isNotEmpty()) {
                            connectToEndpointInternal(profile.remoteUrl, secretKey, isAuto = true, callback = null)
                        } else if (!isAuto) {
                            mainHandler.post { updateNotification("无法连接到目标地址") }
                        }
                        mainHandler.post { callback?.invoke(false, res.statusCode, null) }
                    }
                }
            }
        }
    }

    private fun applyHandshakeSuccess(
        normalizedBaseUrl: String,
        isRemote: Boolean,
        res: AuthHandshakeResult,
        fallbackName: String = "Windows 电脑",
        overrideIp: String? = null,
        overridePort: Int? = null
    ) {
        cancelAuthAlertNotification()
        mainHandler.removeCallbacks(rateLimitRecoverRunnable)
        connectionState = 1
        if (::lanDiscovery.isInitialized) {
            lanDiscovery.isConnected = true
        }
        currentBaseUrl = normalizedBaseUrl
        currentChannelMode = if (isRemote) "REMOTE" else "LAN"

        val finalName = res.deviceName?.ifEmpty { null } ?: profile.deviceName.ifEmpty { fallbackName }
        val finalDevId = res.deviceId?.ifEmpty { null } ?: profile.deviceId
        val finalPort = overridePort ?: res.httpPort
        val hostOnly = overrideIp ?: HttpUploader.displayHost(normalizedBaseUrl).substringBefore(":")
        currentPcIp = if (isRemote) HttpUploader.displayHost(normalizedBaseUrl) else hostOnly

        val mergedRemote = res.remoteUrl?.let { HttpUploader.normalizeRemoteHttpsUrl(it) }?.ifEmpty { null }
            ?: if (isRemote) normalizedBaseUrl else profile.remoteUrl

        // 电脑端重启后 boot_id 变更或 latest_seq 回退时，强制对齐本地 seq 基线，彻底解决重启后丢消息
        val serverBootId = res.bootId.orEmpty()
        val serverRestarted = (serverBootId.isNotEmpty() && profile.lastBootId.isNotEmpty() && serverBootId != profile.lastBootId) ||
            (res.latestSeq < profile.lastSeq)
        val firstPairing = profile.lastSeq == 0L && res.latestSeq > 0L

        val effectiveSeq = when {
            serverRestarted -> {
                DebugLogger.log("SVC_SEQ", "检测到电脑端已重启 (bootId 变更或 seq 回退)，重置本地序列号为 ${res.latestSeq}")
                sseClient.resetSeq(res.latestSeq, serverBootId)
                res.latestSeq
            }
            firstPairing -> res.latestSeq
            else -> profile.lastSeq
        }

        profile = pairingStore.updateRuntimeEndpoints(
            deviceId = finalDevId,
            deviceName = finalName,
            httpPort = finalPort,
            remoteUrl = mergedRemote,
            lanIps = res.lanIps.ifEmpty { null },
            lastSavedPcIp = if (!isRemote) hostOnly else null,
            lastBootId = serverBootId.ifEmpty { null },
            resetSeqTo = if (serverRestarted || firstPairing) effectiveSeq else null
        )

        val modeTag = if (isRemote) "公网加密" else "局域网直连"
        mainHandler.post { updateNotification("已连接 ($modeTag · $finalName)") }
        sseClient.connect(
            baseEventsUrl = "$normalizedBaseUrl/events",
            secretKey = profile.secretKey,
            deviceId = deviceId,
            deviceName = deviceName,
            initialLastSeq = effectiveSeq,
            expectedBootId = serverBootId
        )
        notifyStateListeners()

        if (isRemote && res.lanIps.isNotEmpty() && isOnWifiOrEthernet()) {
            attemptSilentLanUpgrade(res.lanIps, finalPort, finalDevId)
        }
    }

    private fun registerNetworkCallback() {
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    val onWifi = isOnWifiOrEthernet()
                    lanUnreachableForCurrentNetwork = false
                    workerExecutor.execute {
                        if (!profile.isPaired() || connectionState == 2 || connectionState == 3) return@execute
                        if (connectionState == 1 && currentBaseUrl.isNotEmpty()) {
                            if (onWifi && currentChannelMode == "REMOTE" && profile.lanIps.isNotEmpty()) {
                                attemptSilentLanUpgrade(profile.lanIps, profile.httpPort, profile.deviceId)
                            }
                            val activeUrl = currentBaseUrl
                            val activeIsRemote = HttpUploader.isRemoteBaseUrl(activeUrl)
                            HttpUploader.checkEndpointAlive(activeUrl, profile.secretKey, deviceId, deviceName) { ok, code ->
                                workerExecutor.execute {
                                    if (activeUrl != currentBaseUrl) return@execute
                                    if (code == 403 || code == 429) {
                                        handleAuthOrRateError(activeIsRemote, code, profile.secretKey)
                                    } else if (!ok) {
                                        resetChannelAndReconnect("网络切换原通道失活", preferRemoteImmediately = !isOnWifiOrEthernet())
                                    }
                                }
                            }
                        } else if (connectionState == 0) {
                            triggerFastReconnect("网络恢复", preferRemoteImmediately = !onWifi)
                        }
                    }
                }

                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                    val hasWifi = networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                        networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                    val hasCell = networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                    if (hasCell && !hasWifi && connectionState == 1 && currentChannelMode == "LAN" && profile.remoteUrl.isNotEmpty()) {
                        resetChannelAndReconnect("切蜂窝流量秒切公网", preferRemoteImmediately = true)
                    }
                }

                override fun onLost(network: Network) {
                    lanUnreachableForCurrentNetwork = false
                    val tokenAtLost = connectTokenCounter.get()
                    mainHandler.postDelayed({
                        workerExecutor.execute {
                            // 若 350ms 内已有新的连接事务接管，绝不误杀新连接
                            if (tokenAtLost != connectTokenCounter.get()) return@execute
                            if (!profile.isPaired() || connectionState == 2 || connectionState == 3) return@execute
                            if (hasActiveInternet()) {
                                if (currentChannelMode == "LAN" || connectionState != 1) {
                                    resetChannelAndReconnect("原网断开切换备选网络", preferRemoteImmediately = !isOnWifiOrEthernet())
                                }
                            } else {
                                connectTokenCounter.incrementAndGet()
                                pendingBaseUrl = ""
                                lanUpgradeInFlight.set(false)
                                if (::sseClient.isInitialized) sseClient.disconnect(notifyChange = false)
                                connectionState = 0
                                if (::lanDiscovery.isInitialized) lanDiscovery.isConnected = false
                                currentBaseUrl = ""
                                currentChannelMode = ""
                                mainHandler.post { updateNotification("网络已断开，等待网络恢复...") }
                                notifyStateListeners()
                            }
                        }
                    }, 350L)
                }
            }
            networkCallback = callback
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                cm.registerDefaultNetworkCallback(callback)
            }
        } catch (e: Exception) {
            DebugLogger.log("NET_CALLBACK", "注册网络监听失败: ${e.message}")
        }
    }

    private fun registerScreenStateReceiver() {
        screenStateReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val action = intent?.action ?: return
                if (action == Intent.ACTION_SCREEN_ON || action == Intent.ACTION_USER_PRESENT) {
                    if (profile.isPaired() && connectionState == 0) {
                        triggerFastReconnect("亮屏唤醒自愈", preferRemoteImmediately = !isOnWifiOrEthernet())
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(screenStateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(screenStateReceiver, filter)
        }
    }

    private fun initNetwork() {
        sseClient = SseClient(
            onTextReceived = { text, seq, bootId, _ ->
                if (profile.isPaired() && seq > 0) {
                    profile = pairingStore.updateLastSeq(seq, bootId.ifEmpty { null })
                }
                onNetworkTextReceived(text)
            },
            onConnectionChanged = { connected ->
                workerExecutor.execute {
                    if (connected) {
                        connectionState = 1
                        if (::lanDiscovery.isInitialized) lanDiscovery.isConnected = true
                    } else {
                        val wasLan = currentChannelMode == "LAN"
                        if (connectionState == 1) connectionState = 0
                        if (::lanDiscovery.isInitialized) lanDiscovery.isConnected = false
                        if (profile.isPaired() && connectionState != 2 && connectionState != 3 && wasLan && profile.remoteUrl.isNotEmpty()) {
                            resetChannelAndReconnect("局域网 SSE 断开切公网", preferRemoteImmediately = true)
                        }
                    }
                    val modeTag = if (currentChannelMode == "REMOTE") "公网加密" else "局域网直连"
                    val statusText = if (connected) "已连接 ($modeTag · ${profile.deviceName})" else "正在自动重连电脑..."
                    mainHandler.post { updateNotification(statusText) }
                    notifyStateListeners()
                }
            },
            onAuthRejected = {
                val isRemote = currentChannelMode == "REMOTE"
                handleAuthOrRateError(isRemote, 403, profile.secretKey)
            },
            onRateLimited = {
                val isRemote = currentChannelMode == "REMOTE"
                handleAuthOrRateError(isRemote, 429, profile.secretKey)
            }
        )

        nsdHelper = NsdHelper(
            this,
            onDeviceFound = { devId, name, ip, port -> onDeviceDiscovered(devId, name, ip, port) },
            onDeviceLost = { _ -> }
        )
        nsdHelper.startDiscovery()

        lanDiscovery = LanDiscovery(this) { devId, name, ip, httpPort ->
            onDeviceDiscovered(devId, name, ip, httpPort)
        }
        lanDiscovery.startDiscovery(deviceId, deviceName, buildLanCandidates(profile), profile.httpPort)

        if (profile.isPaired()) {
            triggerFastReconnect("服务初始化", preferRemoteImmediately = !isOnWifiOrEthernet())
        }
    }

    fun getDiscoveredDeviceList(): List<DiscoveredDevice> {
        val now = System.currentTimeMillis()
        val it = discoveredDevices.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            if (connectionState == 1 && (entry.value.ip == currentPcIp || entry.key == profile.deviceId)) {
                entry.value.lastSeen = now
                continue
            }
            if (now - entry.value.lastSeen > 20_000L) {
                it.remove()
            }
        }
        return ArrayList(discoveredDevices.values)
    }

    private fun onDeviceDiscovered(devId: String, name: String, ip: String, httpPort: Int) {
        workerExecutor.execute {
            val now = System.currentTimeMillis()
            var foundKey: String? = null
            for ((k, v) in discoveredDevices) {
                if (v.ip == ip || k == devId) {
                    foundKey = k
                    break
                }
            }
            val finalDevId = if (foundKey != null) {
                val old = discoveredDevices.remove(foundKey)
                val chosenId = if (!devId.startsWith("pc_")) devId else (old?.deviceId ?: devId)
                val chosenName = if (name.isNotEmpty() && name != "Windows 电脑") name else (old?.name ?: name)
                discoveredDevices[chosenId] = DiscoveredDevice(chosenId, chosenName, ip, httpPort, now)
                chosenId
            } else {
                discoveredDevices[devId] = DiscoveredDevice(devId, name, ip, httpPort, now)
                devId
            }
            notifyStateListeners()

            val prof = profile
            if (!prof.isPaired() || connectionState == 2 || connectionState == 3) return@execute
            val isSameTarget = prof.deviceId.isEmpty() || finalDevId == prof.deviceId
            if (!isSameTarget) return@execute

            val lanBase = HttpUploader.normalizeBaseUrl(ip, httpPort)
            if (connectionState == 1) {
                // 仅允许 REMOTE -> LAN 静默升级（由 lanUpgradeInFlight 互斥保护）；已稳定在 LAN 时严禁多网卡间乒乓热切
                if (currentChannelMode == "REMOTE" && isOnWifiOrEthernet() && lanUpgradeInFlight.compareAndSet(false, true)) {
                    hotSwitchToLan(lanBase, ip, httpPort, name)
                }
            } else if (connectionState == 0 || (connectionState == -1 && lanBase != pendingBaseUrl && pendingBaseUrl != prof.remoteUrl)) {
                connectToEndpointInternal(lanBase, prof.secretKey, isAuto = true, callback = null)
            }
        }
    }

    // --- 剪贴板监听与互传 ---

    fun acquireTransientWakeLock(timeoutMs: Long = 3000L) {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            val lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CrossClip::TransientSync")
            lock.setReferenceCounted(false)
            lock.acquire(timeoutMs)
        } catch (_: Exception) {}
    }

    fun suppressNextSyncForText(text: String) {
        if (text.isEmpty()) return
        val hash = CryptoUtil.computeHash(text)
        synchronized(recentHashes) {
            if (!recentHashes.contains(hash)) {
                recentHashes.add(hash)
                if (recentHashes.size > 50) recentHashes.removeFirst()
            }
        }
    }

    private fun onLocalClipboardChanged() {
        if (!autoSync || selfTestWriteInProgress) return
        readAndProcessLocalClipboard()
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
                if (!text.isNullOrEmpty()) readSource = "SystemClip"
            }
            if (!text.isNullOrEmpty()) {
                onLocalClipboardTextDetected(text, readSource)
            }
        } catch (e: Exception) {
            DebugLogger.log("CLIP_DETECT", "读取剪贴板异常: ${e.message}")
        }
    }

    private fun onLocalClipboardTextDetected(text: String, readSource: String, retryAttempt: Int = 0) {
        if (!autoSync || selfTestWriteInProgress || text.isEmpty()) return
        if (text.trim().startsWith("crossclip://pair?", ignoreCase = true)) return

        val hash = CryptoUtil.computeHash(text)
        synchronized(recentHashes) {
            if (recentHashes.contains(hash) || inFlightHashes.contains(hash)) return
            inFlightHashes.add(hash)
        }
        lastSyncEvent = "手机复制 · ${text.length} 字"
        notifyStateListeners()

        doBroadcastText(text) { success, code, fromRemote ->
            synchronized(recentHashes) {
                inFlightHashes.remove(hash)
                if (success) {
                    if (!recentHashes.contains(hash)) {
                        recentHashes.add(hash)
                        if (recentHashes.size > 50) recentHashes.removeFirst()
                    }
                }
            }
            if (code == 403 || code == 429) {
                handleAuthOrRateError(fromRemote, code, profile.secretKey)
                return@doBroadcastText
            }
            if (!success) {
                if (profile.isPaired() && connectionState != 2 && connectionState != 3) {
                    resetChannelAndReconnect("同步未送达自愈", preferRemoteImmediately = profile.remoteUrl.isNotEmpty())
                }
                if (retryAttempt < 2) {
                    val delayMs = if (retryAttempt == 0) 800L else 2200L
                    mainHandler.postDelayed({
                        onLocalClipboardTextDetected(text, "$readSource-Retry${retryAttempt + 1}", retryAttempt + 1)
                    }, delayMs)
                }
            }
        }
    }

    private fun doBroadcastText(text: String, onComplete: ((Boolean, Int, Boolean) -> Unit)? = null) {
        acquireTransientWakeLock(3000L)
        val prof = profile
        if (!prof.isPaired() || connectionState == 2 || connectionState == 3) {
            onComplete?.invoke(false, -1, false)
            return
        }
        val primaryUrl = currentBaseUrl.ifEmpty { prof.remoteUrl }
        if (primaryUrl.isEmpty()) {
            onComplete?.invoke(false, -1, false)
            return
        }
        val primaryIsRemote = HttpUploader.isRemoteBaseUrl(primaryUrl)
        HttpUploader.sendClipboardByUrl(primaryUrl, text, deviceId, prof.secretKey) { success, code ->
            if (!success && code != 403 && code != 429 && !primaryIsRemote && prof.remoteUrl.isNotEmpty()) {
                DebugLogger.log("SVC_SEND", "局域网发送失败，公网应急补发")
                HttpUploader.sendClipboardByUrl(prof.remoteUrl, text, deviceId, prof.secretKey) { fallbackOk, fbCode ->
                    if (fallbackOk && currentChannelMode == "LAN") {
                        resetChannelAndReconnect("局域网发送失效切公网", preferRemoteImmediately = true)
                    }
                    onComplete?.invoke(fallbackOk, fbCode, true)
                }
            } else {
                onComplete?.invoke(success, code, primaryIsRemote)
            }
        }
    }

    private fun onNetworkTextReceived(text: String) {
        acquireTransientWakeLock(3000L)
        suppressNextSyncForText(text)
        lastSyncEvent = "已同步电脑 · ${text.length} 字"
        notifyStateListeners()

        mainHandler.post {
            if (ShizukuClipboardManager.isReady()) {
                if (ShizukuClipboardManager.writeClipboard(text)) {
                    DebugLogger.log("CLIP_WRITE", "Shizuku 静默写入成功")
                    return@post
                }
            }
            try {
                clipboardManager.setPrimaryClip(ClipData.newPlainText("CrossClip", text))
            } catch (e: Exception) {
                DebugLogger.log("CLIP_WRITE", "普通 setPrimaryClip 异常: ${e.message}")
            }
        }
    }

    fun sendTextManual(text: String, callback: ((Boolean) -> Unit)? = null) {
        if (text.isEmpty()) return
        if (text.trim().startsWith("crossclip://pair?", ignoreCase = true)) {
            mainHandler.post {
                Toast.makeText(applicationContext, "安全拦截：禁止向外同步配对链接", Toast.LENGTH_SHORT).show()
            }
            callback?.invoke(false)
            return
        }
        val prof = profile
        val targetUrl = currentBaseUrl.ifEmpty { prof.remoteUrl }
        if (!prof.isPaired() || targetUrl.isEmpty()) {
            mainHandler.post {
                Toast.makeText(applicationContext, "尚未配对电脑，请先扫码配对", Toast.LENGTH_SHORT).show()
            }
            callback?.invoke(false)
            return
        }
        val targetIsRemote = HttpUploader.isRemoteBaseUrl(targetUrl)
        HttpUploader.sendClipboardByUrl(targetUrl, text, deviceId, prof.secretKey) { success, code ->
            if (!success && code != 403 && code != 429 && !targetIsRemote && prof.remoteUrl.isNotEmpty()) {
                HttpUploader.sendClipboardByUrl(prof.remoteUrl, text, deviceId, prof.secretKey) { fbOk, fbCode ->
                    if (fbOk) {
                        suppressNextSyncForText(text)
                    } else if (fbCode == 403 || fbCode == 429) {
                        handleAuthOrRateError(true, fbCode, prof.secretKey)
                    }
                    mainHandler.post {
                        val msg = when {
                            fbOk -> "已通过公网加密发送"
                            fbCode == 403 -> "配对密钥已失效，请重新扫码"
                            fbCode == 429 -> "尝试次数过多已限流锁定"
                            else -> "发送失败，请检查电脑状态"
                        }
                        Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show()
                        callback?.invoke(fbOk)
                    }
                }
            } else {
                if (success) {
                    suppressNextSyncForText(text)
                } else if (code == 403 || code == 429) {
                    handleAuthOrRateError(targetIsRemote, code, prof.secretKey)
                }
                mainHandler.post {
                    val msg = when {
                        success -> "已发送至电脑"
                        code == 403 -> "配对密钥已失效，请重新扫码"
                        code == 429 -> "尝试次数过多已限流锁定"
                        else -> "发送失败，请检查电脑是否在线"
                    }
                    Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show()
                    callback?.invoke(success)
                }
            }
        }
    }

    fun sendCurrentClipboardManual() {
        try {
            var text: String? = if (ShizukuClipboardManager.isReady()) ShizukuClipboardManager.readClipboard() else null
            if (text.isNullOrEmpty()) {
                text = ShizukuClipboardManager.extractTextFromClipData(clipboardManager.primaryClip)
            }
            if (!text.isNullOrEmpty()) {
                sendTextManual(text)
            } else {
                Toast.makeText(applicationContext, "当前剪贴板为空或无读取权限", Toast.LENGTH_SHORT).show()
            }
        } catch (e: Exception) {
            Toast.makeText(applicationContext, "读取剪贴板异常: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    fun setSelfTestWriteMode(enabled: Boolean) {
        selfTestWriteInProgress = enabled
    }

    // --- 通知渠道 ---

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            try {
                nm?.deleteNotificationChannel("cross_clip_sync_channel")
                nm?.deleteNotificationChannel("cross_clip_channel")
            } catch (_: Exception) {}

            val silentChannel = NotificationChannel(
                CHANNEL_ID,
                "CrossClip 静默守护",
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                description = "保持后台剪贴板互传运行（可在系统通知设置中关闭视觉显示）"
                setShowBadge(false)
                enableLights(false)
                enableVibration(false)
                setSound(null, null)
                lockscreenVisibility = Notification.VISIBILITY_SECRET
            }
            val alertChannel = NotificationChannel(
                ALERT_CHANNEL_ID,
                "配对与安全提醒",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "电脑端重置配对密钥时提醒重新扫码"
                setShowBadge(true)
            }
            nm?.createNotificationChannel(silentChannel)
            nm?.createNotificationChannel(alertChannel)
        }
    }

    private fun postAuthExpiredAlertNotification() {
        val scanIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(EXTRA_LAUNCH_QR_SCAN, true)
        }
        val pendingIntent = PendingIntent.getActivity(
            this, 102, scanIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notif = NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
            .setContentTitle("CrossClip 配对密钥已更新")
            .setContentText("电脑端已重置密钥，点击重新扫码即可恢复同步")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .build()
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(AUTH_ALERT_NOTIFICATION_ID, notif)
    }

    private fun cancelAuthAlertNotification() {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(AUTH_ALERT_NOTIFICATION_ID)
        } catch (_: Exception) {}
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
        loadPreferences()
        if (connectionState != 1 && profile.isPaired()) {
            triggerFastReconnect("onStartCommand")
        }
        if (intent?.action == ACTION_MANUAL_SEND) {
            sendCurrentClipboardManual()
        }
        notifyStateListeners()
        return START_STICKY
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        DebugLogger.logTrimMemory(level)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        try {
            val restartIntent = Intent(applicationContext, SyncForegroundService::class.java)
            val pendingIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                PendingIntent.getForegroundService(
                    applicationContext, 3, restartIntent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
            } else {
                PendingIntent.getService(
                    applicationContext, 3, restartIntent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
            }
            val alarmManager = getSystemService(Context.ALARM_SERVICE) as AlarmManager
            alarmManager.set(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + 1000, pendingIntent)
        } catch (_: Exception) {}
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        super.onDestroy()
        mainHandler.removeCallbacksAndMessages(null)
        try { screenStateReceiver?.let { unregisterReceiver(it) } } catch (_: Exception) {}
        screenStateReceiver = null
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            networkCallback?.let { cm?.unregisterNetworkCallback(it) }
        } catch (_: Exception) {}
        networkCallback = null
        watchdogExecutor?.shutdownNow()
        watchdogExecutor = null
        workerExecutor.shutdownNow()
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
