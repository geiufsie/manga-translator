package com.mangatranslator

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.mangatranslator.browser.BrowserActivity
import com.mangatranslator.browser.BrowserUi
import com.mangatranslator.service.OverlayService
import com.mangatranslator.service.QuickPanelUiKit
import com.mangatranslator.util.UiStrings

/**
 * Default launcher entry point.
 *  - Normal launch opens [BrowserActivity] directly with no intermediate mode picker.
 *  - Launching with [EXTRA_START_OVERLAY] = `true` (from the in-browser Overlay button or
 *    `TranslatorTileService`) runs the `POST_NOTIFICATIONS` → `SYSTEM_ALERT_WINDOW` →
 *    `MediaProjection` → [OverlayService] permission flow and finishes cleanly.
 */
class MainActivity : Activity() {

    companion object {
        const val ACTION_START_OVERLAY = "com.mangatranslator.action.START_OVERLAY"
        const val EXTRA_START_OVERLAY = "com.mangatranslator.extra.START_OVERLAY"
        private const val STATE_PERMISSION_FLOW_IN_FLIGHT = "state_permission_flow_in_flight"
        private const val REQUEST_OVERLAY = 1001
        private const val REQUEST_MEDIA_PROJECTION = 1002
        private const val REQUEST_NOTIFICATION = 1003
        private const val PREFS_NAME = "manga_translator_prefs"
    }

    private lateinit var mediaProjectionManager: MediaProjectionManager
    private lateinit var prefs: android.content.SharedPreferences
    private var permissionFlowInFlight = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        mediaProjectionManager =
            getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        UiStrings.isEnglish = prefs.getString("ui_language", "VI") == "EN"
        permissionFlowInFlight = savedInstanceState?.getBoolean(STATE_PERMISSION_FLOW_IN_FLIGHT, false) == true

        if (shouldStartOverlay(intent)) {
            android.util.Log.i("MTLauncher", "MainActivity starting Overlay mode (action=${intent?.action})")
            buildOverlayLaunchUi()
            if (!permissionFlowInFlight) {
                permissionFlowInFlight = true
                checkNotificationPermission()
            }
        } else {
            openBrowserAndFinish()
        }
    }

    private fun shouldStartOverlay(intent: Intent?): Boolean =
        intent?.action == ACTION_START_OVERLAY ||
            intent?.getBooleanExtra(EXTRA_START_OVERLAY, false) == true

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(STATE_PERMISSION_FLOW_IN_FLIGHT, permissionFlowInFlight)
        super.onSaveInstanceState(outState)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        UiStrings.isEnglish = prefs.getString("ui_language", "VI") == "EN"
        if (shouldStartOverlay(intent)) {
            android.util.Log.i("MTLauncher", "MainActivity onNewIntent starting Overlay mode (action=${intent.action})")
            buildOverlayLaunchUi()
            // Reset stuck flag on a fresh explicit overlay launch intent
            permissionFlowInFlight = true
            checkNotificationPermission()
        } else {
            openBrowserAndFinish()
        }
    }

    private fun openBrowserAndFinish() {
        startActivity(Intent(this, BrowserActivity::class.java))
        finish()
    }

    private fun buildOverlayLaunchUi() {
        val density = resources.displayMetrics.density
        val dp = { v: Int -> (v * density).toInt() }
        val kit = QuickPanelUiKit(this, dp)
        val isEn = UiStrings.isEnglish
        WindowCompat.setDecorFitsSystemWindows(window, false)
        BrowserUi.applyDarkSystemBars(this, kit.BG)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(kit.BG)
            setPadding(dp(24), dp(40), dp(24), dp(40))
            gravity = Gravity.CENTER
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(dp(24) + bars.left, dp(40) + bars.top, dp(24) + bars.right, dp(40) + bars.bottom)
            insets
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = kit.borderedBg(kit.CARD, kit.BORDER, 16, 1)
            setPadding(dp(24), dp(26), dp(24), dp(24))
        }
        card.addView(ProgressBar(this).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(kit.PRIMARY)
        }, LinearLayout.LayoutParams(dp(28), dp(28)).apply {
            bottomMargin = dp(16)
        })
        card.addView(TextView(this).apply {
            text = if (isEn) "Starting Overlay" else "Đang bật Overlay"
            setTextColor(kit.CARD_FG)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(6)
        })
        card.addView(TextView(this).apply {
            text = if (isEn) {
                "Grant the requested permissions to start screen translation."
            } else {
                "Cấp quyền được yêu cầu để bắt đầu dịch màn hình."
            }
            setTextColor(kit.MUTED_FG)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        root.addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        setContentView(root)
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
            runCatching {
                startActivityForResult(intent, REQUEST_OVERLAY)
            }.onFailure {
                permissionFlowInFlight = false
                Toast.makeText(this, UiStrings.overlayPermNeeded, Toast.LENGTH_LONG).show()
                finish()
            }
        } else {
            requestMediaProjection()
        }
    }

    // Step 3: Media Projection
    private fun requestMediaProjection() {
        runCatching {
            startActivityForResult(
                mediaProjectionManager.createScreenCaptureIntent(),
                REQUEST_MEDIA_PROJECTION
            )
        }.onFailure {
            permissionFlowInFlight = false
            Toast.makeText(this, UiStrings.screenCapNeeded, Toast.LENGTH_LONG).show()
            finish()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)

        when (requestCode) {
            REQUEST_OVERLAY -> {
                if (Settings.canDrawOverlays(this)) {
                    requestMediaProjection()
                } else {
                    permissionFlowInFlight = false
                    Toast.makeText(this, UiStrings.overlayPermNeeded, Toast.LENGTH_LONG).show()
                    finish()
                }
            }

            REQUEST_MEDIA_PROJECTION -> {
                if (resultCode == RESULT_OK && data != null) {
                    permissionFlowInFlight = false
                    startOverlayService(resultCode, data)
                } else {
                    permissionFlowInFlight = false
                    Toast.makeText(this, UiStrings.screenCapNeeded, Toast.LENGTH_LONG).show()
                    finish()
                }
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_NOTIFICATION) {
            checkOverlayPermission()
        }
    }

    private fun startOverlayService(resultCode: Int, data: Intent) {
        (application as App).projectionResultCode = resultCode
        (application as App).projectionData = data

        startForegroundService(Intent(this, OverlayService::class.java))
        Toast.makeText(
            this,
            if (UiStrings.isEnglish) "Overlay enabled" else "Đã bật Overlay",
            Toast.LENGTH_SHORT
        ).show()
        finish()
    }
}
