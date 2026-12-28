package com.mangatranslator.bubble

import android.graphics.Bitmap
import android.graphics.Rect

enum class BubbleType {
    DIALOGUE,    // round/oval speech bubble -> spoken dialogue
    NARRATIVE,   // rectangular box -> narration or thought
    OUT          // wide caption bar / text outside bubble area
}

data class DetectedBubble(
    val rect: Rect,
    val croppedBitmap: Bitmap,
    val bubbleType: BubbleType = BubbleType.DIALOGUE,
    val maskBitmap: Bitmap? = null   // semi-transparent colored mask for debug overlay
)
