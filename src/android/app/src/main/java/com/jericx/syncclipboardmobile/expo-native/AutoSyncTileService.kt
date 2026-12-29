package com.jericx.syncclipboardmobile.quicksettings

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import expo.modules.nativeutil.NativeLogger

/**
 * 快捷设置磁贴：一键切换自动同步总开关（autoSync）。
 *
 * 原生进程无法直接读写 JS 配置，点击后启动透明的 QuickActionActivity，
 * 由 QuickActionApp 在加载配置后切换 autoSync 并立即关闭界面。
 */
@SuppressLint("StartActivityAndCollapseDeprecated")
class AutoSyncTileService : TileService() {

    companion object {
        private const val TAG = "AutoSyncTileService"
    }

    override fun onStartListening() {
        super.onStartListening()
        qsTile?.apply {
            state = Tile.STATE_INACTIVE
            updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        NativeLogger.d(TAG, "Auto sync tile clicked")
        try {
            val intent = Intent().apply {
                component = ComponentName(
                    applicationContext,
                    "com.jericx.syncclipboardmobile.quickaction.QuickActionActivity"
                )
                putExtra("direction", "toggleAutoSync")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val pendingIntent = PendingIntent.getActivity(
                    this,
                    2,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                startActivityAndCollapse(pendingIntent)
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(intent)
            }
        } catch (e: Exception) {
            NativeLogger.e(TAG, "Error handling auto sync tile click", e)
        }
    }
}
