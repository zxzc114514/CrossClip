package com.crossclip.app.tile

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.annotation.RequiresApi
import com.crossclip.app.service.SyncForegroundService
import com.crossclip.app.ui.MainActivity

@RequiresApi(Build.VERSION_CODES.N)
class SendClipTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refreshTileState()
    }

    override fun onClick() {
        super.onClick()
        val svc = SyncForegroundService.instance
        val snap = svc?.getSnapshot()
        if (svc == null || snap == null || !snap.isPaired || snap.connectionState == 2) {
            launchPairingActivity()
            refreshTileState()
            return
        }
        when (snap.connectionState) {
            1 -> svc.sendCurrentClipboardManual()
            3 -> {
                // 限流锁定期内点击不重复撞库，直接拉起主界面查看状态
                launchPairingActivity(openScan = false)
            }
            else -> svc.triggerRescan()
        }
        refreshTileState()
    }

    private fun launchPairingActivity(openScan: Boolean = true) {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            if (openScan) {
                putExtra(SyncForegroundService.EXTRA_LAUNCH_QR_SCAN, true)
            }
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val pi = PendingIntent.getActivity(
                    this,
                    201,
                    intent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
                startActivityAndCollapse(pi)
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(intent)
            }
        } catch (_: Exception) {}
    }

    private fun refreshTileState() {
        val tile = qsTile ?: return
        val snap = SyncForegroundService.instance?.getSnapshot()
        if (snap == null || !snap.isPaired) {
            tile.state = Tile.STATE_INACTIVE
            tile.label = "CrossClip 未配对"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                tile.subtitle = "点击扫码配对"
            }
        } else if (snap.connectionState == 1) {
            tile.state = Tile.STATE_ACTIVE
            tile.label = "发剪贴板"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                tile.subtitle = if (snap.channelMode == "REMOTE") "公网加密" else "局域网直连"
            }
        } else if (snap.connectionState == 2) {
            tile.state = Tile.STATE_INACTIVE
            tile.label = "重新扫码配对"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                tile.subtitle = "密钥已更新"
            }
        } else if (snap.connectionState == 3) {
            tile.state = Tile.STATE_INACTIVE
            tile.label = "CrossClip 已锁定"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                tile.subtitle = "限流冷却中"
            }
        } else {
            tile.state = Tile.STATE_INACTIVE
            tile.label = "重连 CrossClip"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                tile.subtitle = "等待连接"
            }
        }
        tile.updateTile()
    }
}
