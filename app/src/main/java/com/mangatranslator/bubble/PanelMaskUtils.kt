package com.mangatranslator.bubble

import kotlin.math.max
import kotlin.math.min

/**
 * Pure-Kotlin utilities for segmentation-mask-based panel overlap, NMS, and filtering.
 *
 * Dùng trực tiếp mask trong không gian proto (224×224) của YOLO26n-seg thay vì
 * bounding box chữ nhật, tránh loại nhầm các khung truyện chéo / hình thang / chữ L
 * có bounding box giao nhau nhưng mask thực tế không chồng lấp.
 */
internal object PanelMaskUtils {

    data class ProtoRect(val x1: Int, val y1: Int, val x2: Int, val y2: Int) {
        val width: Int get() = max(0, x2 - x1)
        val height: Int get() = max(0, y2 - y1)
        val area: Int get() = width * height
    }

    class PanelMask(
        val x1: Int,
        val y1: Int,
        val width: Int,
        val height: Int,
        val bits: BooleanArray,
        val area: Int
    ) {
        val x2: Int get() = x1 + width
        val y2: Int get() = y1 + height
    }

    /**
     * Candidate panel từ output YOLO26n-seg trước khi chạy Mask-NMS.
     * Mask được tính lazy khi cần so sánh để tiết kiệm CPU.
     */
    class MaskCandidate(
        val x1: Float,
        val y1: Float,
        val x2: Float,
        val y2: Float,
        val conf: Float,
        val coeffs: FloatArray,
        var mask: PanelMask? = null
    )

    /**
     * Tạo [PanelMask] nhị phân trong không gian proto [protoW]×[protoH],
     * cắt gọn theo bbox [x1, y1, x2, y2] trong tọa độ model [inputSize].
     * Pixel thuộc mask khi `dot(coeffs, protos[:, y, x]) > 0f` (sigmoid > 0.5).
     */
    fun buildMask(
        coeffs: FloatArray,
        protos: FloatArray,
        protoH: Int,
        protoW: Int,
        inputSize: Int,
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float
    ): PanelMask? {
        if (protoH <= 0 || protoW <= 0 || coeffs.isEmpty() || inputSize <= 0) return null
        val scaleX = protoW.toFloat() / inputSize
        val scaleY = protoH.toFloat() / inputSize
        val px1 = (x1 * scaleX).toInt().coerceIn(0, protoW - 1)
        val py1 = (y1 * scaleY).toInt().coerceIn(0, protoH - 1)
        val px2 = (x2 * scaleX).toInt().coerceIn(px1 + 1, protoW)
        val py2 = (y2 * scaleY).toInt().coerceIn(py1 + 1, protoH)
        val mW = px2 - px1
        val mH = py2 - py1
        if (mW <= 0 || mH <= 0) return null

        val protoSize = protoH * protoW
        val nCoeffs = coeffs.size
        val bits = BooleanArray(mW * mH)
        var area = 0
        for (my in 0 until mH) {
            val rowBase = (py1 + my) * protoW + px1
            val outBase = my * mW
            for (mx in 0 until mW) {
                var sum = 0f
                val pixIdx = rowBase + mx
                for (k in 0 until nCoeffs) {
                    sum += coeffs[k] * protos[k * protoSize + pixIdx]
                }
                if (sum > 0f) {
                    bits[outBase + mx] = true
                    area++
                }
            }
        }
        return PanelMask(px1, py1, mW, mH, bits, area)
    }

    /** Số pixel giao nhau giữa 2 mask. */
    fun maskIntersection(a: PanelMask, b: PanelMask): Int {
        val interL = max(a.x1, b.x1)
        val interT = max(a.y1, b.y1)
        val interR = min(a.x2, b.x2)
        val interB = min(a.y2, b.y2)
        if (interR <= interL || interB <= interT) return 0

        var count = 0
        for (y in interT until interB) {
            val rowA = (y - a.y1) * a.width - a.x1
            val rowB = (y - b.y1) * b.width - b.x1
            for (x in interL until interR) {
                if (a.bits[rowA + x] && b.bits[rowB + x]) {
                    count++
                }
            }
        }
        return count
    }

    /** Mask IoU = |A ∩ B| / |A ∪ B|. */
    fun maskIoU(a: PanelMask, b: PanelMask): Float {
        val inter = maskIntersection(a, b)
        if (inter == 0) return 0f
        val union = a.area + b.area - inter
        return if (union <= 0) 0f else inter.toFloat() / union.toFloat()
    }

    /** Tỷ lệ diện tích mask [inner] bị bao phủ bởi mask [outer]: |inner ∩ outer| / |inner|. */
    fun maskContainment(inner: PanelMask, outer: PanelMask): Float {
        if (inner.area <= 0) return 0f
        return maskIntersection(inner, outer).toFloat() / inner.area.toFloat()
    }

    /** Tỷ lệ pixel thuộc [mask] nằm bên trong hình chữ nhật [rect] (trong không gian proto). */
    fun maskOverlapWithRect(mask: PanelMask, rect: ProtoRect): Float {
        if (mask.area <= 0 || rect.area <= 0) return 0f
        val interL = max(mask.x1, rect.x1)
        val interT = max(mask.y1, rect.y1)
        val interR = min(mask.x2, rect.x2)
        val interB = min(mask.y2, rect.y2)
        if (interR <= interL || interB <= interT) return 0f

        var count = 0
        for (y in interT until interB) {
            val rowA = (y - mask.y1) * mask.width - mask.x1
            for (x in interL until interR) {
                if (mask.bits[rowA + x]) count++
            }
        }
        return count.toFloat() / mask.area.toFloat()
    }

    private fun boxesOverlap(a: MaskCandidate, b: MaskCandidate): Boolean =
        min(a.x2, b.x2) > max(a.x1, b.x1) && min(a.y2, b.y2) > max(a.y1, b.y1)

    private fun boxIoU(a: MaskCandidate, b: MaskCandidate): Float {
        val interW = max(0f, min(a.x2, b.x2) - max(a.x1, b.x1))
        val interH = max(0f, min(a.y2, b.y2) - max(a.y1, b.y1))
        val inter = interW * interH
        val areaA = max(0f, a.x2 - a.x1) * max(0f, a.y2 - a.y1)
        val areaB = max(0f, b.x2 - b.x1) * max(0f, b.y2 - b.y1)
        val union = areaA + areaB - inter
        return if (union <= 0f) 0f else inter / union
    }

    /**
     * NMS dựa trên Mask IoU (lazy build mask khi 2 bbox có giao nhau).
     * Fallback về box IoU nếu không có proto mask hoặc mask rỗng.
     */
    fun maskNms(
        candidates: List<MaskCandidate>,
        iouThreshold: Float,
        maskBuilder: (MaskCandidate) -> PanelMask?
    ): List<MaskCandidate> {
        if (candidates.isEmpty()) return emptyList()
        val sorted = candidates.sortedByDescending { it.conf }.toMutableList()
        val keep = mutableListOf<MaskCandidate>()
        while (sorted.isNotEmpty()) {
            val current = sorted.removeAt(0)
            if (current.mask == null) current.mask = maskBuilder(current)
            keep.add(current)

            val iter = sorted.iterator()
            while (iter.hasNext()) {
                val other = iter.next()
                // Fast reject: bbox không giao nhau thì mask chắc chắn không giao nhau
                if (!boxesOverlap(current, other)) continue

                val mCur = current.mask
                if (other.mask == null) other.mask = maskBuilder(other)
                val mOther = other.mask

                val overlap = if (mCur != null && mOther != null && mCur.area > 0 && mOther.area > 0) {
                    maskIoU(mCur, mOther)
                } else {
                    boxIoU(current, other)
                }
                if (overlap > iouThreshold) {
                    iter.remove()
                }
            }
        }
        return keep
    }

    /**
     * Lọc panel rác dựa trên mask:
     *  1. Sub-panel: mask p1 bị bao phủ > [subPanelOverlap] bởi panel có diện tích mask lớn hơn p2.
     *  2. Panel nằm trong bubble: mask p1 bị phủ > [panelInBubbleOverlap] bởi 1 bubble rect.
     * Trả về danh sách index hợp lệ trong [panels].
     */
    fun filterPanelIndicesByMask(
        panels: List<Pair<ProtoRect, PanelMask?>>,
        bubbleProtoRects: List<ProtoRect>,
        subPanelOverlap: Float,
        panelInBubbleOverlap: Float
    ): List<Int> {
        val valid = mutableListOf<Int>()
        for (i in panels.indices) {
            val (r1, m1) = panels[i]
            val area1 = if (m1 != null && m1.area > 0) m1.area else r1.area
            if (area1 <= 0) continue

            var isValid = true

            // 1. Sub-panel check
            for (j in panels.indices) {
                if (i == j) continue
                val (r2, m2) = panels[j]
                val area2 = if (m2 != null && m2.area > 0) m2.area else r2.area
                if (area2 > area1) {
                    val ratio = if (m1 != null && m2 != null && m1.area > 0 && m2.area > 0) {
                        maskContainment(m1, m2)
                    } else {
                        rectContainment(r1, r2)
                    }
                    if (ratio > subPanelOverlap) {
                        isValid = false
                        break
                    }
                }
            }

            // 2. Panel-in-bubble check
            if (isValid) {
                for (b in bubbleProtoRects) {
                    val ratio = if (m1 != null && m1.area > 0) {
                        maskOverlapWithRect(m1, b)
                    } else {
                        rectContainment(r1, b)
                    }
                    if (ratio > panelInBubbleOverlap) {
                        isValid = false
                        break
                    }
                }
            }

            if (isValid) valid.add(i)
        }
        return valid
    }

    private fun rectContainment(inner: ProtoRect, outer: ProtoRect): Float {
        if (inner.area <= 0) return 0f
        val iw = max(0, min(inner.x2, outer.x2) - max(inner.x1, outer.x1))
        val ih = max(0, min(inner.y2, outer.y2) - max(inner.y1, outer.y1))
        return (iw * ih).toFloat() / inner.area.toFloat()
    }
}
