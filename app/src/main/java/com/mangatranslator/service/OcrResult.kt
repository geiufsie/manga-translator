package com.mangatranslator.service

import android.graphics.Bitmap
import android.graphics.Rect
import com.mangatranslator.bubble.BubbleType

/**
 * Kết quả OCR cho một vùng ảnh (bubble hoặc outside text).
 * Đã được tách ra từ OverlayService để dùng chung trong các class con.
 */
data class OcrResult(
    val rect: Rect,
    val text: String,
    val isDark: Boolean = false,
    val bubbleType: BubbleType = BubbleType.DIALOGUE,
    val maskBitmap: Bitmap? = null,
    val borderGroupId: Int = -1,
    val inpaintedPatch: Bitmap? = null
)
