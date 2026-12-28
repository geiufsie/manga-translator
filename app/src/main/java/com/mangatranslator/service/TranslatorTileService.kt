package com.mangatranslator.service

import android.app.ActivityManager
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.mangatranslator.MainActivity
import com.mangatranslator.util.UiStrings

class TranslatorTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        updateTile()
    }

    override fun onClick() {
        super.onClick()
        if (isServiceRunning()) {
            stopService(Intent(this, OverlayService::class.java))
            updateTile(active = false)
        } else {
            // Cần MediaProjection → bắt buộc phải qua MainActivity
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                // Android 14+ requires PendingIntent
                val pi = android.app.PendingIntent.getActivity(
                    this, 0, intent,
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
                )
                startActivityAndCollapse(pi)
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(intent)
            }
        }
    }

    private fun updateTile(active: Boolean = isServiceRunning()) {
        val tile = qsTile ?: return
        UiStrings.isEnglish = getSharedPreferences("manga_translator_prefs", android.content.Context.MODE_PRIVATE)
            .getString("ui_language", "VI") == "EN"
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "Manga Trans"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (active) UiStrings.tileRunning else UiStrings.tileTapToEnable
        }
        tile.updateTile()
    }

    @Suppress("DEPRECATION")
    private fun isServiceRunning(): Boolean {
        val am = getSystemService(ActivityManager::class.java)
        return am.getRunningServices(Int.MAX_VALUE)
            .any { it.service.className == OverlayService::class.java.name }
    }

    companion object {
        /** Gọi từ OverlayService để tile cập nhật trạng thái ngay khi service bật/tắt. */
        fun requestUpdate(context: android.content.Context) {
            requestListeningState(
                context,
                android.content.ComponentName(context, TranslatorTileService::class.java)
            )
        }
    }
}
