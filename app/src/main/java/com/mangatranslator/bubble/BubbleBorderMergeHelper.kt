package com.mangatranslator.bubble

import android.graphics.Bitmap
import android.graphics.Rect

/**
 * Phân nhóm `borderGroupId` để gộp viền giữa các bóng thoại cùng loại và phân tách bóng khác loại:
 *
 * - Các bóng **cùng loại** (`DIALOGUE` với `DIALOGUE`, `NARRATIVE` với `NARRATIVE`, cùng tông nền sáng/tối)
 *   dùng chung `borderGroupId` → chia sẻ chung `(strokeLayer, fillLayer)` để tự động gộp mượt viền giao nhau.
 * - Các bóng **khác loại** (`DIALOGUE` giao `NARRATIVE`) nằm ở 2 nhóm khác nhau.
 * - Thứ tự tầng vẽ (Z-order tăng dần theo `borderGroupId`):
 *   `OUT (-1) < DIALOGUE (0, 1) < NARRATIVE (2, 3)`
 *   → khi `DIALOGUE` và `NARRATIVE` chồng lên nhau, **viền của bóng `NARRATIVE` luôn nằm trên** và cắt ranh giới.
 */
object BubbleBorderMergeHelper {

    const val GROUP_OUT             = -1
    const val GROUP_DIALOGUE_LIGHT  = 0
    const val GROUP_DIALOGUE_DARK   = 1
    const val GROUP_NARRATIVE_LIGHT = 2
    const val GROUP_NARRATIVE_DARK  = 3

    data class MergeCandidate(
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
        val bubbleType: BubbleType,
        val isDark: Boolean = false
    ) {
        val width: Int get() = right - left
        val height: Int get() = bottom - top
    }

    fun groupIdFor(bubbleType: BubbleType, isDark: Boolean = false): Int = when (bubbleType) {
        BubbleType.DIALOGUE  -> if (isDark) GROUP_DIALOGUE_DARK else GROUP_DIALOGUE_LIGHT
        BubbleType.NARRATIVE -> if (isDark) GROUP_NARRATIVE_DARK else GROUP_NARRATIVE_LIGHT
        BubbleType.OUT       -> GROUP_OUT
    }

    fun fromRects(
        rects: List<Rect>,
        types: List<BubbleType>,
        darkFlags: List<Boolean>,
        @Suppress("UNUSED_PARAMETER") bitmap: Bitmap? = null
    ): IntArray = IntArray(rects.size) { i ->
        groupIdFor(types[i], darkFlags.getOrElse(i) { false })
    }

    fun computeBorderGroups(
        candidates: List<MergeCandidate>,
        @Suppress("UNUSED_PARAMETER") bitmap: Bitmap? = null
    ): IntArray = IntArray(candidates.size) { i ->
        groupIdFor(candidates[i].bubbleType, candidates[i].isDark)
    }

    fun computeBorderGroups(
        candidates: List<MergeCandidate>,
        @Suppress("UNUSED_PARAMETER") imgW: Int,
        @Suppress("UNUSED_PARAMETER") imgH: Int,
        @Suppress("UNUSED_PARAMETER") lumaAt: (x: Int, y: Int) -> Int
    ): IntArray = computeBorderGroups(candidates)
}
