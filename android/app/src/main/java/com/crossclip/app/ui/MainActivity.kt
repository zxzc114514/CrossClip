package com.crossclip.app.ui

import android.Manifest
import android.animation.ObjectAnimator
import android.app.ActivityManager
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.widget.NestedScrollView
import com.crossclip.app.BuildConfig
import com.crossclip.app.R
import com.crossclip.app.crypto.CryptoUtil
import com.crossclip.app.network.HttpUploader
import com.crossclip.app.service.SyncForegroundService
import com.crossclip.app.shizuku.ShizukuClipboardManager
import com.crossclip.app.storage.PairingPayload
import com.crossclip.app.storage.PairingUriParser
import com.crossclip.app.ui.motion.AnimatedBorderHeroView
import com.crossclip.app.ui.motion.MotionAware
import com.crossclip.app.ui.motion.MotionPolicy
import com.crossclip.app.ui.motion.RollingStatusTextView
import com.crossclip.app.ui.motion.SyncBridgePulseView
import com.crossclip.app.ui.motion.TactileActionButton
import com.crossclip.app.util.DebugLogger
import com.crossclip.app.util.PermissionHelper
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import rikka.shizuku.Shizuku
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    // 顶部栏与核心 Hero 仪表卡
    private lateinit var statusPill: RollingStatusTextView
    private lateinit var heroCard: AnimatedBorderHeroView
    private lateinit var llDeviceIdentity: View
    private lateinit var tvDeviceName: TextView
    private lateinit var tvDeviceMeta: TextView
    private lateinit var btnRefreshScan: View
    private lateinit var ivRefreshIcon: ImageView
    private lateinit var syncBridgeView: SyncBridgePulseView
    private lateinit var llHeroConnectedFooter: View
    private lateinit var tvHeroBackupStatus: TextView
    private lateinit var btnChannelDetail: TextView
    private lateinit var btnDisconnectPc: TextView
    private lateinit var llHeroPairingFooter: View
    private lateinit var btnScanQr: Button
    private lateinit var btnPastePairingUri: Button

    // 2×1 精密 Bento 方格
    private lateinit var cardBentoAutoSync: View
    private lateinit var switchAutoSync: SwitchCompat
    private lateinit var tvAutoSyncSub: TextView
    private lateinit var cardBentoDaemon: View
    private lateinit var tvDaemonBadge: TextView
    private lateinit var tvDaemonAction: TextView

    // 「最近同步」长文本安全卡片（固定 2 槽）
    private lateinit var btnTogglePrivacy: View
    private lateinit var ivPrivacyIcon: ImageView
    private lateinit var tvHistoryEmpty: TextView
    private lateinit var rowHistory0: View
    private lateinit var tvHistoryDir0: TextView
    private lateinit var tvHistoryPreview0: TextView
    private lateinit var tvHistoryLen0: TextView
    private lateinit var tvHistoryTime0: TextView
    private lateinit var dividerHistory01: View
    private lateinit var rowHistory1: View
    private lateinit var tvHistoryDir1: TextView
    private lateinit var tvHistoryPreview1: TextView
    private lateinit var tvHistoryLen1: TextView
    private lateinit var tvHistoryTime1: TextView

    // 底部悬浮磁吸 Dock
    private lateinit var btnPushClipboard: TactileActionButton
    private lateinit var btnDockScan: View
    private lateinit var btnDockSettings: View

    private lateinit var motionViews: List<MotionAware>

    private val handler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "CrossClip-UiIo").apply { isDaemon = true }
    }

    private var lastSnapshot: SyncForegroundService.ServiceSnapshot? = null
    private var displayedHistory: List<SyncForegroundService.SyncHistoryItem> = emptyList()
    private var lastObservedHistoryId: Long = -1L
    private var historyBaselineInitialized: Boolean = false
    private var lastPulseTriggeredAtMs: Long = 0L
    private var privacyMasked: Boolean = false
    private var suppressAutoSyncCallback: Boolean = false

    @Volatile
    private var cachedShizukuState: ShizukuClipboardManager.State = ShizukuClipboardManager.State.NOT_RUNNING
    @Volatile
    private var cachedDaemonAliveOnly: Boolean = false

    private var refreshSpinAnimator: ObjectAnimator? = null
    private var activeBottomSheet: BottomSheetDialog? = null

    private val qrScanLauncher = registerForActivityResult(ScanContract()) { result ->
        val contents = result.contents?.trim()
        if (!contents.isNullOrEmpty()) {
            handlePairingUriString(contents, fromQr = true)
        }
    }

    private val cameraPermLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            launchQrScannerInternal()
        } else {
            AlertDialog.Builder(this)
                .setTitle("需要相机权限扫码")
                .setMessage("未授予相机权限无法扫描二维码。可前往系统设置开启权限，或使用「粘贴链接」导入配对。")
                .setPositiveButton("去开启权限") { _, _ ->
                    try {
                        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                    } catch (_: Exception) {}
                }
                .setNeutralButton("改用粘贴链接") { _, _ -> showManualPasteDialog() }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    private val notifPermLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { _ -> }

    private val serviceStateListener = SyncForegroundService.StateListener { snapshot ->
        if (!isFinishing && !isDestroyed) {
            lastSnapshot = snapshot
            renderSnapshot(snapshot)
        }
    }

    private val shizukuPermissionListener = Shizuku.OnRequestPermissionResultListener { _, grantResult ->
        if (grantResult == PackageManager.PERMISSION_GRANTED) {
            ioExecutor.execute {
                ShizukuClipboardManager.onPermissionGranted()
                refreshShizukuStateAsync()
            }
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    Toast.makeText(this, "Shizuku 授权成功，后台实时监听已启用", Toast.LENGTH_LONG).show()
                }
            }
        } else {
            refreshShizukuStateAsync()
        }
    }

    private val shizukuBinderReceivedListener = Shizuku.OnBinderReceivedListener {
        refreshShizukuStateAsync()
    }

    private val shizukuBinderDeadListener = Shizuku.OnBinderDeadListener {
        refreshShizukuStateAsync()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        configureSystemBars()

        try {
            Shizuku.addRequestPermissionResultListener(shizukuPermissionListener)
            Shizuku.addBinderReceivedListenerSticky(shizukuBinderReceivedListener)
            Shizuku.addBinderDeadListener(shizukuBinderDeadListener)
        } catch (_: Throwable) {}

        ShizukuClipboardManager.init(applicationContext)
        DebugLogger.init(applicationContext)
        DebugLogger.log("APP_LIFECYCLE", "MainActivity.onCreate v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")

        initViews()
        applyHideFromRecentsPreference()
        startSyncService()
        SyncForegroundService.addStateListener(serviceStateListener)
        refreshShizukuStateAsync()
        requestNotificationPermissionIfNeeded()
        promptMiuiKeepAliveIfNeeded()
        handleIncomingIntent(intent)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        motionViews.forEach { it.startMotion() }
        applyHideFromRecentsPreference()
        refreshShizukuStateAsync()
        SyncForegroundService.instance?.let { svc ->
            val snap = svc.getSnapshot()
            lastSnapshot = snap
            renderSnapshot(snap)
            if (snap.isPaired && snap.connectionState == 0) {
                svc.triggerFastReconnect("MainActivity.onResume")
            }
        }
    }

    override fun onPause() {
        motionViews.forEach { it.stopMotion() }
        refreshSpinAnimator?.cancel()
        super.onPause()
    }

    override fun onStop() {
        motionViews.forEach { it.stopMotion() }
        super.onStop()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        moveTaskToBack(true)
    }

    override fun onDestroy() {
        motionViews.forEach { it.stopMotion() }
        refreshSpinAnimator?.cancel()
        activeBottomSheet?.dismiss()
        activeBottomSheet = null
        handler.removeCallbacksAndMessages(null)
        SyncForegroundService.removeStateListener(serviceStateListener)
        try {
            Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
            Shizuku.removeBinderReceivedListener(shizukuBinderReceivedListener)
            Shizuku.removeBinderDeadListener(shizukuBinderDeadListener)
        } catch (_: Throwable) {}
        ioExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun configureSystemBars() {
        val isNight = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val bgColor = ContextCompat.getColor(this, R.color.bg_color)
        window.statusBarColor = bgColor
        window.navigationBarColor = bgColor
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.isAppearanceLightStatusBars = !isNight
        controller.isAppearanceLightNavigationBars = !isNight
    }

    private fun initViews() {
        statusPill = findViewById(R.id.status_pill)
        heroCard = findViewById(R.id.hero_card)
        llDeviceIdentity = findViewById(R.id.ll_device_identity)
        tvDeviceName = findViewById(R.id.tv_device_name)
        tvDeviceMeta = findViewById(R.id.tv_device_meta)
        btnRefreshScan = findViewById(R.id.btn_refresh_scan)
        ivRefreshIcon = findViewById(R.id.iv_refresh_icon)
        syncBridgeView = findViewById(R.id.sync_bridge_view)
        llHeroConnectedFooter = findViewById(R.id.ll_hero_connected_footer)
        tvHeroBackupStatus = findViewById(R.id.tv_hero_backup_status)
        btnChannelDetail = findViewById(R.id.btn_channel_detail)
        btnDisconnectPc = findViewById(R.id.btn_disconnect_pc)
        llHeroPairingFooter = findViewById(R.id.ll_hero_pairing_footer)
        btnScanQr = findViewById(R.id.btn_scan_qr)
        btnPastePairingUri = findViewById(R.id.btn_paste_pairing_uri)

        cardBentoAutoSync = findViewById(R.id.card_bento_autosync)
        switchAutoSync = findViewById(R.id.switch_auto_sync)
        tvAutoSyncSub = findViewById(R.id.tv_autosync_sub)
        cardBentoDaemon = findViewById(R.id.card_bento_daemon)
        tvDaemonBadge = findViewById(R.id.tv_daemon_badge)
        tvDaemonAction = findViewById(R.id.tv_daemon_action)

        btnTogglePrivacy = findViewById(R.id.btn_toggle_privacy)
        ivPrivacyIcon = findViewById(R.id.iv_privacy_icon)
        tvHistoryEmpty = findViewById(R.id.tv_history_empty)
        rowHistory0 = findViewById(R.id.row_history_0)
        tvHistoryDir0 = findViewById(R.id.tv_history_dir_0)
        tvHistoryPreview0 = findViewById(R.id.tv_history_preview_0)
        tvHistoryLen0 = findViewById(R.id.tv_history_len_0)
        tvHistoryTime0 = findViewById(R.id.tv_history_time_0)
        dividerHistory01 = findViewById(R.id.divider_history_01)
        rowHistory1 = findViewById(R.id.row_history_1)
        tvHistoryDir1 = findViewById(R.id.tv_history_dir_1)
        tvHistoryPreview1 = findViewById(R.id.tv_history_preview_1)
        tvHistoryLen1 = findViewById(R.id.tv_history_len_1)
        tvHistoryTime1 = findViewById(R.id.tv_history_time_1)

        btnPushClipboard = findViewById(R.id.btn_push_clipboard)
        btnDockScan = findViewById(R.id.btn_dock_scan)
        btnDockSettings = findViewById(R.id.btn_dock_settings)

        motionViews = listOf(statusPill, heroCard, syncBridgeView, btnPushClipboard)

        applySwitchStyle(switchAutoSync)

        val sp = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val initialAuto = sp.getBoolean("auto_sync", true)
        privacyMasked = sp.getBoolean("privacy_mask", false)
        suppressAutoSyncCallback = true
        switchAutoSync.isChecked = initialAuto
        suppressAutoSyncCallback = false
        updateAutoSyncSubLabel(initialAuto)
        updatePrivacyIcon()

        val openChannelDetail = View.OnClickListener { showChannelDetailsSheet() }
        statusPill.setOnClickListener(openChannelDetail)
        llDeviceIdentity.setOnClickListener(openChannelDetail)
        btnChannelDetail.setOnClickListener(openChannelDetail)

        btnRefreshScan.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            animateRefreshIcon()
            val svc = SyncForegroundService.instance
            if (svc != null) {
                svc.triggerRescan()
            } else {
                startSyncService()
            }
        }

        btnDisconnectPc.setOnClickListener {
            SyncForegroundService.instance?.disconnectCurrentPc()
            Toast.makeText(this, "已断开连接", Toast.LENGTH_SHORT).show()
        }

        btnScanQr.setOnClickListener { launchQrScanner() }
        btnPastePairingUri.setOnClickListener { readClipboardAndPastePairingAsync() }

        cardBentoAutoSync.setOnClickListener {
            switchAutoSync.isChecked = !switchAutoSync.isChecked
        }

        switchAutoSync.setOnCheckedChangeListener { _, isChecked ->
            if (suppressAutoSyncCallback) return@setOnCheckedChangeListener
            updateAutoSyncSubLabel(isChecked)
            val svc = SyncForegroundService.instance
            if (svc != null) {
                svc.setAutoSyncEnabled(isChecked)
            } else {
                getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit().putBoolean("auto_sync", isChecked).apply()
                startSyncService()
            }
        }

        cardBentoDaemon.setOnClickListener { onDaemonTileClicked() }

        btnTogglePrivacy.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            privacyMasked = !privacyMasked
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putBoolean("privacy_mask", privacyMasked).apply()
            updatePrivacyIcon()
            renderRecentHistory(lastSnapshot?.recentHistory ?: displayedHistory)
        }

        rowHistory0.setOnClickListener {
            displayedHistory.getOrNull(0)?.let { showHistoryDetailSheet(it) }
        }
        rowHistory1.setOnClickListener {
            displayedHistory.getOrNull(1)?.let { showHistoryDetailSheet(it) }
        }

        btnPushClipboard.setOnClickListener { onPushClipboardClicked() }

        btnDockScan.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            launchQrScanner()
        }

        btnDockSettings.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            showSettingsSheet()
        }
    }

    private fun applySwitchStyle(switchView: SwitchCompat) {
        val checkedColor = ContextCompat.getColor(this, R.color.accent)
        val uncheckedColor = ContextCompat.getColor(this, R.color.switch_track_off)
        val thumbColor = ContextCompat.getColor(this, R.color.switch_thumb)
        switchView.trackTintList = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(checkedColor, uncheckedColor)
        )
        switchView.thumbTintList = ColorStateList.valueOf(thumbColor)
    }

    private fun animateRefreshIcon() {
        if (MotionPolicy.isReducedMotion(this)) return
        refreshSpinAnimator?.cancel()
        val startRot = ivRefreshIcon.rotation % 360f
        refreshSpinAnimator = ObjectAnimator.ofFloat(ivRefreshIcon, View.ROTATION, startRot, startRot + 360f).apply {
            duration = 520L
            interpolator = DecelerateInterpolator(1.6f)
            start()
        }
    }

    private fun onPushClipboardClicked() {
        val svc = SyncForegroundService.instance
        if (svc == null) {
            btnPushClipboard.showFailure("服务未就绪")
            startSyncService()
            return
        }
        val snap = lastSnapshot ?: svc.getSnapshot()
        if (!snap.isPaired) {
            btnPushClipboard.showFailure("未配对")
            return
        }
        btnPushClipboard.setSending()
        svc.sendCurrentClipboardManual { success, message ->
            if (isFinishing || isDestroyed) return@sendCurrentClipboardManual
            if (success) {
                btnPushClipboard.showSuccess("✓ 已送达")
                triggerBridgePulseDedup(incoming = false)
            } else {
                btnPushClipboard.showFailure(message)
            }
        }
    }

    private fun renderSnapshot(snap: SyncForegroundService.ServiceSnapshot) {
        // 同步自动开关状态（避免触发二次回调）
        if (switchAutoSync.isChecked != snap.autoSync) {
            suppressAutoSyncCallback = true
            switchAutoSync.isChecked = snap.autoSync
            suppressAutoSyncCallback = false
        }
        updateAutoSyncSubLabel(snap.autoSync)

        val colorSuccess = ContextCompat.getColor(this, R.color.success_color)
        val colorSuccessBg = ContextCompat.getColor(this, R.color.success_bg)
        val colorSuccessStroke = ContextCompat.getColor(this, R.color.success_stroke)
        val colorRemote = ContextCompat.getColor(this, R.color.remote_color)
        val colorRemoteBg = ContextCompat.getColor(this, R.color.remote_bg)
        val colorRemoteStroke = ContextCompat.getColor(this, R.color.remote_stroke)
        val colorWarn = ContextCompat.getColor(this, R.color.warning_color)
        val colorWarnBg = ContextCompat.getColor(this, R.color.warning_bg)
        val colorWarnStroke = ContextCompat.getColor(this, R.color.warning_stroke)
        val colorDanger = ContextCompat.getColor(this, R.color.danger_color)
        val colorDangerBg = ContextCompat.getColor(this, R.color.danger_bg)
        val colorDangerStroke = ContextCompat.getColor(this, R.color.danger_stroke)
        val colorMuted = ContextCompat.getColor(this, R.color.text_muted)
        val colorSecondary = ContextCompat.getColor(this, R.color.text_secondary)
        val colorRecessed = ContextCompat.getColor(this, R.color.surface_recessed)
        val colorCardStroke = ContextCompat.getColor(this, R.color.card_stroke)

        if (!snap.isPaired) {
            statusPill.setStatus("未配对", colorMuted, colorSecondary, colorRecessed, colorCardStroke, pulsing = false)
            heroCard.setBorderMode(AnimatedBorderHeroView.BorderMode.IDLE)
            syncBridgeView.setBridgeState(SyncBridgePulseView.BridgeState.DISCONNECTED, colorMuted, "未配对")
            tvDeviceName.text = getString(R.string.device_unpaired_title)
            tvDeviceMeta.text = getString(R.string.device_unpaired_hint)
            llHeroConnectedFooter.visibility = View.GONE
            llHeroPairingFooter.visibility = View.VISIBLE
        } else {
            tvDeviceName.text = snap.pcName
            val hostPart = snap.activeHost.ifEmpty { snap.lastSavedPcIp.ifEmpty { "等待通道" } }
            val fpPart = snap.keyFingerprint.ifEmpty { "—" }
            tvDeviceMeta.text = "$hostPart · $fpPart"

            when (snap.connectionState) {
                1 -> {
                    val isRemote = snap.channelMode == "REMOTE"
                    val rttSuffix = if (snap.lastRttMs in 1..9999) " · ${snap.lastRttMs}ms" else ""
                    if (isRemote) {
                        statusPill.setStatus(
                            text = "公网$rttSuffix",
                            dotColor = colorRemote,
                            textColor = colorRemote,
                            bgColor = colorRemoteBg,
                            strokeColor = colorRemoteStroke,
                            pulsing = false
                        )
                        heroCard.setBorderMode(AnimatedBorderHeroView.BorderMode.REMOTE_ACTIVE)
                        syncBridgeView.setBridgeState(SyncBridgePulseView.BridgeState.REMOTE_CONNECTED, colorRemote, "AES-256")
                        tvHeroBackupStatus.text = if (snap.lanUnreachableInCurrentWifi) "Wi-Fi 隔离 · 走公网" else "公网加密同步中"
                    } else {
                        statusPill.setStatus(
                            text = "LAN$rttSuffix",
                            dotColor = colorSuccess,
                            textColor = colorSuccess,
                            bgColor = colorSuccessBg,
                            strokeColor = colorSuccessStroke,
                            pulsing = false
                        )
                        heroCard.setBorderMode(AnimatedBorderHeroView.BorderMode.LAN_ACTIVE)
                        syncBridgeView.setBridgeState(SyncBridgePulseView.BridgeState.LAN_CONNECTED, colorSuccess, "AES-256")
                        tvHeroBackupStatus.text = if (snap.remoteUrl.isNotEmpty()) "公网备援 已就绪" else "仅局域网"
                    }
                    llHeroConnectedFooter.visibility = View.VISIBLE
                    llHeroPairingFooter.visibility = View.GONE
                }
                -1 -> {
                    statusPill.setStatus("握手中", colorWarn, colorWarn, colorWarnBg, colorWarnStroke, pulsing = true)
                    heroCard.setBorderMode(AnimatedBorderHeroView.BorderMode.HANDSHAKING)
                    syncBridgeView.setBridgeState(SyncBridgePulseView.BridgeState.HANDSHAKING, colorWarn, "握手中")
                    llHeroConnectedFooter.visibility = View.GONE
                    llHeroPairingFooter.visibility = View.VISIBLE
                }
                2 -> {
                    statusPill.setStatus("密钥失效", colorDanger, colorDanger, colorDangerBg, colorDangerStroke, pulsing = false)
                    heroCard.setBorderMode(AnimatedBorderHeroView.BorderMode.ERROR)
                    syncBridgeView.setBridgeState(SyncBridgePulseView.BridgeState.ERROR, colorDanger, "密钥失效")
                    llHeroConnectedFooter.visibility = View.GONE
                    llHeroPairingFooter.visibility = View.VISIBLE
                }
                3 -> {
                    statusPill.setStatus("已限流", colorDanger, colorDanger, colorDangerBg, colorDangerStroke, pulsing = false)
                    heroCard.setBorderMode(AnimatedBorderHeroView.BorderMode.ERROR)
                    syncBridgeView.setBridgeState(SyncBridgePulseView.BridgeState.ERROR, colorDanger, "已限流")
                    llHeroConnectedFooter.visibility = View.GONE
                    llHeroPairingFooter.visibility = View.VISIBLE
                }
                else -> {
                    statusPill.setStatus("重连中", colorWarn, colorSecondary, colorRecessed, colorCardStroke, pulsing = true)
                    heroCard.setBorderMode(AnimatedBorderHeroView.BorderMode.IDLE)
                    syncBridgeView.setBridgeState(SyncBridgePulseView.BridgeState.DISCONNECTED, colorMuted, "等待上线")
                    llHeroConnectedFooter.visibility = View.GONE
                    llHeroPairingFooter.visibility = View.VISIBLE
                }
            }
        }

        // 更新右 Bento 守护状态（结合实时 daemonConnected 避免等待异步轮询）
        renderDaemonTile(snap.daemonConnected)

        // 触发新同步事件的连接桥光球脉冲
        val newest = snap.recentHistory.firstOrNull()
        if (!historyBaselineInitialized) {
            historyBaselineInitialized = true
            lastObservedHistoryId = newest?.id ?: -1L
        } else if (newest != null && newest.id != lastObservedHistoryId) {
            lastObservedHistoryId = newest.id
            if (System.currentTimeMillis() - newest.timestampMs <= 15_000L) {
                triggerBridgePulseDedup(incoming = newest.isIncoming)
            }
        }

        renderRecentHistory(snap.recentHistory)
    }

    private fun renderRecentHistory(items: List<SyncForegroundService.SyncHistoryItem>) {
        val topTwo = items.take(2)
        displayedHistory = topTwo

        if (topTwo.isEmpty()) {
            tvHistoryEmpty.visibility = View.VISIBLE
            rowHistory0.visibility = View.GONE
            dividerHistory01.visibility = View.GONE
            rowHistory1.visibility = View.GONE
            return
        }

        tvHistoryEmpty.visibility = View.GONE
        bindHistoryRow(
            item = topTwo[0],
            row = rowHistory0,
            tvDir = tvHistoryDir0,
            tvPreview = tvHistoryPreview0,
            tvLen = tvHistoryLen0,
            tvTime = tvHistoryTime0
        )

        if (topTwo.size >= 2) {
            dividerHistory01.visibility = View.VISIBLE
            bindHistoryRow(
                item = topTwo[1],
                row = rowHistory1,
                tvDir = tvHistoryDir1,
                tvPreview = tvHistoryPreview1,
                tvLen = tvHistoryLen1,
                tvTime = tvHistoryTime1
            )
        } else {
            dividerHistory01.visibility = View.GONE
            rowHistory1.visibility = View.GONE
        }
    }

    private fun bindHistoryRow(
        item: SyncForegroundService.SyncHistoryItem,
        row: View,
        tvDir: TextView,
        tvPreview: TextView,
        tvLen: TextView,
        tvTime: TextView
    ) {
        row.visibility = View.VISIBLE
        if (item.isIncoming) {
            tvDir.text = "↙"
            tvDir.setTextColor(ContextCompat.getColor(this, R.color.success_color))
        } else {
            tvDir.text = "↗"
            tvDir.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
        }
        tvPreview.text = if (privacyMasked) {
            "••••••••"
        } else {
            item.preview.ifBlank { "(空白文本)" }
        }
        tvLen.text = formatCharLength(item.totalLength)
        tvTime.text = formatRelativeTime(item.timestampMs)
    }

    private fun updateAutoSyncSubLabel(enabled: Boolean) {
        tvAutoSyncSub.text = getString(if (enabled) R.string.bento_auto_sync_on else R.string.bento_auto_sync_off)
    }

    private fun updatePrivacyIcon() {
        ivPrivacyIcon.setImageResource(if (privacyMasked) R.drawable.ic_eye_off else R.drawable.ic_eye_open)
    }

    /** 严禁在主线程调用 ShizukuClipboardManager.getState() / isDaemonAliveOnly() */
    private fun refreshShizukuStateAsync() {
        if (isFinishing || isDestroyed) return
        ioExecutor.execute {
            val state = try {
                ShizukuClipboardManager.getState()
            } catch (_: Throwable) {
                ShizukuClipboardManager.State.NOT_RUNNING
            }
            val daemonOnly = try {
                if (state == ShizukuClipboardManager.State.READY) {
                    ShizukuClipboardManager.isDaemonAliveOnly()
                } else {
                    false
                }
            } catch (_: Throwable) {
                false
            }
            cachedShizukuState = state
            cachedDaemonAliveOnly = daemonOnly
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    renderDaemonTile(lastSnapshot?.daemonConnected == true)
                }
            }
        }
    }

    private fun renderDaemonTile(snapshotDaemonConnected: Boolean) {
        when {
            cachedShizukuState == ShizukuClipboardManager.State.READY && !cachedDaemonAliveOnly -> {
                tvDaemonBadge.text = "已授权"
                tvDaemonBadge.setBackgroundResource(R.drawable.bg_pill_success)
                tvDaemonBadge.setTextColor(ContextCompat.getColor(this, R.color.success_color))
                tvDaemonAction.text = "点击自检"
            }
            cachedDaemonAliveOnly || snapshotDaemonConnected -> {
                tvDaemonBadge.text = "后台运行中"
                tvDaemonBadge.setBackgroundResource(R.drawable.bg_pill_success)
                tvDaemonBadge.setTextColor(ContextCompat.getColor(this, R.color.success_color))
                tvDaemonAction.text = "点击自检"
            }
            cachedShizukuState == ShizukuClipboardManager.State.UNAUTHORIZED -> {
                tvDaemonBadge.text = "待授权"
                tvDaemonBadge.setBackgroundResource(R.drawable.bg_pill_warning)
                tvDaemonBadge.setTextColor(ContextCompat.getColor(this, R.color.warning_color))
                tvDaemonAction.text = "去授权"
            }
            else -> {
                tvDaemonBadge.text = "未激活"
                tvDaemonBadge.setBackgroundResource(R.drawable.bg_pill_muted)
                tvDaemonBadge.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
                tvDaemonAction.text = "打开应用"
            }
        }
    }

    private fun onDaemonTileClicked() {
        val effectiveReady = cachedShizukuState == ShizukuClipboardManager.State.READY ||
            lastSnapshot?.daemonConnected == true
        when {
            effectiveReady -> runShizukuSelfTestDialog()
            cachedShizukuState == ShizukuClipboardManager.State.UNAUTHORIZED -> {
                ShizukuClipboardManager.requestPermission()
            }
            else -> openShizukuApp()
        }
    }

    private fun openShizukuApp() {
        try {
            val launchIntent = packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
            if (launchIntent != null) {
                startActivity(launchIntent)
            } else {
                Toast.makeText(this, "未检测到 Shizuku 应用，请先安装并启动一次", Toast.LENGTH_LONG).show()
            }
        } catch (_: Exception) {
            Toast.makeText(this, "未检测到 Shizuku，当前使用标准模式", Toast.LENGTH_SHORT).show()
        }
    }

    private fun runShizukuSelfTestDialog() {
        Toast.makeText(this, "正在自检剪贴板守护链路…", Toast.LENGTH_SHORT).show()
        ioExecutor.execute {
            SyncForegroundService.instance?.setSelfTestWriteMode(true)
            val result = try {
                ShizukuClipboardManager.debugFullSelfTest()
            } catch (t: Throwable) {
                "自检异常: ${t.javaClass.simpleName}: ${t.message}"
            } finally {
                SyncForegroundService.instance?.setSelfTestWriteMode(false)
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                AlertDialog.Builder(this)
                    .setTitle("Shizuku 链路自检报告")
                    .setMessage(result)
                    .setPositiveButton("确定", null)
                    .setNeutralButton("查看日志") { _, _ -> showLogsDialog() }
                    .show()
            }
        }
    }

    // ==================== BottomSheet 弹窗体系 ====================

    private fun createStyledBottomSheet(layoutResId: Int): Pair<BottomSheetDialog, View> {
        activeBottomSheet?.dismiss()
        val dialog = BottomSheetDialog(this, R.style.ThemeOverlay_CrossClip_BottomSheetDialog)
        val view = layoutInflater.inflate(layoutResId, null)
        dialog.setContentView(view)
        dialog.setOnShowListener {
            val sheet = dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
            if (sheet != null) {
                sheet.setBackgroundResource(R.drawable.bg_bottom_sheet)
                val behavior = BottomSheetBehavior.from(sheet)
                behavior.skipCollapsed = true
                behavior.state = BottomSheetBehavior.STATE_EXPANDED
            }
        }
        dialog.setOnDismissListener {
            if (activeBottomSheet === dialog) activeBottomSheet = null
        }
        activeBottomSheet = dialog
        return dialog to view
    }

    private fun showHistoryDetailSheet(item: SyncForegroundService.SyncHistoryItem) {
        val (dialog, view) = createStyledBottomSheet(R.layout.sheet_history_detail)

        val tvDirection = view.findViewById<TextView>(R.id.tv_detail_direction)
        val tvLength = view.findViewById<TextView>(R.id.tv_detail_length)
        val tvTime = view.findViewById<TextView>(R.id.tv_detail_time)
        val scrollContent = view.findViewById<NestedScrollView>(R.id.scroll_detail_content)
        val tvContent = view.findViewById<TextView>(R.id.tv_detail_content)
        val tvTruncated = view.findViewById<TextView>(R.id.tv_detail_truncated_note)
        val llActions = view.findViewById<View>(R.id.ll_detail_actions)
        val btnCopy = view.findViewById<Button>(R.id.btn_detail_copy)
        val btnResend = view.findViewById<Button>(R.id.btn_detail_resend)
        val btnCloseOnly = view.findViewById<Button>(R.id.btn_detail_close_only)

        if (item.isIncoming) {
            tvDirection.text = "↙ 来自电脑"
            tvDirection.setBackgroundResource(R.drawable.bg_pill_success)
            tvDirection.setTextColor(ContextCompat.getColor(this, R.color.success_color))
        } else {
            tvDirection.text = "↗ 发往电脑"
            tvDirection.setBackgroundResource(R.drawable.bg_pill_remote)
            tvDirection.setTextColor(ContextCompat.getColor(this, R.color.remote_color))
        }

        tvLength.text = "${item.totalLength} 字"
        val timeStr = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(item.timestampMs))
        tvTime.text = "$timeStr · ${formatRelativeTime(item.timestampMs)}"

        val fullText = item.fullText
        val displayBody = fullText ?: item.preview
        tvContent.text = displayBody

        // 安全限高：长文本固定 220dp 可滚，短文本自适应不留多余空白
        val lineBreakCount = displayBody.count { it == '\n' }
        val scrollLp = scrollContent.layoutParams
        scrollLp.height = if (displayBody.length > 180 || lineBreakCount >= 6) {
            dpToPx(220)
        } else {
            ViewGroup.LayoutParams.WRAP_CONTENT
        }
        scrollContent.layoutParams = scrollLp

        if (fullText != null) {
            tvTruncated.visibility = View.GONE
            llActions.visibility = View.VISIBLE
            btnCloseOnly.visibility = View.GONE

            btnCopy.setOnClickListener {
                // 先登记回环抑制，避免本机复制再次推回电脑
                SyncForegroundService.instance?.suppressNextSyncForText(fullText)
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("CrossClip", fullText))
                Toast.makeText(this, "已复制到本机剪贴板", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
            }

            btnResend.setOnClickListener {
                val svc = SyncForegroundService.instance
                if (svc == null) {
                    Toast.makeText(this, "后台服务未就绪", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                btnResend.isEnabled = false
                btnResend.text = "发送中…"
                svc.resendHistoryItem(item) { ok, msg ->
                    if (isFinishing || isDestroyed) return@resendHistoryItem
                    if (ok) {
                        triggerBridgePulseDedup(incoming = false)
                        Toast.makeText(this, "已重新发送至电脑", Toast.LENGTH_SHORT).show()
                        dialog.dismiss()
                    } else {
                        btnResend.isEnabled = true
                        btnResend.text = "重新发送至电脑"
                        Toast.makeText(this, msg.ifBlank { "发送失败" }, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        } else {
            tvTruncated.visibility = View.VISIBLE
            llActions.visibility = View.GONE
            btnCloseOnly.visibility = View.VISIBLE
            btnCloseOnly.setOnClickListener { dialog.dismiss() }
        }

        dialog.show()
    }

    private fun showChannelDetailsSheet() {
        val snap = lastSnapshot ?: SyncForegroundService.instance?.getSnapshot()
        if (snap == null || !snap.isPaired) {
            launchQrScanner()
            return
        }

        val (dialog, view) = createStyledBottomSheet(R.layout.sheet_channel_detail)
        val tvBody = view.findViewById<TextView>(R.id.tv_channel_detail_body)
        val btnRescan = view.findViewById<Button>(R.id.btn_channel_rescan)
        val btnUnpair = view.findViewById<Button>(R.id.btn_channel_unpair)

        val modeDesc = when {
            snap.connectionState != 1 -> "未连接"
            snap.channelMode == "REMOTE" -> "公网加密 (HTTPS + HKDF + AES-256-GCM)"
            else -> "局域网直连 (HKDF + AES-256-GCM)"
        }
        val rttText = if (snap.lastRttMs > 0) "${snap.lastRttMs} ms" else "—"
        val lanList = if (snap.knownLanIps.isEmpty()) "无" else snap.knownLanIps.joinToString(", ")
        val storageDesc = if (snap.secureStorageReady) "Android Keystore 硬件加密" else "内存态（Keystore 不可用）"
        val shizukuDesc = when {
            snap.daemonConnected && !cachedDaemonAliveOnly -> "已授权（双通道就绪）"
            snap.daemonConnected && cachedDaemonAliveOnly -> "后台守护运行中"
            cachedShizukuState == ShizukuClipboardManager.State.READY -> "已授权（Binder 通道）"
            cachedShizukuState == ShizukuClipboardManager.State.UNAUTHORIZED -> "待授权"
            else -> "未激活（标准模式）"
        }

        tvBody.text = buildString {
            append("目标电脑：").append(snap.pcName).append('\n')
            append("当前通道：").append(modeDesc).append('\n')
            append("实时延迟：").append(rttText).append('\n')
            append("活动地址：").append(snap.activeHost.ifEmpty { "无" }).append('\n')
            append("已知内网：").append(lanList).append('\n')
            append("公网域名：").append(snap.remoteUrl.ifEmpty { "未配置" }).append('\n')
            append("密钥指纹：").append(snap.keyFingerprint).append('\n')
            append("密钥存储：").append(storageDesc).append('\n')
            append("Shizuku 授权：").append(shizukuDesc).append('\n')
            append("最近事件：").append(snap.lastSyncEvent)
        }

        btnRescan.setOnClickListener {
            dialog.dismiss()
            launchQrScanner()
        }

        btnUnpair.setOnClickListener {
            dialog.dismiss()
            confirmUnpairPc()
        }

        dialog.show()
    }

    private fun showSettingsSheet() {
        val (dialog, view) = createStyledBottomSheet(R.layout.sheet_settings)

        val tvVersion = view.findViewById<TextView>(R.id.tv_sheet_version)
        val etRemoteUrl = view.findViewById<EditText>(R.id.et_remote_url)
        val btnSaveRemote = view.findViewById<Button>(R.id.btn_save_remote_url)
        val btnSheetRescan = view.findViewById<Button>(R.id.btn_sheet_rescan)
        val btnSheetPasteUri = view.findViewById<Button>(R.id.btn_sheet_paste_uri)
        val btnSheetUnpair = view.findViewById<Button>(R.id.btn_sheet_unpair)

        val rowBattery = view.findViewById<View>(R.id.row_battery_perm)
        val rowAutostart = view.findViewById<View>(R.id.row_autostart_perm)
        val rowClipboard = view.findViewById<View>(R.id.row_clipboard_perm)
        val rowLockGuide = view.findViewById<View>(R.id.row_lock_task_guide)
        val rowSilenceNotif = view.findViewById<View>(R.id.row_silence_notification)
        val switchHideRecents = view.findViewById<SwitchCompat>(R.id.switch_hide_recents)

        val tvShizukuStatus = view.findViewById<TextView>(R.id.tv_sheet_shizuku_status)
        val btnShizukuTest = view.findViewById<Button>(R.id.btn_sheet_shizuku_test)
        val btnShizukuAction = view.findViewById<Button>(R.id.btn_sheet_shizuku_action)
        val tvShizukuReport = view.findViewById<TextView>(R.id.tv_sheet_shizuku_report)

        val tvLogPath = view.findViewById<TextView>(R.id.tv_sheet_log_path)
        val btnViewLogs = view.findViewById<Button>(R.id.btn_sheet_view_logs)
        val btnCopyLogs = view.findViewById<Button>(R.id.btn_sheet_copy_logs)
        val btnExportLogs = view.findViewById<Button>(R.id.btn_sheet_export_logs)
        val btnClearLogs = view.findViewById<Button>(R.id.btn_sheet_clear_logs)

        tvVersion.text = "v${BuildConfig.VERSION_NAME}"
        tvLogPath.text = DebugLogger.getLogFilePath()

        val snap = lastSnapshot ?: SyncForegroundService.instance?.getSnapshot()
        if (!snap?.remoteUrl.isNullOrEmpty()) {
            etRemoteUrl.setText(snap?.remoteUrl)
        }

        // 公网域名保存（严格校验 HTTPS）
        btnSaveRemote.setOnClickListener {
            val rawAddr = etRemoteUrl.text.toString().trim()
            val service = SyncForegroundService.instance
            if (service == null) {
                Toast.makeText(this, "后台服务未就绪", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (rawAddr.isNotEmpty() && HttpUploader.normalizeRemoteHttpsUrl(rawAddr).isEmpty()) {
                Toast.makeText(this, "公网穿透地址必须为 HTTPS 域名（禁止明文 HTTP）", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            val saved = service.saveRemoteUrl(rawAddr)
            if (saved.isEmpty()) {
                Toast.makeText(this, "已清空公网地址，仅走局域网通道", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "公网地址已保存，正在重连…", Toast.LENGTH_SHORT).show()
                service.triggerRescan()
            }
            dialog.dismiss()
        }

        btnSheetRescan.setOnClickListener {
            dialog.dismiss()
            launchQrScanner()
        }

        btnSheetPasteUri.setOnClickListener {
            dialog.dismiss()
            readClipboardAndPastePairingAsync()
        }

        btnSheetUnpair.setOnClickListener {
            dialog.dismiss()
            confirmUnpairPc()
        }

        // 后台保活与系统权限
        rowBattery.setOnClickListener { PermissionHelper.openBatteryKeepAliveSettings(this) }
        rowAutostart.setOnClickListener { PermissionHelper.openAutoStartPermissionSetting(this) }
        rowClipboard.setOnClickListener { PermissionHelper.openClipboardPermissionSetting(this) }
        rowLockGuide.setOnClickListener { showLockTaskGuideDialog() }
        rowSilenceNotif.setOnClickListener { openSilenceNotificationSettings() }

        applySwitchStyle(switchHideRecents)
        val sp = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        switchHideRecents.isChecked = sp.getBoolean("hide_recents", false)
        switchHideRecents.setOnCheckedChangeListener { _, isChecked ->
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putBoolean("hide_recents", isChecked).apply()
            applyHideFromRecentsPreference()
            Toast.makeText(
                this,
                if (isChecked) "已开启最近任务隐藏" else "已关闭最近任务隐藏",
                Toast.LENGTH_SHORT
            ).show()
        }

        // Shizuku 守护诊断
        val effectiveReady = cachedShizukuState == ShizukuClipboardManager.State.READY ||
            snap?.daemonConnected == true
        when {
            effectiveReady -> {
                tvShizukuStatus.text = if (cachedDaemonAliveOnly) "后台运行中" else "已授权"
                tvShizukuStatus.setTextColor(ContextCompat.getColor(this, R.color.success_color))
                btnShizukuAction.text = "打开 Shizuku"
            }
            cachedShizukuState == ShizukuClipboardManager.State.UNAUTHORIZED -> {
                tvShizukuStatus.text = "待授权"
                tvShizukuStatus.setTextColor(ContextCompat.getColor(this, R.color.warning_color))
                btnShizukuAction.text = "请求授权"
            }
            else -> {
                tvShizukuStatus.text = "未激活"
                tvShizukuStatus.setTextColor(ContextCompat.getColor(this, R.color.text_muted))
                btnShizukuAction.text = "打开 Shizuku"
            }
        }

        btnShizukuTest.setOnClickListener {
            tvShizukuReport.visibility = View.VISIBLE
            tvShizukuReport.text = "正在执行底层剪贴板读写与回读自检…"
            btnShizukuTest.isEnabled = false
            ioExecutor.execute {
                SyncForegroundService.instance?.setSelfTestWriteMode(true)
                val report = try {
                    ShizukuClipboardManager.debugFullSelfTest()
                } catch (t: Throwable) {
                    "自检异常: ${t.javaClass.simpleName}: ${t.message}"
                } finally {
                    SyncForegroundService.instance?.setSelfTestWriteMode(false)
                }
                runOnUiThread {
                    if (!isFinishing && !isDestroyed && dialog.isShowing) {
                        btnShizukuTest.isEnabled = true
                        tvShizukuReport.text = report
                    }
                }
            }
        }

        btnShizukuAction.setOnClickListener {
            if (cachedShizukuState == ShizukuClipboardManager.State.UNAUTHORIZED) {
                ShizukuClipboardManager.requestPermission()
            } else {
                openShizukuApp()
            }
        }

        // 运行日志工具
        btnViewLogs.setOnClickListener { showLogsDialog() }
        btnCopyLogs.setOnClickListener { copyLogsSafely() }
        btnExportLogs.setOnClickListener { DebugLogger.shareLogFile(this) }
        btnClearLogs.setOnClickListener {
            DebugLogger.clear()
            Toast.makeText(this, "日志已清空", Toast.LENGTH_SHORT).show()
        }

        dialog.show()
    }

    private fun confirmUnpairPc() {
        val snap = lastSnapshot ?: SyncForegroundService.instance?.getSnapshot()
        if (snap == null || !snap.isPaired) {
            Toast.makeText(this, "当前尚未配对电脑", Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("解除当前电脑配对？")
            .setMessage("将清除本地加密密钥并断开与 ${snap.pcName} 的连接，下次需重新扫码配对。")
            .setPositiveButton("解除配对") { _, _ ->
                SyncForegroundService.instance?.clearSavedHistory()
                Toast.makeText(this, "已清除本地密钥并解除配对", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ==================== 配对、扫码、权限与系统工具（100% 保留） ====================

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                val sp = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                if (!sp.getBoolean("notif_perm_asked_v2", false)) {
                    sp.edit().putBoolean("notif_perm_asked_v2", true).apply()
                    notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            }
        }
    }

    private fun handleIncomingIntent(incoming: Intent?) {
        if (incoming == null) return
        if (incoming.getBooleanExtra(SyncForegroundService.EXTRA_LAUNCH_QR_SCAN, false)) {
            incoming.removeExtra(SyncForegroundService.EXTRA_LAUNCH_QR_SCAN)
            launchQrScanner()
            return
        }
        val uriStr = incoming.dataString
        if (!uriStr.isNullOrBlank() && uriStr.startsWith("crossclip://pair?", ignoreCase = true)) {
            incoming.data = null
            val payload = PairingUriParser.parse(uriStr)
            if (payload != null) {
                confirmAndApplyPairing(payload)
            } else {
                Toast.makeText(this, "配对链接无效或不是 v2 格式", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun launchQrScanner() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            launchQrScannerInternal()
        } else {
            cameraPermLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun launchQrScannerInternal() {
        val options = ScanOptions().apply {
            setCaptureActivity(QrScanActivity::class.java)
            setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            setOrientationLocked(true)
            setBeepEnabled(false)
            setBarcodeImageEnabled(false)
            setPrompt("")
        }
        qrScanLauncher.launch(options)
    }

    /** 优先从内存读取系统剪贴板，若为空则切后台线程尝试特权通道读取，杜绝主线程 IPC 阻塞 */
    private fun readClipboardAndPastePairingAsync() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val directText = ShizukuClipboardManager.extractTextFromClipData(cm.primaryClip)
        if (!directText.isNullOrBlank()) {
            val parsed = PairingUriParser.parse(directText)
            if (parsed != null) {
                handlePairingUriString(directText, fromQr = false, clearClipboardAfter = true)
            } else {
                showManualPasteDialog()
            }
            return
        }
        ioExecutor.execute {
            val privilegedText = try {
                if (ShizukuClipboardManager.isReady()) ShizukuClipboardManager.readClipboard() else null
            } catch (_: Throwable) {
                null
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (!privilegedText.isNullOrBlank() && PairingUriParser.parse(privilegedText) != null) {
                    handlePairingUriString(privilegedText, fromQr = false, clearClipboardAfter = true)
                } else {
                    showManualPasteDialog()
                }
            }
        }
    }

    private fun handlePairingUriString(raw: String, fromQr: Boolean, clearClipboardAfter: Boolean = false) {
        val payload = PairingUriParser.parse(raw)
        if (payload == null) {
            val msg = if (fromQr) "未识别到有效的 CrossClip v2 配对二维码" else "未找到有效的 crossclip://pair 配对链接"
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            return
        }
        if (clearClipboardAfter) {
            clearSystemClipboardSafely()
        }
        val alreadyPaired = lastSnapshot?.isPaired == true
        if (!fromQr && alreadyPaired) {
            confirmAndApplyPairing(payload)
        } else {
            applyPairingNow(payload)
        }
    }

    private fun clearSystemClipboardSafely() {
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                cm.clearPrimaryClip()
            } else {
                cm.setPrimaryClip(ClipData.newPlainText("", ""))
            }
        } catch (_: Exception) {}
    }

    private fun confirmAndApplyPairing(payload: PairingPayload) {
        val fp = CryptoUtil.keyFingerprint(payload.secretKey)
        val lanInfo = payload.lanIps.firstOrNull() ?: "无"
        val remoteInfo = payload.remoteUrl.ifEmpty { "未配置" }
        val overwriteTip = if (lastSnapshot?.isPaired == true) "\n\n注意：此操作将覆盖当前已配对的电脑与密钥。" else ""
        AlertDialog.Builder(this)
            .setTitle("确认配对电脑")
            .setMessage("设备：${payload.deviceName}\n密钥指纹：$fp (256-bit)\n局域网：$lanInfo\n公网：$remoteInfo$overwriteTip")
            .setPositiveButton("立即连接") { _, _ -> applyPairingNow(payload) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun applyPairingNow(payload: PairingPayload, attempt: Int = 0) {
        if (isFinishing || isDestroyed) return
        val svc = SyncForegroundService.instance
        if (svc == null) {
            if (attempt >= 8) {
                Toast.makeText(this, "后台服务启动超时，请重试", Toast.LENGTH_SHORT).show()
                return
            }
            startSyncService()
            handler.postDelayed({ applyPairingNow(payload, attempt + 1) }, 400L)
            return
        }
        btnScanQr.isEnabled = false
        btnScanQr.text = "握手中…"
        svc.applyPairingPayload(payload) { success, code, name ->
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                btnScanQr.isEnabled = true
                btnScanQr.text = getString(R.string.action_scan_qr)
                when {
                    success -> Toast.makeText(this, "已加密连接至 ${name ?: payload.deviceName}", Toast.LENGTH_SHORT).show()
                    code == 403 -> Toast.makeText(this, "密钥不匹配，请扫描电脑最新配对二维码", Toast.LENGTH_LONG).show()
                    code == 429 -> Toast.makeText(this, "尝试频繁已限流锁定，请 5 分钟后重试", Toast.LENGTH_LONG).show()
                    else -> Toast.makeText(this, "配对已保存，等待电脑在线或通道就绪", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun showManualPasteDialog() {
        val input = EditText(this).apply {
            hint = "粘贴 crossclip://pair?v=2... 链接"
            minLines = 3
            setPadding(dpToPx(16), dpToPx(12), dpToPx(16), dpToPx(12))
        }
        AlertDialog.Builder(this)
            .setTitle("粘贴配对链接")
            .setView(input)
            .setPositiveButton("导入并连接") { _, _ ->
                handlePairingUriString(input.text.toString(), fromQr = false, clearClipboardAfter = false)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun openSilenceNotificationSettings() {
        // 严禁 stopForeground 降级服务，仅引导到系统渠道设置关闭视觉提示
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                val intent = Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).apply {
                    putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                    putExtra(Settings.EXTRA_CHANNEL_ID, SyncForegroundService.CHANNEL_ID)
                }
                startActivity(intent)
                Toast.makeText(this, "关闭该渠道显示即可隐藏图标，后台仍保持前台保活", Toast.LENGTH_LONG).show()
            } catch (_: Exception) {
                val appIntent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                    putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                }
                startActivity(appIntent)
            }
        } else {
            Toast.makeText(this, "请在系统通知管理中静音或隐藏本应用通知", Toast.LENGTH_SHORT).show()
        }
    }

    /** 复制日志前主动屏蔽本条文本同步哈希，防止运行日志被自动发往电脑 */
    private fun copyLogsSafely() {
        ioExecutor.execute {
            val allLogs = DebugLogger.readAll()
            SyncForegroundService.instance?.suppressNextSyncForText(allLogs)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("CrossClip Logs", allLogs))
                Toast.makeText(this, "已安全复制全量日志（仅本机，不同步）", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun showLogsDialog() {
        ioExecutor.execute {
            val tail = DebugLogger.readTail(200)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                AlertDialog.Builder(this)
                    .setTitle("CrossClip 运行日志（最新 200 行）")
                    .setMessage(tail)
                    .setPositiveButton("确定", null)
                    .setNegativeButton("安全复制") { _, _ -> copyLogsSafely() }
                    .setNeutralButton("导出文件") { _, _ -> DebugLogger.shareLogFile(this) }
                    .show()
            }
        }
    }

    private fun showLockTaskGuideDialog() {
        val guideMessage = "在系统多任务切换界面为 CrossClip 卡片加锁，可防止后台被系统误杀：\n\n" +
            "1. 小米、澎湃 OS (HyperOS / MIUI)：长按卡片点击锁头或向下拉动加锁。\n" +
            "2. OPPO、一加、真我 (ColorOS)：点击卡片右上角菜单选择锁定。\n" +
            "3. vivo、荣耀、华为：向下拉动卡片即可锁定。"
        AlertDialog.Builder(this)
            .setTitle("多任务卡片加锁指引")
            .setMessage(guideMessage)
            .setPositiveButton("知道了", null)
            .show()
    }

    private fun applyHideFromRecentsPreference() {
        val sp = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val hideRecents = sp.getBoolean("hide_recents", false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            am?.appTasks?.forEach { task ->
                try {
                    task.setExcludeFromRecents(hideRecents)
                } catch (_: Exception) {}
            }
        }
    }

    private fun promptMiuiKeepAliveIfNeeded() {
        val sp = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (sp.getBoolean("miui_keepalive_prompted", false)) return
        val manufacturer = Build.MANUFACTURER.lowercase(Locale.ROOT)
        if (!manufacturer.contains("xiaomi") && !manufacturer.contains("redmi")) return
        sp.edit().putBoolean("miui_keepalive_prompted", true).apply()

        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (powerManager.isIgnoringBatteryOptimizations(packageName)) return

        AlertDialog.Builder(this)
            .setTitle("开启后台无限制")
            .setMessage("建议将 CrossClip 省电策略设为无限制并开启自启动，确保息屏与跨网切换时秒级重连。")
            .setPositiveButton("前往设置") { _, _ -> PermissionHelper.openBatteryKeepAliveSettings(this) }
            .setNegativeButton("稍后", null)
            .show()
    }

    private fun startSyncService() {
        val intent = Intent(this, SyncForegroundService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    private fun formatCharLength(len: Int): String {
        return if (len > 999) {
            String.format(Locale.US, "%.1fk字", len / 1000.0)
        } else {
            "${len}字"
        }
    }

    private fun formatRelativeTime(timestampMs: Long): String {
        val diffSec = ((System.currentTimeMillis() - timestampMs) / 1000L).coerceAtLeast(0L)
        return when {
            diffSec < 60L -> "刚刚"
            diffSec < 3600L -> "${diffSec / 60L}m"
            diffSec < 86400L -> "${diffSec / 3600L}h"
            else -> "${diffSec / 86400L}d"
        }
    }

    private fun triggerBridgePulseDedup(incoming: Boolean) {
        val now = System.currentTimeMillis()
        if (now - lastPulseTriggeredAtMs < 450L) return
        lastPulseTriggeredAtMs = now
        syncBridgeView.triggerPulse(incoming = incoming)
        heroCard.triggerSyncFlash()
    }

    private fun dpToPx(dp: Int): Int = (dp * resources.displayMetrics.density).toInt()

    companion object {
        private const val PREFS_NAME = "cross_clip_config"
    }
}
