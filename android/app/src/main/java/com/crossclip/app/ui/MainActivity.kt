package com.crossclip.app.ui

import android.Manifest
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import com.crossclip.app.BuildConfig
import com.crossclip.app.R
import com.crossclip.app.crypto.CryptoUtil
import com.crossclip.app.network.HttpUploader
import com.crossclip.app.service.SyncForegroundService
import com.crossclip.app.shizuku.ShizukuClipboardManager
import com.crossclip.app.storage.PairingPayload
import com.crossclip.app.storage.PairingUriParser
import com.crossclip.app.util.DebugLogger
import com.crossclip.app.util.PermissionHelper
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import rikka.shizuku.Shizuku

class MainActivity : AppCompatActivity() {

    private lateinit var tvStatus: TextView
    private lateinit var tvChannelPill: TextView
    private lateinit var tvAppTitle: TextView
    private lateinit var tvVersionBadge: TextView
    private lateinit var tvDiscoveredDevice: TextView
    private lateinit var btnSwitchDevice: TextView
    private lateinit var llDeviceHeader: View
    private lateinit var btnRefreshScan: TextView

    private lateinit var llConnectedBar: LinearLayout
    private lateinit var tvConnectedSummary: TextView
    private lateinit var btnRescanQrInline: Button
    private lateinit var btnDisconnectPc: Button
    private lateinit var llPairingActions: LinearLayout
    private lateinit var btnScanQr: Button
    private lateinit var btnPastePairingUri: Button

    private lateinit var tvToggleManualIp: TextView
    private lateinit var llManualIpContainer: LinearLayout
    private lateinit var etManualIp: EditText
    private lateinit var btnApplyManualIp: Button

    private lateinit var switchAutoSync: SwitchCompat
    private lateinit var btnLockTaskGuide: Button
    private lateinit var switchHideRecents: SwitchCompat
    private lateinit var btnSilenceNotification: Button

    private lateinit var tvShizukuBadge: TextView
    private lateinit var tvShizukuDesc: TextView
    private lateinit var tvShizukuDebug: TextView
    private lateinit var btnShizukuAuth: Button
    private lateinit var cardManualSync: View
    private lateinit var btnTestSend: Button
    private lateinit var btnClipboardPerm: Button
    private lateinit var btnBatteryPerm: Button
    private lateinit var btnAutoStartPerm: Button
    private lateinit var llShizukuDebugContainer: LinearLayout
    private lateinit var tvCollapseDebug: TextView

    private lateinit var llKeepaliveHeader: View
    private lateinit var tvKeepaliveToggleArrow: TextView
    private lateinit var llKeepaliveContent: LinearLayout

    private lateinit var llLogsHeader: View
    private lateinit var tvLogsToggleArrow: TextView
    private lateinit var llLogsContent: LinearLayout
    private lateinit var tvLogFilePath: TextView
    private lateinit var btnViewLogs: Button
    private lateinit var btnCopyLogs: Button
    private lateinit var btnExportLogs: Button
    private lateinit var btnClearLogs: Button

    private val handler = Handler(Looper.getMainLooper())
    private val collapseDebugRunnable = Runnable {
        if (!isFinishing && !isDestroyed) {
            llShizukuDebugContainer.visibility = View.GONE
        }
    }
    private var lastSnapshot: SyncForegroundService.ServiceSnapshot? = null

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
                .setMessage("未授予相机权限无法扫描二维码。你可以前往系统设置开启权限，或直接在电脑端复制配对链接后点「粘贴配对链接」。")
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
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            updateShizukuUI()
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                ShizukuClipboardManager.onPermissionGranted()
                Toast.makeText(this, "特权已激活，已驻留独立 Shell 剪贴板守护进程", Toast.LENGTH_LONG).show()
            }
        }
    }

    private val shizukuBinderReceivedListener = Shizuku.OnBinderReceivedListener {
        runOnUiThread { if (!isFinishing && !isDestroyed) updateShizukuUI() }
    }

    private val shizukuBinderDeadListener = Shizuku.OnBinderDeadListener {
        runOnUiThread { if (!isFinishing && !isDestroyed) updateShizukuUI() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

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
        updateShizukuUI()
        runShizukuSelfTest()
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
        applyHideFromRecentsPreference()
        updateShizukuUI()
        SyncForegroundService.instance?.let { svc ->
            val snap = svc.getSnapshot()
            lastSnapshot = snap
            renderSnapshot(snap)
            if (snap.isPaired && snap.connectionState == 0) {
                svc.triggerFastReconnect("MainActivity.onResume")
            }
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                val sp = getSharedPreferences("cross_clip_config", Context.MODE_PRIVATE)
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

    private fun handlePairingUriString(raw: String, fromQr: Boolean, clearClipboardAfter: Boolean = false) {
        val payload = PairingUriParser.parse(raw)
        if (payload == null) {
            val msg = if (fromQr) "未识别到有效的 CrossClip v2 配对二维码" else "剪贴板中未找到有效的 crossclip://pair 配对链接"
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
        btnScanQr.text = "加密握手中..."
        svc.applyPairingPayload(payload) { success, code, name ->
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                btnScanQr.isEnabled = true
                btnScanQr.text = "扫码配对电脑"
                when {
                    success -> Toast.makeText(this, "已加密连接至 ${name ?: payload.deviceName}", Toast.LENGTH_SHORT).show()
                    code == 403 -> Toast.makeText(this, "密钥不匹配，请确认扫描了电脑最新的配对二维码", Toast.LENGTH_LONG).show()
                    code == 429 -> Toast.makeText(this, "尝试过于频繁已限流锁定，请 5 分钟后重试", Toast.LENGTH_LONG).show()
                    else -> Toast.makeText(this, "配对信息已保存，正在等待电脑在线或通道就绪", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun initViews() {
        tvAppTitle = findViewById(R.id.tv_app_title)
        tvVersionBadge = findViewById(R.id.tv_version_badge)
        tvVersionBadge.text = "v${BuildConfig.VERSION_NAME}"
        tvStatus = findViewById(R.id.tv_status)
        tvChannelPill = findViewById(R.id.tv_channel_pill)
        tvDiscoveredDevice = findViewById(R.id.tv_discovered_device)
        btnSwitchDevice = findViewById(R.id.btn_switch_device)
        llDeviceHeader = findViewById(R.id.ll_device_header)
        btnRefreshScan = findViewById(R.id.btn_refresh_scan)

        llConnectedBar = findViewById(R.id.ll_connected_bar)
        tvConnectedSummary = findViewById(R.id.tv_connected_summary)
        btnRescanQrInline = findViewById(R.id.btn_rescan_qr_inline)
        btnDisconnectPc = findViewById(R.id.btn_disconnect_pc)
        llPairingActions = findViewById(R.id.ll_pairing_actions)
        btnScanQr = findViewById(R.id.btn_scan_qr)
        btnPastePairingUri = findViewById(R.id.btn_paste_pairing_uri)

        tvToggleManualIp = findViewById(R.id.tv_toggle_manual_ip)
        llManualIpContainer = findViewById(R.id.ll_manual_ip_container)
        etManualIp = findViewById(R.id.et_manual_ip)
        btnApplyManualIp = findViewById(R.id.btn_apply_manual_ip)

        switchAutoSync = findViewById(R.id.switch_auto_sync)
        btnLockTaskGuide = findViewById(R.id.btn_lock_task_guide)
        switchHideRecents = findViewById(R.id.switch_hide_recents)
        btnSilenceNotification = findViewById(R.id.btn_silence_notification)

        tvShizukuBadge = findViewById(R.id.tv_shizuku_badge)
        tvShizukuDesc = findViewById(R.id.tv_shizuku_desc)
        tvShizukuDebug = findViewById(R.id.tv_shizuku_debug)
        btnShizukuAuth = findViewById(R.id.btn_shizuku_auth)
        cardManualSync = findViewById(R.id.card_manual_sync)
        btnTestSend = findViewById(R.id.btn_test_send)
        btnClipboardPerm = findViewById(R.id.btn_clipboard_perm)
        btnBatteryPerm = findViewById(R.id.btn_battery_perm)
        btnAutoStartPerm = findViewById(R.id.btn_autostart_perm)
        llShizukuDebugContainer = findViewById(R.id.ll_shizuku_debug_container)
        tvCollapseDebug = findViewById(R.id.tv_collapse_debug)

        llKeepaliveHeader = findViewById(R.id.ll_keepalive_header)
        tvKeepaliveToggleArrow = findViewById(R.id.tv_keepalive_toggle_arrow)
        llKeepaliveContent = findViewById(R.id.ll_keepalive_content)

        llLogsHeader = findViewById(R.id.ll_logs_header)
        tvLogsToggleArrow = findViewById(R.id.tv_logs_toggle_arrow)
        llLogsContent = findViewById(R.id.ll_logs_content)
        tvLogFilePath = findViewById(R.id.tv_log_file_path)
        btnViewLogs = findViewById(R.id.btn_view_logs)
        btnCopyLogs = findViewById(R.id.btn_copy_logs)
        btnExportLogs = findViewById(R.id.btn_export_logs)
        btnClearLogs = findViewById(R.id.btn_clear_logs)

        tvLogFilePath.text = "日志路径: ${DebugLogger.getLogFilePath()}"

        // 先加载初始开关状态，再注册监听，避免冷启动误触发 Toast
        val sp = getSharedPreferences("cross_clip_config", Context.MODE_PRIVATE)
        val isAuto = sp.getBoolean("auto_sync", true)
        switchAutoSync.isChecked = isAuto
        switchHideRecents.isChecked = sp.getBoolean("hide_recents", false)
        cardManualSync.visibility = if (isAuto) View.GONE else View.VISIBLE

        val detailClick = View.OnClickListener { showChannelDetailsDialog() }
        tvChannelPill.setOnClickListener(detailClick)
        llDeviceHeader.setOnClickListener(detailClick)
        btnSwitchDevice.setOnClickListener(detailClick)

        btnScanQr.setOnClickListener { launchQrScanner() }
        btnRescanQrInline.setOnClickListener { launchQrScanner() }

        btnPastePairingUri.setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clipText = ShizukuClipboardManager.extractTextFromClipData(cm.primaryClip)
                ?: (if (ShizukuClipboardManager.isReady()) ShizukuClipboardManager.readClipboard() else null)
            if (clipText.isNullOrBlank()) {
                showManualPasteDialog()
            } else {
                val parsed = PairingUriParser.parse(clipText)
                if (parsed != null) {
                    handlePairingUriString(clipText, fromQr = false, clearClipboardAfter = true)
                } else {
                    showManualPasteDialog()
                }
            }
        }

        btnDisconnectPc.setOnClickListener {
            SyncForegroundService.instance?.disconnectCurrentPc()
            Toast.makeText(this, "已断开连接", Toast.LENGTH_SHORT).show()
        }

        btnRefreshScan.setOnClickListener {
            Toast.makeText(this, "正在重新探测局域网与公网通道...", Toast.LENGTH_SHORT).show()
            val service = SyncForegroundService.instance
            if (service != null) service.triggerRescan() else startSyncService()
        }

        tvToggleManualIp.setOnClickListener {
            val showing = llManualIpContainer.visibility == View.VISIBLE
            llManualIpContainer.visibility = if (showing) View.GONE else View.VISIBLE
            tvToggleManualIp.text = if (showing) "高级：公网穿透域名设置 ▾" else "收起公网穿透域名设置 ▴"
        }

        btnApplyManualIp.setOnClickListener {
            val rawAddr = etManualIp.text.toString().trim()
            val service = SyncForegroundService.instance ?: return@setOnClickListener
            if (rawAddr.isNotEmpty() && HttpUploader.normalizeRemoteHttpsUrl(rawAddr).isEmpty()) {
                Toast.makeText(this, "公网穿透地址必须为 HTTPS 域名（禁止明文 HTTP）", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            val saved = service.saveRemoteUrl(rawAddr)
            if (saved.isEmpty()) {
                Toast.makeText(this, "已清空公网地址，仅走局域网通道", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "公网地址已保存，正在重连...", Toast.LENGTH_SHORT).show()
                service.triggerRescan()
            }
        }

        switchAutoSync.setOnCheckedChangeListener { _, isChecked ->
            cardManualSync.visibility = if (isChecked) View.GONE else View.VISIBLE
            getSharedPreferences("cross_clip_config", Context.MODE_PRIVATE)
                .edit().putBoolean("auto_sync", isChecked).apply()
            startSyncService()
        }

        btnLockTaskGuide.setOnClickListener { showLockTaskGuideDialog() }

        switchHideRecents.setOnCheckedChangeListener { _, isChecked ->
            getSharedPreferences("cross_clip_config", Context.MODE_PRIVATE)
                .edit().putBoolean("hide_recents", isChecked).apply()
            applyHideFromRecentsPreference()
            Toast.makeText(
                this,
                if (isChecked) "已开启最近任务隐藏" else "已关闭最近任务隐藏",
                Toast.LENGTH_SHORT
            ).show()
        }

        // 严禁调用 stopForeground 降级服务，仅引导到系统渠道设置关闭视觉显示以保持前台保活优先级
        btnSilenceNotification.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                try {
                    val intent = Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).apply {
                        putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                        putExtra(Settings.EXTRA_CHANNEL_ID, SyncForegroundService.CHANNEL_ID)
                    }
                    startActivity(intent)
                    Toast.makeText(this, "关闭该渠道显示即可隐藏图标，后台仍保持前台高优保活", Toast.LENGTH_LONG).show()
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

        llKeepaliveHeader.setOnClickListener {
            val expanding = llKeepaliveContent.visibility != View.VISIBLE
            llKeepaliveContent.visibility = if (expanding) View.VISIBLE else View.GONE
            tvKeepaliveToggleArrow.text = if (expanding) "收起" else "展开"
        }

        llLogsHeader.setOnClickListener {
            val expanding = llLogsContent.visibility != View.VISIBLE
            llLogsContent.visibility = if (expanding) View.VISIBLE else View.GONE
            tvLogsToggleArrow.text = if (expanding) "收起" else "展开"
        }

        btnViewLogs.setOnClickListener { showLogsDialog() }
        btnCopyLogs.setOnClickListener { copyLogsSafely() }
        btnExportLogs.setOnClickListener { DebugLogger.shareLogFile(this) }
        btnClearLogs.setOnClickListener {
            DebugLogger.clear()
            Toast.makeText(this, "日志已清空", Toast.LENGTH_SHORT).show()
        }

        btnShizukuAuth.setOnClickListener {
            when (ShizukuClipboardManager.getState()) {
                ShizukuClipboardManager.State.READY -> {
                    handler.removeCallbacks(collapseDebugRunnable)
                    llShizukuDebugContainer.visibility = View.VISIBLE
                    tvShizukuDebug.text = "正在执行底层剪贴板读写与回读自检..."
                    Thread {
                        SyncForegroundService.instance?.setSelfTestWriteMode(true)
                        val result = try {
                            ShizukuClipboardManager.debugFullSelfTest()
                        } finally {
                            SyncForegroundService.instance?.setSelfTestWriteMode(false)
                        }
                        runOnUiThread {
                            if (isFinishing || isDestroyed) return@runOnUiThread
                            tvShizukuDebug.text = result
                            handler.postDelayed(collapseDebugRunnable, 8000L)
                        }
                    }.start()
                }
                ShizukuClipboardManager.State.UNAUTHORIZED -> ShizukuClipboardManager.requestPermission()
                ShizukuClipboardManager.State.NOT_RUNNING -> {
                    try {
                        val launchIntent = packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
                        if (launchIntent != null) startActivity(launchIntent)
                        else Toast.makeText(this, "未检测到 Shizuku 应用，请先安装并启动一次", Toast.LENGTH_LONG).show()
                    } catch (_: Exception) {
                        Toast.makeText(this, "未检测到 Shizuku，当前使用标准模式", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        btnTestSend.setOnClickListener {
            SyncForegroundService.instance?.sendCurrentClipboardManual()
                ?: Toast.makeText(this, "后台服务未就绪，请稍候...", Toast.LENGTH_SHORT).show()
        }
        btnClipboardPerm.setOnClickListener { PermissionHelper.openClipboardPermissionSetting(this) }
        btnBatteryPerm.setOnClickListener { PermissionHelper.openBatteryKeepAliveSettings(this) }
        btnAutoStartPerm.setOnClickListener { PermissionHelper.openAutoStartPermissionSetting(this) }
        tvCollapseDebug.setOnClickListener {
            handler.removeCallbacks(collapseDebugRunnable)
            llShizukuDebugContainer.visibility = View.GONE
        }
        tvShizukuDebug.setOnClickListener { showLogsDialog() }
    }

    /** 复制日志前主动屏蔽本条文本的同步哈希，防止全量运行日志被自动发往电脑 */
    private fun copyLogsSafely() {
        val allLogs = DebugLogger.readAll()
        SyncForegroundService.instance?.suppressNextSyncForText(allLogs)
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("CrossClip Logs", allLogs))
        Toast.makeText(this, "已复制全量运行日志（仅本机，不同步至电脑）", Toast.LENGTH_SHORT).show()
    }

    private fun renderSnapshot(snap: SyncForegroundService.ServiceSnapshot) {
        if (!etManualIp.hasFocus() && etManualIp.text.isNullOrBlank() && snap.remoteUrl.isNotEmpty()) {
            etManualIp.setText(snap.remoteUrl)
        }

        if (!snap.isPaired) {
            tvStatus.text = if (snap.secureStorageReady) "● 尚未配对电脑" else "● 系统密钥库受限，将仅在内存保存配对"
            tvStatus.setTextColor(Color.parseColor("#4A4945"))
            tvChannelPill.text = "未配对"
            tvChannelPill.setTextColor(Color.parseColor("#4A4945"))
            tvDiscoveredDevice.text = "在电脑托盘点击「显示配对二维码」，手机扫码即可完成 256-bit 加密配对"
            btnSwitchDevice.visibility = View.GONE
            llConnectedBar.visibility = View.GONE
            llPairingActions.visibility = View.VISIBLE
            return
        }

        btnSwitchDevice.visibility = View.VISIBLE
        btnSwitchDevice.text = "详情"

        when (snap.connectionState) {
            1 -> {
                val isRemote = snap.channelMode == "REMOTE"
                tvStatus.text = "● 已连接 · ${snap.pcName}"
                tvStatus.setTextColor(Color.parseColor("#0D7A53"))
                tvChannelPill.text = if (isRemote) "公网加密 · 远程" else "局域网直连 · 低延迟"
                tvChannelPill.setTextColor(Color.parseColor(if (isRemote) "#0369A1" else "#0D7A53"))
                tvDiscoveredDevice.text = "指纹 ${snap.keyFingerprint} · ${snap.activeHost}"
                llConnectedBar.visibility = View.VISIBLE
                llPairingActions.visibility = View.GONE
                tvConnectedSummary.text = if (isRemote) {
                    if (snap.lanUnreachableInCurrentWifi) {
                        "当前 Wi-Fi 疑似隔离，已静默保持 256-bit 加密公网通道"
                    } else {
                        "公网 256-bit 加密同步中，同局域网可达时将自动无感切回"
                    }
                } else {
                    "局域网低延迟直连中，切流量将自动无缝接管"
                }
            }
            2 -> {
                tvStatus.text = "● 电脑端配对密钥已更新，请重新扫码"
                tvStatus.setTextColor(Color.parseColor("#B4422A"))
                tvChannelPill.text = "密钥失效"
                tvChannelPill.setTextColor(Color.parseColor("#B4422A"))
                tvDiscoveredDevice.text = "原设备 ${snap.pcName} (指纹 ${snap.keyFingerprint}) 已拒绝握手"
                llConnectedBar.visibility = View.GONE
                llPairingActions.visibility = View.VISIBLE
            }
            3 -> {
                tvStatus.text = "● 触发防爆破限流锁定，5 分钟后自动恢复"
                tvStatus.setTextColor(Color.parseColor("#B4422A"))
                tvChannelPill.text = "限流锁定"
                tvChannelPill.setTextColor(Color.parseColor("#B4422A"))
                tvDiscoveredDevice.text = "指纹 ${snap.keyFingerprint} · 请确认扫描最新二维码或等待冷却"
                llConnectedBar.visibility = View.GONE
                llPairingActions.visibility = View.VISIBLE
            }
            -1 -> {
                tvStatus.text = "● 正在执行 256-bit 加密挑战握手..."
                tvStatus.setTextColor(Color.parseColor("#B87900"))
                tvChannelPill.text = "握手中"
                tvChannelPill.setTextColor(Color.parseColor("#B87900"))
                tvDiscoveredDevice.text = "${snap.pcName} · 指纹 ${snap.keyFingerprint}"
                llConnectedBar.visibility = View.GONE
                llPairingActions.visibility = View.VISIBLE
            }
            else -> {
                tvStatus.text = "● 等待电脑在线 (${snap.pcName})"
                tvStatus.setTextColor(Color.parseColor("#4A4945"))
                tvChannelPill.text = "自动重连中"
                tvChannelPill.setTextColor(Color.parseColor("#4A4945"))
                tvDiscoveredDevice.text = "指纹 ${snap.keyFingerprint} · ${snap.activeHost.ifEmpty { "等待局域网或公网" }}"
                llConnectedBar.visibility = View.GONE
                llPairingActions.visibility = View.VISIBLE
            }
        }
    }

    private fun showChannelDetailsDialog() {
        val snap = lastSnapshot ?: SyncForegroundService.instance?.getSnapshot() ?: return
        if (!snap.isPaired) {
            launchQrScanner()
            return
        }
        val modeDesc = when {
            snap.connectionState != 1 -> "未连接"
            snap.channelMode == "REMOTE" -> "公网 256-bit 加密通道 (HTTPS + HKDF + AES-256-GCM)"
            else -> "局域网直连 (低延迟 + HKDF + AES-256-GCM)"
        }
        val lanList = if (snap.knownLanIps.isEmpty()) "无" else snap.knownLanIps.joinToString(", ")
        val storageDesc = if (snap.secureStorageReady) "Android Keystore 硬件加密" else "内存态（Keystore 不可用）"
        val msg = buildString {
            append("目标电脑：").append(snap.pcName).append('\n')
            append("当前通道：").append(modeDesc).append('\n')
            append("活动地址：").append(snap.activeHost.ifEmpty { "无" }).append('\n')
            append("已知内网：").append(lanList).append('\n')
            append("公网域名：").append(snap.remoteUrl.ifEmpty { "未配置" }).append('\n')
            append("密钥指纹：").append(snap.keyFingerprint).append('\n')
            append("密钥存储：").append(storageDesc).append('\n')
            append("最近同步：").append(snap.lastSyncEvent)
        }
        AlertDialog.Builder(this)
            .setTitle("通道与加密详情")
            .setMessage(msg)
            .setPositiveButton("重新扫码") { _, _ -> launchQrScanner() }
            .setNeutralButton("解除配对") { _, _ ->
                SyncForegroundService.instance?.clearSavedHistory()
                etManualIp.setText("")
                Toast.makeText(this, "已清除本地密钥并解除配对", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun showManualPasteDialog() {
        val input = EditText(this).apply {
            hint = "粘贴电脑端复制的 crossclip://pair?v=2... 链接"
            minLines = 3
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

    private fun applyHideFromRecentsPreference() {
        val sp = getSharedPreferences("cross_clip_config", Context.MODE_PRIVATE)
        val hideRecents = sp.getBoolean("hide_recents", false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            val am = getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
            am?.appTasks?.forEach { task ->
                try { task.setExcludeFromRecents(hideRecents) } catch (_: Exception) {}
            }
        }
    }

    private fun showLogsDialog() {
        AlertDialog.Builder(this)
            .setTitle("CrossClip 运行日志 (最新 200 行)")
            .setMessage(DebugLogger.readTail(200))
            .setPositiveButton("确定", null)
            .setNegativeButton("复制全部") { _, _ -> copyLogsSafely() }
            .setNeutralButton("导出文件") { _, _ -> DebugLogger.shareLogFile(this) }
            .show()
    }

    private fun showLockTaskGuideDialog() {
        val guideMessage = "在系统多任务切换界面为 CrossClip 卡片加锁，可防止系统清理后台时误杀同步服务：\n\n" +
            "1. 小米、澎湃 OS (HyperOS / MIUI)：长按卡片点击锁头或向下拉动加锁。\n" +
            "2. OPPO、一加、真我 (ColorOS)：点击卡片右上角菜单选择锁定。\n" +
            "3. vivo、荣耀、华为：向下拉动卡片即可锁定。"
        AlertDialog.Builder(this)
            .setTitle("多任务卡片加锁指引")
            .setMessage(guideMessage)
            .setPositiveButton("知道了", null)
            .show()
    }

    private fun promptMiuiKeepAliveIfNeeded() {
        val sp = getSharedPreferences("cross_clip_config", Context.MODE_PRIVATE)
        if (sp.getBoolean("miui_keepalive_prompted", false)) return
        val manufacturer = Build.MANUFACTURER.lowercase()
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

    private fun updateShizukuUI() {
        when (ShizukuClipboardManager.getState()) {
            ShizukuClipboardManager.State.READY -> {
                if (ShizukuClipboardManager.isDaemonAliveOnly()) {
                    tvShizukuBadge.text = "● 独立守护运行中"
                    tvShizukuBadge.setTextColor(Color.parseColor("#0D7A53"))
                    tvShizukuDesc.text = "Shizuku 已退出，UID 2000 受保护独立守护进程仍在后台常驻，切流量也保持无感同步。"
                } else {
                    tvShizukuBadge.text = "● 特权与独立守护双激活"
                    tvShizukuBadge.setTextColor(Color.parseColor("#0D7A53"))
                    tvShizukuDesc.text = "已激活 Shizuku 与 UID 2000 独立守护双通道，离开 Wi-Fi 无线调试关闭也不掉权。"
                }
                btnShizukuAuth.text = "链路自检"
                btnShizukuAuth.isEnabled = true
            }
            ShizukuClipboardManager.State.UNAUTHORIZED -> {
                tvShizukuBadge.text = "● 待授权"
                tvShizukuBadge.setTextColor(Color.parseColor("#B87900"))
                tvShizukuDesc.text = "检测到 Shizuku 正在运行，点击右侧授权即可驻留 UID 2000 独立守护进程。"
                btnShizukuAuth.text = "去授权"
                btnShizukuAuth.isEnabled = true
            }
            ShizukuClipboardManager.State.NOT_RUNNING -> {
                tvShizukuBadge.text = "● 待激活 (开机仅需一次)"
                tvShizukuBadge.setTextColor(Color.parseColor("#4A4945"))
                tvShizukuDesc.text = "开机启动一次 Shizuku 即可注入独立守护进程，之后关闭 Shizuku 也不影响同步。"
                btnShizukuAuth.text = "打开 Shizuku"
                btnShizukuAuth.isEnabled = true
            }
        }
    }

    private fun startSyncService() {
        val intent = Intent(this, SyncForegroundService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    private fun runShizukuSelfTest() {
        tvShizukuDebug.text = "正在自检剪贴板守护链路..."
        Thread {
            val result = ShizukuClipboardManager.debugReadClipboard()
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    tvShizukuDebug.text = "自检: $result"
                }
            }
        }.start()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        moveTaskToBack(true)
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacksAndMessages(null)
        SyncForegroundService.removeStateListener(serviceStateListener)
        try {
            Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
            Shizuku.removeBinderReceivedListener(shizukuBinderReceivedListener)
            Shizuku.removeBinderDeadListener(shizukuBinderDeadListener)
        } catch (_: Throwable) {}
    }
}
