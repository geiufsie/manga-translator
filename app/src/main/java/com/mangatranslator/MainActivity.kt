package com.mangatranslator

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import com.mangatranslator.service.OverlayService
import com.mangatranslator.util.UiStrings

/**
 * MainActivity handles the permission flow on launch:
 * 1. Request POST_NOTIFICATIONS (Android 13+)
 * 2. Request SYSTEM_ALERT_WINDOW (overlay) permission
 * 3. Request MediaProjection (screen capture) permission
 *
 * After all permissions are granted, starts OverlayService and finishes.
 */
class MainActivity : Activity() {

    companion object {
        private const val REQUEST_OVERLAY = 1001
        private const val REQUEST_MEDIA_PROJECTION = 1002
        private const val REQUEST_NOTIFICATION = 1003
        private const val PREFS_NAME = "manga_translator_prefs"
    }

    private lateinit var mediaProjectionManager: MediaProjectionManager

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        mediaProjectionManager =
            getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager

        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        UiStrings.isEnglish = prefs.getString("ui_language", "VI") == "EN"

        checkNotificationPermission()
    }

    // Step 1: Notification Permission

    private fun checkNotificationPermission() {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATION)
                return
            }
        }
        checkOverlayPermission()
    }

    // Step 2: Overlay Permission

    private fun checkOverlayPermission() {
        if (!Settings.canDrawOverlays(this)) {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivityForResult(intent, REQUEST_OVERLAY)
        } else {
            requestMediaProjection()
        }
    }

    // Step 3: Media Projection

    private fun requestMediaProjection() {
        startActivityForResult(
            mediaProjectionManager.createScreenCaptureIntent(),
            REQUEST_MEDIA_PROJECTION
        )
    }

    // Handle Permission Results

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)

        when (requestCode) {
            REQUEST_OVERLAY -> {
                if (Settings.canDrawOverlays(this)) {
                    requestMediaProjection()
                } else {
                    Toast.makeText(
                        this,
                        UiStrings.overlayPermNeeded,
                        Toast.LENGTH_LONG
                    ).show()
                    finish()
                }
            }

            REQUEST_MEDIA_PROJECTION -> {
                if (resultCode == RESULT_OK && data != null) {
                    startOverlayService(resultCode, data)
                } else {
                    Toast.makeText(
                        this,
                        UiStrings.screenCapNeeded,
                        Toast.LENGTH_LONG
                    ).show()
                    finish()
                }
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_NOTIFICATION) {
            // Proceed anyway, the service can run without notification, but user won't see it.
            checkOverlayPermission()
        }
    }

    // Start Service

    private fun startOverlayService(resultCode: Int, data: Intent) {
        // Store via Application to avoid Parcel serialization issues on Android 13/14
        (application as App).projectionResultCode = resultCode
        (application as App).projectionData = data

        startForegroundService(Intent(this, OverlayService::class.java))
        finish()
    }
}
