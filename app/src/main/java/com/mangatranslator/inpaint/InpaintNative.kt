package com.mangatranslator.inpaint

import android.util.Log

/**
 * Optional C++ NDK (`-O3`) accelerator for Telea inpainting, mask morphology, and feathering.
 * Gracefully falls back to pure Kotlin in [InpaintMaskOps] when running on JVM unit tests or
 * if the native library cannot be loaded.
 */
object InpaintNative {
    private const val TAG = "BubbleInpaint"

    @Volatile
    var isAvailable: Boolean = false
        private set

    init {
        isAvailable = try {
            System.loadLibrary("inpaint_native")
            runCatching { Log.i(TAG, "Loaded native C++ accelerator: libinpaint_native.so") }
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        } catch (_: Throwable) {
            false
        }
    }

    @JvmStatic
    external fun nativeInpaintTeleaInPlace(
        argbPixels: IntArray,
        holeMask: BooleanArray,
        w: Int,
        h: Int,
        radius: Int,
        excludeSampleMask: BooleanArray?
    )

    @JvmStatic
    external fun nativeDilateSquare(mask: BooleanArray, w: Int, h: Int, radius: Int): BooleanArray

    @JvmStatic
    external fun nativeErodeSquare(mask: BooleanArray, w: Int, h: Int, radius: Int): BooleanArray

    @JvmStatic
    external fun nativeDilateWithBarrier(
        seed: BooleanArray,
        barrier: BooleanArray?,
        w: Int,
        h: Int,
        radius: Int
    ): BooleanArray

    @JvmStatic
    external fun nativeExpandWhiteHalo(
        baseMask: BooleanArray,
        argbPixels: IntArray,
        w: Int,
        h: Int,
        lumaThreshold: Int,
        maxSteps: Int,
        extraMargin: Int,
        barrierMask: BooleanArray?
    ): BooleanArray

    @JvmStatic
    external fun nativeComputeInnerFeatherAlpha(ownMask: BooleanArray, w: Int, h: Int): FloatArray

    @JvmStatic
    external fun nativeBuildTransparentPatchPixels(
        sourceArgb: IntArray,
        textMask: BooleanArray,
        w: Int,
        h: Int
    ): IntArray

    @JvmStatic
    external fun nativeCompositeInnerFeathered(
        dstArgb: IntArray,
        srcRgb: IntArray,
        ownMask: BooleanArray,
        w: Int,
        h: Int
    )
}
