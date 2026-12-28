package com.mangatranslator.util

import android.graphics.Bitmap
import android.graphics.Rect

data class CropBounds(val left: Int, val top: Int, val width: Int, val height: Int)

/**
 * Pure-Kotlin crop boundary calculator clamped strictly to `[0..bitmapWidth] x [0..bitmapHeight]`.
 * Returns `null` if the bitmap dimensions are non-positive or the clamped region is empty.
 */
fun computeSafeCropBounds(
    rectLeft: Int,
    rectTop: Int,
    rectRight: Int,
    rectBottom: Int,
    bitmapWidth: Int,
    bitmapHeight: Int,
    pad: Int = 0
): CropBounds? {
    if (bitmapWidth <= 0 || bitmapHeight <= 0) return null
    if (rectLeft >= rectRight || rectTop >= rectBottom) return null
    val padL = pad.toLong()
    val maxW = bitmapWidth.toLong()
    val maxH = bitmapHeight.toLong()
    val l = (rectLeft.toLong() - padL).coerceIn(0L, maxW).toInt()
    val t = (rectTop.toLong() - padL).coerceIn(0L, maxH).toInt()
    val r = (rectRight.toLong() + padL).coerceIn(0L, maxW).toInt()
    val b = (rectBottom.toLong() + padL).coerceIn(0L, maxH).toInt()
    val w = r - l
    val h = b - t
    if (w <= 0 || h <= 0) return null
    return CropBounds(l, t, w, h)
}

/**
 * Safely crops [rect] (with optional [pad]) from this [Bitmap], returning `null`
 * if the bitmap is recycled, empty, or the clamped region has zero area.
 */
fun Bitmap.safeCrop(rect: Rect, pad: Int = 0): Bitmap? {
    if (isRecycled) return null
    val bounds = computeSafeCropBounds(
        rectLeft = rect.left,
        rectTop = rect.top,
        rectRight = rect.right,
        rectBottom = rect.bottom,
        bitmapWidth = width,
        bitmapHeight = height,
        pad = pad
    ) ?: return null
    return Bitmap.createBitmap(this, bounds.left, bounds.top, bounds.width, bounds.height)
}
