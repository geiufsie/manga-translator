package com.mangatranslator

import android.app.Application
import android.content.Intent

/**
 * Application class used as a reliable in-memory mailbox for passing
 * the MediaProjection token (resultCode + data Intent) from MainActivity
 * to OverlayService, bypassing Parcel serialization issues on Android 13/14.
 */
class App : Application() {
    var projectionResultCode: Int = -1
    var projectionData: Intent? = null
}
