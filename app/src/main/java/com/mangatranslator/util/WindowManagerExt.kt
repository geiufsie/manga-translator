package com.mangatranslator.util

import android.content.Context
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager

/**
 * Safely adds an overlay [view] to this [WindowManager], verifying overlay permission
 * and catching [WindowManager.BadTokenException], [WindowManager.InvalidDisplayException],
 * and [IllegalStateException] instead of crashing with E999.
 */
fun WindowManager.safeAddView(
    view: View,
    params: ViewGroup.LayoutParams,
    context: Context,
    tag: String = "MangaTranslator"
): Boolean {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(context)) {
        Log.e(tag, "safeAddView skipped: overlay permission revoked")
        return false
    }
    return try {
        addView(view, params)
        true
    } catch (e: WindowManager.BadTokenException) {
        Log.e(tag, "safeAddView BadTokenException: ${e.message}", e)
        false
    } catch (e: WindowManager.InvalidDisplayException) {
        Log.e(tag, "safeAddView InvalidDisplayException: ${e.message}", e)
        false
    } catch (e: IllegalStateException) {
        Log.e(tag, "safeAddView IllegalStateException: ${e.message}", e)
        false
    }
}

/**
 * Safely updates [view] layout parameters on this [WindowManager], guarding against
 * detached views or invalid window tokens.
 */
fun WindowManager.safeUpdateViewLayout(
    view: View,
    params: ViewGroup.LayoutParams,
    tag: String = "MangaTranslator"
): Boolean {
    return try {
        updateViewLayout(view, params)
        true
    } catch (e: IllegalArgumentException) {
        Log.e(tag, "safeUpdateViewLayout IllegalArgumentException: ${e.message}", e)
        false
    } catch (e: WindowManager.BadTokenException) {
        Log.e(tag, "safeUpdateViewLayout BadTokenException: ${e.message}", e)
        false
    } catch (e: WindowManager.InvalidDisplayException) {
        Log.e(tag, "safeUpdateViewLayout InvalidDisplayException: ${e.message}", e)
        false
    } catch (e: IllegalStateException) {
        Log.e(tag, "safeUpdateViewLayout IllegalStateException: ${e.message}", e)
        false
    }
}
