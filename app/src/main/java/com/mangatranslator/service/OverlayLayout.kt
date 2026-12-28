package com.mangatranslator.service

import android.graphics.Bitmap
import android.graphics.Rect
import com.mangatranslator.bubble.BubbleType

/**
 * Mô tả vị trí và nội dung một ô dịch (bubble overlay) sẽ được render lên màn hình.
 * Tính toán trong buildLayout/computeLayouts, render trong BubbleOverlayRenderer.
 */
data class OverlayLayout(
    var x: Int,
    var y: Int,
    var w: Int,
    var h: Int,
    val text: String,
    val isDark: Boolean,
    var fontSize: Float = 6f,
    val bubbleH: Int = h,
    val isOval: Boolean = false,
    val isOcrMode: Boolean = false,
    val bubbleType: BubbleType = BubbleType.DIALOGUE,
    var padPx: Int = 0,
    var padYPx: Int = padPx,
    val maskBitmap: Bitmap? = null,
    val bubbleRect: Rect? = null,
    val borderGroupId: Int = -1,
    val inpaintedPatch: Bitmap? = null,
    val shapedLines: List<ShapedTextLine>? = null
)
