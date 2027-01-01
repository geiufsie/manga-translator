package com.mangatranslator.service

import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.util.DisplayMetrics
import android.view.WindowManager
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

class ScreenCaptureService(
    private val mediaProjection: MediaProjection,
    private var displayMetrics: DisplayMetrics,
    private val windowManager: WindowManager,
    private val onProjectionStopped: (() -> Unit)? = null
) {
    // Use WindowMetrics (API 30+) for pixel-perfect bounds including all insets;
    // fall back to displayMetrics on older versions.
    @Volatile private var screenWidth: Int
    @Volatile private var screenHeight: Int
    @Volatile private var screenDensity = displayMetrics.densityDpi
    @Volatile private var stopped = false

    private val resizeLock = Any()
    private var pendingCaptureCancel: (() -> Unit)? = null

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            super.onStop()
            val cancelPending = synchronized(resizeLock) {
                stopped = true
                pendingCaptureCancel.also { pendingCaptureCancel = null }
            }
            cancelPending?.invoke()
            onProjectionStopped?.invoke()
        }
    }

    init {
        val bounds = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            windowManager.currentWindowMetrics.bounds
        } else null
        screenWidth  = (bounds?.width()  ?: displayMetrics.widthPixels).coerceAtLeast(1)
        screenHeight = (bounds?.height() ?: displayMetrics.heightPixels).coerceAtLeast(1)
    }

    // Dedicated looper thread for ImageReader callbacks —
    // setOnImageAvailableListener requires a Handler with a Looper,
    // and Dispatchers.Default threads don't have one.
    private val callbackThread = HandlerThread("ScreenCapture").also { it.start() }
    private val callbackHandler = Handler(callbackThread.looper)

    init {
        // Android 14+ requires registering a callback before starting capture
        mediaProjection.registerCallback(projectionCallback, callbackHandler)
    }

    @Volatile
    private var imageReader: ImageReader = ImageReader.newInstance(
        screenWidth, screenHeight, PixelFormat.RGBA_8888, 3
    )

    private val virtualDisplay: VirtualDisplay = try {
        mediaProjection.createVirtualDisplay(
            "MangaTranslatorCapture",
            screenWidth, screenHeight, screenDensity,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader.surface,
            null, null
        )
    } catch (e: Throwable) {
        stopped = true
        runCatching { mediaProjection.unregisterCallback(projectionCallback) }
        runCatching { imageReader.close() }
        runCatching { callbackThread.quitSafely() }
        throw e
    }

    /**
     * Resize the existing VirtualDisplay & ImageReader on orientation change instead of calling
     * createVirtualDisplay() again (required on Android 14/15/16+ where MediaProjection tokens are single-use).
     * Returns true if dimensions actually changed.
     */
    fun resize(newMetrics: DisplayMetrics, windowManager: WindowManager): Boolean {
        val cancelPending: (() -> Unit)?
        synchronized(resizeLock) {
            if (stopped) return false
            displayMetrics = newMetrics
            val bounds = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                windowManager.currentWindowMetrics.bounds
            } else null
            val newW = bounds?.width() ?: newMetrics.widthPixels
            val newH = bounds?.height() ?: newMetrics.heightPixels
            val newD = newMetrics.densityDpi.coerceAtLeast(1)
            if (newW <= 0 || newH <= 0) return false
            if (newW == screenWidth && newH == screenHeight && newD == screenDensity) return false

            val oldReader = imageReader
            val newReader = ImageReader.newInstance(newW, newH, PixelFormat.RGBA_8888, 3)
            screenWidth = newW
            screenHeight = newH
            screenDensity = newD
            imageReader = newReader
            cancelPending = pendingCaptureCancel.also { pendingCaptureCancel = null }
            runCatching { virtualDisplay.resize(newW, newH, newD) }
            runCatching { virtualDisplay.surface = newReader.surface }
            runCatching { oldReader.setOnImageAvailableListener(null, null) }
            runCatching { oldReader.close() }
        }
        cancelPending?.invoke()
        return true
    }

    /**
     * Auto-sync VirtualDisplay size if a fullscreen landscape game changed display orientation
     * before or without triggering Service.onConfigurationChanged.
     */
    private fun ensureDisplaySizeSynced(): Boolean {
        if (stopped || android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R) return false
        val bounds = windowManager.currentWindowMetrics.bounds
        val curW = bounds.width()
        val curH = bounds.height()
        if (curW > 0 && curH > 0 && (curW != screenWidth || curH != screenHeight)) {
            val refreshed = DisplayMetrics().apply {
                setTo(displayMetrics)
                widthPixels = curW
                heightPixels = curH
            }
            return resize(refreshed, windowManager)
        }
        return false
    }

    suspend fun captureScreen(): Bitmap {
        if (stopped) {
            return Bitmap.createBitmap(screenWidth.coerceAtLeast(1), screenHeight.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        }
        if (ensureDisplaySizeSynced()) {
            // Give VirtualDisplay a moment to produce a frame at the new orientation
            kotlinx.coroutines.delay(60)
        }
        val activeReader = synchronized(resizeLock) {
            if (stopped) return Bitmap.createBitmap(screenWidth.coerceAtLeast(1), screenHeight.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
            imageReader
        }
        return kotlinx.coroutines.withTimeoutOrNull(3000L) {
            suspendCancellableCoroutine { continuation ->
                // acquireLatestImage() already discards older frames and returns only the newest.
                synchronized(resizeLock) {
                    if (!stopped && activeReader === imageReader) {
                        runCatching { activeReader.acquireLatestImage()?.close() }
                    }
                }

                val delivered = AtomicBoolean(false)
                val cancelCapture: () -> Unit = {
                    if (delivered.compareAndSet(false, true) && continuation.isActive) {
                        continuation.resume(
                            Bitmap.createBitmap(screenWidth.coerceAtLeast(1), screenHeight.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                        )
                    }
                }

                synchronized(resizeLock) {
                    if (stopped || activeReader !== imageReader) {
                        cancelCapture()
                        return@suspendCancellableCoroutine
                    }
                    pendingCaptureCancel = cancelCapture
                    runCatching {
                        activeReader.setOnImageAvailableListener({ reader ->
                            if (delivered.compareAndSet(false, true)) {
                                synchronized(resizeLock) {
                                    if (pendingCaptureCancel === cancelCapture) pendingCaptureCancel = null
                                    runCatching { reader.setOnImageAvailableListener(null, null) }
                                    if (stopped || reader !== imageReader) {
                                        if (continuation.isActive) continuation.resume(
                                            Bitmap.createBitmap(screenWidth.coerceAtLeast(1), screenHeight.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                                        )
                                        return@synchronized
                                    }
                                    var image: Image? = null
                                    try {
                                        image = reader.acquireLatestImage()
                                        if (image != null) {
                                            val bitmap = imageToBitmap(image)
                                            if (continuation.isActive) continuation.resume(bitmap)
                                        } else {
                                            if (continuation.isActive) continuation.resume(
                                                Bitmap.createBitmap(screenWidth.coerceAtLeast(1), screenHeight.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                                            )
                                        }
                                    } catch (e: Exception) {
                                        if (continuation.isActive) continuation.resume(
                                            Bitmap.createBitmap(screenWidth.coerceAtLeast(1), screenHeight.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                                        )
                                    } finally {
                                        image?.close()
                                    }
                                }
                            }
                        }, callbackHandler)
                    }.onFailure {
                        if (pendingCaptureCancel === cancelCapture) pendingCaptureCancel = null
                        cancelCapture()
                    }
                }

                continuation.invokeOnCancellation {
                    synchronized(resizeLock) {
                        if (pendingCaptureCancel === cancelCapture) pendingCaptureCancel = null
                        if (!stopped && activeReader === imageReader) {
                            runCatching { activeReader.setOnImageAvailableListener(null, null) }
                        }
                    }
                }
            }
        } ?: Bitmap.createBitmap(screenWidth.coerceAtLeast(1), screenHeight.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
    }

    fun stop() {
        val cancelPending: (() -> Unit)?
        synchronized(resizeLock) {
            if (stopped) return
            stopped = true
            cancelPending = pendingCaptureCancel.also { pendingCaptureCancel = null }
            runCatching { mediaProjection.unregisterCallback(projectionCallback) }
            runCatching { virtualDisplay.surface = null }
            runCatching { virtualDisplay.release() }
            runCatching { imageReader.setOnImageAvailableListener(null, null) }
            runCatching { imageReader.close() }
            runCatching { callbackThread.quitSafely() }
        }
        cancelPending?.invoke()
    }

    private fun imageToBitmap(image: Image): Bitmap {
        val imgW = image.width.coerceAtLeast(1)
        val imgH = image.height.coerceAtLeast(1)
        val plane = image.planes[0]
        val buffer = plane.buffer
        buffer.rewind()
        val pixelStride = plane.pixelStride.coerceAtLeast(1)
        val rowStride = plane.rowStride
        val rowPadding = (rowStride - pixelStride * imgW).coerceAtLeast(0)

        val bitmapWidth = imgW + rowPadding / pixelStride
        val tempBitmap = Bitmap.createBitmap(bitmapWidth, imgH, Bitmap.Config.ARGB_8888)
        tempBitmap.copyPixelsFromBuffer(buffer)

        return if (bitmapWidth != imgW) {
            val cropped = Bitmap.createBitmap(tempBitmap, 0, 0, imgW, imgH)
            tempBitmap.recycle()
            cropped
        } else {
            tempBitmap
        }
    }
}
