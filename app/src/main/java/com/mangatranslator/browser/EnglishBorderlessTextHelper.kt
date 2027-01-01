package com.mangatranslator.browser

import com.mangatranslator.util.TextValidator

data class SimpleBox(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val area: Int get() = width * height
    val centerX: Int get() = (left + right) / 2
}

data class TextLineEntry(
    val box: SimpleBox,
    val text: String
)

/**
 * Pure-JVM helpers for English-only borderless text detection (floating English dialogue on
 * speedlines or busy artwork missed by the speech-bubble detector).
 * Never invoked in Japanese mode, so Japanese OCR/SFX behavior is completely untouched.
 */
object EnglishBorderlessTextHelper {

    /** Filters out Japanese SFX artifacts, punctuation noise, and thin vertical speedline slivers. */
    fun isLikelyEnglishSpeechLine(text: String, box: SimpleBox): Boolean {
        val cleaned = text.trim()
        if (!TextValidator.isValid(cleaned)) return false
        if (box.width < 12 || box.height < 10) return false
        // Reject ultra-thin vertical slivers (panel borders / speedlines)
        if (box.width < 40 && box.height > box.width * 5) return false

        var asciiLetters = 0
        var weirdChars = 0
        for (ch in cleaned) {
            if (ch.isWhitespace()) continue
            when {
                (ch in 'A'..'Z') || (ch in 'a'..'z') -> asciiLetters++
                ch == '\'' || ch == '’' || ch == '.' || ch == ',' || ch == '!' ||
                    ch == '?' || ch == '-' || ch == ':' || ch == ';' || ch == '"' ||
                    ch == '“' || ch == '”' || ch == '(' || ch == ')' || ch == '…' -> {
                    // Normal English dialogue punctuation (e.g. "SHE'S...", "I'M...")
                }
                else -> weirdChars++
            }
        }
        if (asciiLetters < 2) return false
        val denom = (asciiLetters + weirdChars).coerceAtLeast(1)
        val cleanRatio = asciiLetters.toFloat() / denom.toFloat()
        return cleanRatio >= 0.70f
    }

    /** Returns intersection area divided by the smaller box's area (`0f..1f`). */
    fun overlapRatio(a: SimpleBox, b: SimpleBox): Float {
        val ix = (minOf(a.right, b.right) - maxOf(a.left, b.left)).coerceAtLeast(0)
        val iy = (minOf(a.bottom, b.bottom) - maxOf(a.top, b.top)).coerceAtLeast(0)
        val inter = ix * iy
        if (inter <= 0) return 0f
        val minArea = minOf(a.area, b.area).coerceAtLeast(1)
        return inter.toFloat() / minArea.toFloat()
    }

    /** Joins vertically wrapped English lines and repairs trailing hyphenation (`BLOW-` + `JOB` -> `BLOWJOB`). */
    fun joinDeHyphenated(lines: List<String>): String {
        val sb = StringBuilder()
        for (raw in lines) {
            val part = raw.trim()
            if (part.isEmpty()) continue
            if (sb.isEmpty()) {
                sb.append(part)
                continue
            }
            val last = sb[sb.length - 1]
            val first = part[0]
            if (last == '-' && sb.length >= 2 && sb[sb.length - 2].isLetter() && first.isLetter()) {
                sb.deleteCharAt(sb.length - 1)
                sb.append(part)
            } else {
                sb.append(' ').append(part)
            }
        }
        return sb.toString().replace(Regex("\\s{2,}"), " ").trim()
    }

    /**
     * Merges vertically stacked borderless English text lines into natural reading blocks without
     * bridging across existing detected bubbles or exceeding [maxBlockWidthRatio] of the page.
     */
    fun mergeLinesIntoBlocks(
        rawLines: List<TextLineEntry>,
        existingBubbles: List<SimpleBox>,
        pageWidth: Int,
        maxBlockWidthRatio: Float = 0.48f
    ): List<TextLineEntry> {
        val filtered = rawLines.filter { entry ->
            isLikelyEnglishSpeechLine(entry.text, entry.box) &&
                existingBubbles.none { ex -> overlapRatio(entry.box, ex) > 0.35f }
        }
        if (filtered.isEmpty()) return emptyList()
        val maxBlockW = (pageWidth * maxBlockWidthRatio).toInt().coerceAtLeast(240)

        val n = filtered.size
        val parent = IntArray(n) { it }
        val compBox = Array(n) { filtered[it].box }

        fun find(x: Int): Int {
            var v = x
            while (parent[v] != v) {
                parent[v] = parent[parent[v]]
                v = parent[v]
            }
            return v
        }

        fun unionBox(a: SimpleBox, b: SimpleBox) = SimpleBox(
            left = minOf(a.left, b.left),
            top = minOf(a.top, b.top),
            right = maxOf(a.right, b.right),
            bottom = maxOf(a.bottom, b.bottom)
        )

        fun shouldMerge(a: SimpleBox, b: SimpleBox): Boolean {
            val horizOverlap = (minOf(a.right, b.right) - maxOf(a.left, b.left)).coerceAtLeast(0)
            val minW = minOf(a.width, b.width).coerceAtLeast(1)
            val avgH = ((a.height + b.height) * 0.5f).coerceAtLeast(12f)
            val gapY = maxOf(0, maxOf(a.top, b.top) - minOf(a.bottom, b.bottom))
            val maxGapY = maxOf(12, (avgH * 0.85f).toInt())
            if (gapY > maxGapY) return false
            val centerDistX = kotlin.math.abs(a.centerX - b.centerX)
            val aligned = (horizOverlap.toFloat() / minW) >= 0.35f || centerDistX <= maxOf(28, (avgH * 1.1f).toInt())
            if (!aligned) return false
            val merged = unionBox(a, b)
            if (merged.width > maxBlockW) return false
            // Never merge across an already-detected speech bubble
            if (existingBubbles.any { ex -> overlapRatio(merged, ex) > 0.30f }) return false
            return true
        }

        for (i in 0 until n) {
            for (j in i + 1 until n) {
                val ri = find(i)
                val rj = find(j)
                if (ri == rj) continue
                if (shouldMerge(filtered[i].box, filtered[j].box)) {
                    val merged = unionBox(compBox[ri], compBox[rj])
                    if (merged.width <= maxBlockW &&
                        existingBubbles.none { ex -> overlapRatio(merged, ex) > 0.30f }
                    ) {
                        parent[ri] = rj
                        compBox[rj] = merged
                    }
                }
            }
        }

        val groups = LinkedHashMap<Int, MutableList<TextLineEntry>>()
        for (i in 0 until n) {
            groups.getOrPut(find(i)) { ArrayList() }.add(filtered[i])
        }

        return groups.values.mapNotNull { members ->
            val sorted = members.sortedWith(compareBy({ it.box.top }, { it.box.left }))
            val mergedText = joinDeHyphenated(sorted.map { it.text })
            if (!TextValidator.isValid(mergedText)) return@mapNotNull null
            val b = SimpleBox(
                left = sorted.minOf { it.box.left },
                top = sorted.minOf { it.box.top },
                right = sorted.maxOf { it.box.right },
                bottom = sorted.maxOf { it.box.bottom }
            )
            // Skip stray 2-char borderless floating noise unless it's a real word/exclamation
            val lettersOnly = mergedText.count { (it in 'A'..'Z') || (it in 'a'..'z') }
            if (lettersOnly < 3) return@mapNotNull null
            TextLineEntry(b, mergedText)
        }
    }
}
