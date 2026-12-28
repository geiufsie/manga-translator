package com.mangatranslator.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import com.mangatranslator.R
import com.mangatranslator.util.UiStrings

/**
 * Quản lý notification foreground service cho OverlayService.
 * Custom layout với B/P/T toggle buttons + Settings icon.
 */
class OverlayNotificationManager(
    private val context: Context,
    private val channelId: String,
    private val notificationId: Int
) {

    // Detector toggle states (default: all ON)
    var bubbleEnabled: Boolean
        get() = prefs.getBoolean("detector_bubble", true)
        set(v) = prefs.edit().putBoolean("detector_bubble", v).apply()
    var panelEnabled: Boolean
        get() = prefs.getBoolean("detector_panel", true)
        set(v) = prefs.edit().putBoolean("detector_panel", v).apply()

    private val prefs by lazy {
        context.getSharedPreferences("manga_translator_prefs", Context.MODE_PRIVATE)
    }

    fun createNotificationChannel() {
        val channel = NotificationChannel(
            channelId,
            "Manga Translator",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = UiStrings.notifDesc
        }
        context.getSystemService(NotificationManager::class.java)
            .createNotificationChannel(channel)
    }

    fun buildNotification(): Notification {
        val flag = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        fun pi(reqCode: Int, action: String) = PendingIntent.getService(
            context, reqCode,
            Intent(context, OverlayService::class.java).apply { this.action = action },
            flag
        )

        // Custom RemoteViews
        val rv = RemoteViews(context.packageName, R.layout.notification_custom)

        val colorOn  = 0xFF66BB6A.toInt()  // xanh lá khi ON
        val colorOff = 0xFFB0B0B0.toInt()  // xám trắng khi OFF

        // B button state
        rv.setInt(R.id.notif_btn_bubble, "setBackgroundResource",
            if (bubbleEnabled) R.drawable.notif_btn_bg_active else R.drawable.notif_btn_bg_inactive)
        rv.setTextColor(R.id.notif_btn_bubble_text,
            if (bubbleEnabled) colorOn else colorOff)
        rv.setOnClickPendingIntent(R.id.notif_btn_bubble,
            pi(10, OverlayService.ACTION_TOGGLE_BUBBLE))

        // P button state
        rv.setInt(R.id.notif_btn_panel, "setBackgroundResource",
            if (panelEnabled) R.drawable.notif_btn_bg_active else R.drawable.notif_btn_bg_inactive)
        rv.setTextColor(R.id.notif_btn_panel_text,
            if (panelEnabled) colorOn else colorOff)
        rv.setOnClickPendingIntent(R.id.notif_btn_panel,
            pi(11, OverlayService.ACTION_TOGGLE_PANEL))

        // Settings button → open Quick Panel
        rv.setOnClickPendingIntent(R.id.notif_btn_settings,
            pi(4, OverlayService.ACTION_QUICK))

        return Notification.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_notification)
            .setOngoing(true)
            .setCustomContentView(rv)
            .setCustomBigContentView(rv)
            .setStyle(Notification.DecoratedCustomViewStyle())
            .build()
    }

    fun refreshNotification() {
        context.getSystemService(NotificationManager::class.java)
            .notify(notificationId, buildNotification())
    }
}
