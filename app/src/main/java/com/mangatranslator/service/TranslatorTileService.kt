package com.mangatranslator.service

import android.annotation.SuppressLint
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

    @SuppressLint("StartActivityAndCollapseDeprecated")
    override fun onClick() {
        super.onClick()
        val launchAction = {
            if (isServiceRunning()) {
                android.util.Log.i("MTLauncher", "QS Tile stopping OverlayService")
                stopService(Intent(this, OverlayService::class.java))
                updateTile(active = false)
            } else {
                android.util.Log.i("MTLauncher", "QS Tile launching Overlay mode")
                val intent = Intent(this, MainActivity::class.java).apply {
                    action = MainActivity.ACTION_START_OVERLAY
                    putExtra(MainActivity.EXTRA_START_OVERLAY, true)
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP
                    )
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    val pi = android.app.PendingIntent.getActivity(
                        this,
                        101,
                        intent,
                        android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
                    )
                    startActivityAndCollapse(pi)
                } else {
                    @Suppress("DEPRECATION")
                    startActivityAndCollapse(intent)
                }
            }
        }
        if (isLocked) {
            unlockAndRun(launchAction)
        } else {
            launchAction()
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

    private fun isServiceRunning(): Boolean = OverlayService.isRunning

    companion object {
        /** Gọi từ OverlayService để tile cập nhật trạng thái ngay khi service bật/tắt. */
        fun requestUpdate(context: android.content.Context) {
            runCatching {
                requestListeningState(
                    context,
                    android.content.ComponentName(context, TranslatorTileService::class.java)
                )
            }
        }
    }
}
