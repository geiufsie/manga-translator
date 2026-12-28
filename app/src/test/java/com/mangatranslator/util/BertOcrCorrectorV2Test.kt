package com.mangatranslator.util

import org.junit.Assert.assertEquals
import org.junit.Test

class BertOcrCorrectorV2Test {

    private val opTags = arrayOf("KEEP", "DELETE", "R_I", "R_m", "R_w", "R_!", "R_O")
    private val insTags = arrayOf("NONE", "I_ ", "I_'", "I_L")

    /**
     * Helper to build flat logit buffers `[seqLen * numClasses]` (with [CLS] at pos 0 and [SEP] at end).
     * Defaults every position to high-confidence KEEP (0) / NONE (0).
     */
    private fun buildLogits(
        len: Int,
        numClasses: Int,
        overrides: Map<Int, Pair<Int, Float>> = emptyMap(),
        defaultScore: Float = 8.0f
    ): FloatArray {
        val seqLen = len + 2
        val buf = FloatArray(seqLen * numClasses) { 0f }
        for (p in 0 until seqLen) {
            buf[p * numClasses + 0] = defaultScore
        }
        overrides.forEach { (charIdx, pair) ->
            val pos = charIdx + 1
            val (classIdx, logitVal) = pair
            // Reset default KEEP/NONE to 0f and set desired class logit
            buf[pos * numClasses + 0] = 0f
            buf[pos * numClasses + classIdx] = logitVal
        }
        return buf
    }

    @Test
    fun simultaneousReplaceAndInsert_fixesMergedComicPhraseInOnePass() {
        // "1DONTKNOW" -> "I DON'T KNOW"
        // idx 0 ('1'): op=R_I (2) + ins=I_  (1)  -> "I "
        // idx 3 ('N'): op=KEEP(0) + ins=I_' (2)  -> "N'"
        // idx 4 ('T'): op=KEEP(0) + ins=I_  (1)  -> "T "
        val noisy = "1DONTKNOW"
        val opLogits = buildLogits(noisy.length, opTags.size, mapOf(0 to (2 to 10f)))
        val insLogits = buildLogits(
            noisy.length,
            insTags.size,
            mapOf(0 to (1 to 10f), 3 to (2 to 10f), 4 to (1 to 10f))
        )

        val out = BertOcrCorrector.decodeDualHead(
            noisyHead = noisy,
            opLogits = opLogits,
            insLogits = insLogits,
            opTags = opTags,
            insTags = insTags,
            opConfThreshold = 0.75f,
            insConfThreshold = 0.75f
        )
        assertEquals("I DON'T KNOW", out)
    }

    @Test
    fun glyphMergeAndCtcDropAndSplitWord_allFixedCleanly() {
        // "rn" -> "m" (r->R_m, n->DELETE), "HELO" -> "HELLO" (L->ins I_L), "S TOP" -> "STOP" (' '->DELETE)
        val noisy = "rn HELO S TOP"
        val opLogits = buildLogits(
            noisy.length,
            opTags.size,
            mapOf(
                0 to (3 to 10f), // 'r' -> R_m
                1 to (1 to 10f), // 'n' -> DELETE
                9 to (1 to 10f)  // ' ' between S and TOP -> DELETE
            )
        )
        val insLogits = buildLogits(
            noisy.length,
            insTags.size,
            mapOf(5 to (3 to 10f)) // 'L' -> I_L
        )

        val out = BertOcrCorrector.decodeDualHead(
            noisyHead = noisy,
            opLogits = opLogits,
            insLogits = insLogits,
            opTags = opTags,
            insTags = insTags
        )
        assertEquals("m HELLO STOP", out)
    }

    @Test
    fun confidenceGuard_preservesRomajiAndSfxWhenUncertain() {
        // Uncertain prediction on "SENPAI": logit 0.8 vs six 0.0 classes -> softmax ~ 0.27 < 0.75
        // Guard MUST revert to KEEP & NONE, preserving "SENPAI" untouched.
        val clean = "SENPAI"
        val opLogits = buildLogits(clean.length, opTags.size, mapOf(2 to (3 to 0.8f)))
        val insLogits = buildLogits(clean.length, insTags.size, mapOf(2 to (1 to 0.8f)))

        val out = BertOcrCorrector.decodeDualHead(
            noisyHead = clean,
            opLogits = opLogits,
            insLogits = insLogits,
            opTags = opTags,
            insTags = insTags,
            opConfThreshold = 0.75f,
            insConfThreshold = 0.75f
        )
        assertEquals("SENPAI", out)
    }

    @Test
    fun confidenceGuard_allowsHighConfidenceEdits() {
        // "WHATI" -> "WHAT!" (idx 4: R_! with high logit 9.0 -> softmax > 0.99 >= 0.75)
        val noisy = "WHATI"
        val opLogits = buildLogits(noisy.length, opTags.size, mapOf(4 to (5 to 9.0f)))
        val insLogits = buildLogits(noisy.length, insTags.size)

        val out = BertOcrCorrector.decodeDualHead(
            noisyHead = noisy,
            opLogits = opLogits,
            insLogits = insLogits,
            opTags = opTags,
            insTags = insTags,
            opConfThreshold = 0.75f,
            insConfThreshold = 0.75f
        )
        assertEquals("WHAT!", out)
    }

    @Test
    fun preservesMixedCaseUntouched() {
        val mixed = "Wait, WHAT?! It's 0K!"
        // Only fix '0' at idx 18 -> 'O'
        val opLogits = buildLogits(mixed.length, opTags.size, mapOf(18 to (6 to 10.0f)))
        val insLogits = buildLogits(mixed.length, insTags.size)

        val out = BertOcrCorrector.decodeDualHead(
            noisyHead = mixed,
            opLogits = opLogits,
            insLogits = insLogits,
            opTags = opTags,
            insTags = insTags
        )
        assertEquals("Wait, WHAT?! It's OK!", out)
    }
}
