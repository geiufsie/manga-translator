package com.mangatranslator

import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Intent
import com.mangatranslator.browser.SharedPageTranslationEngine

/**
 * Application class used as a reliable in-memory mailbox for passing
 * the MediaProjection token (resultCode + data Intent) from MainActivity
 * to OverlayService, bypassing Parcel serialization issues on Android 13/14.
 */
class App : Application() {
    var projectionResultCode: Int = -1
    var projectionData: Intent? = null

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (shouldTrimMemory(level)) {
            SharedPageTranslationEngine.releaseInactiveOcrIfIdle()
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        SharedPageTranslationEngine.releaseInactiveOcrIfIdle()
    }

    companion object {
        /**
         * Determines whether [level] represents genuine memory pressure rather than
         * routine backgrounding (`TRIM_MEMORY_UI_HIDDEN = 20`).
         * Uses `TRIM_MEMORY_RUNNING_LOW`/`CRITICAL` only on API 31–33 (deprecated on API 34+).
         */
        @Suppress("DEPRECATION")
        internal fun shouldTrimMemory(
            level: Int,
            sdkInt: Int = android.os.Build.VERSION.SDK_INT
        ): Boolean {
            if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) return true
            if (sdkInt < android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                return level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
                    level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
            }
            return false
        }
    }
}
