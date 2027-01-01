package com.mangatranslator.browser

import kotlin.math.roundToInt

data class VerticalTileRange(
    val top: Int,
    val bottom: Int
) {
    val height: Int get() = (bottom - top).coerceAtLeast(0)
}

/**
 * Pure-JVM helper for slicing ultra-tall Webtoon/Manhwa strip images into overlapping vertical
 * tiles so YOLO (`896x896`) and PP-OCRv5 (`maxSide=960`) preserve full horizontal text clarity.
 * Normal manga/comic page images bypass slicing completely (`shouldTile == false`).
 */
object VerticalTileSlicer {

    const val MIN_TILE_ASPECT_RATIO = 2.2f
    const val MIN_TILE_HEIGHT_PX = 1800

    /** Returns `true` only for ultra-tall vertical strip images that would shrink too far without tiling. */
    fun shouldTile(width: Int, height: Int): Boolean {
        if (width <= 0 || height <= 0) return false
        return height >= MIN_TILE_HEIGHT_PX && height.toFloat() > width.toFloat() * MIN_TILE_ASPECT_RATIO
    }

    /**
     * Computes overlapping vertical tile windows covering `[0, height)` completely.
     * The final tile is anchored flush to `height` so it never becomes a tiny sliver.
     */
    fun computeTileRanges(
        width: Int,
        height: Int,
        tileHeight: Int = (width * 1.6f).roundToInt().coerceIn(960, 1800),
        overlap: Int = (width * 0.22f).roundToInt().coerceIn(140, 240)
    ): List<VerticalTileRange> {
        if (width <= 0 || height <= 0) return emptyList()
        if (!shouldTile(width, height) || height <= tileHeight) {
            return listOf(VerticalTileRange(0, height))
        }
        val safeTileH = tileHeight.coerceAtLeast(256)
        val safeOverlap = overlap.coerceIn(0, safeTileH / 2)
        val stride = (safeTileH - safeOverlap).coerceAtLeast(1)

        val tiles = ArrayList<VerticalTileRange>()
        var top = 0
        while (top < height) {
            var bottom = top + safeTileH
            if (bottom >= height) {
                top = (height - safeTileH).coerceAtLeast(0)
                bottom = height
                if (tiles.isEmpty() || tiles.last().top != top || tiles.last().bottom != bottom) {
                    tiles.add(VerticalTileRange(top, bottom))
                }
                break
            }
            tiles.add(VerticalTileRange(top, bottom))
            top += stride
        }
        return tiles
    }

    /**
     * Suppresses duplicate detections produced inside overlapping tile seams while keeping the
     * higher-area (untruncated) detection. Returns the kept indices in ascending order.
     */
    fun deduplicateTiledBoxIndices(
        boxes: List<SimpleBox>,
        overlapThreshold: Float = 0.45f
    ): List<Int> {
        if (boxes.size <= 1) return List(boxes.size) { it }
        // Prefer larger area first so a full bubble beats a half-cut bubble at a tile edge
        val orderByArea = boxes.indices.sortedByDescending { boxes[it].area }
        val kept = ArrayList<Int>(boxes.size)
        for (idx in orderByArea) {
            val cand = boxes[idx]
            val isDup = kept.any { k ->
                EnglishBorderlessTextHelper.overlapRatio(cand, boxes[k]) >= overlapThreshold
            }
            if (!isDup) kept.add(idx)
        }
        kept.sort()
        return kept
    }
}
