package com.mangatranslator.bubble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BubbleBorderMergeHelperTest {

    @Test
    fun sameTypeBubbles_alwaysShareBorderGroup() {
        val candidates = listOf(
            BubbleBorderMergeHelper.MergeCandidate(0, 0, 100, 100, BubbleType.DIALOGUE, isDark = false),
            BubbleBorderMergeHelper.MergeCandidate(80, 0, 180, 100, BubbleType.DIALOGUE, isDark = false),
            BubbleBorderMergeHelper.MergeCandidate(0, 120, 100, 220, BubbleType.NARRATIVE, isDark = false),
            BubbleBorderMergeHelper.MergeCandidate(80, 120, 180, 220, BubbleType.NARRATIVE, isDark = false)
        )
        val groups = BubbleBorderMergeHelper.computeBorderGroups(candidates)

        assertEquals(groups[0], groups[1])
        assertEquals(groups[2], groups[3])
    }

    @Test
    fun differentTypes_separatedAndNarrativeHasHigherZOrderThanDialogue() {
        val candidates = listOf(
            BubbleBorderMergeHelper.MergeCandidate(0, 0, 100, 100, BubbleType.DIALOGUE, isDark = false),
            BubbleBorderMergeHelper.MergeCandidate(60, 20, 160, 120, BubbleType.NARRATIVE, isDark = false),
            BubbleBorderMergeHelper.MergeCandidate(10, 10, 90, 90, BubbleType.DIALOGUE, isDark = true),
            BubbleBorderMergeHelper.MergeCandidate(20, 20, 100, 100, BubbleType.NARRATIVE, isDark = true)
        )
        val groups = BubbleBorderMergeHelper.computeBorderGroups(candidates)

        assertNotEquals(groups[0], groups[1])
        // Narrative group IDs must always be greater than Dialogue group IDs so Narrative border draws on top
        assertTrue(groups[1] > groups[0])
        assertTrue(groups[1] > groups[2])
        assertTrue(groups[3] > groups[0])
        assertTrue(groups[3] > groups[2])
    }

    @Test
    fun outBubbles_remainStandalone() {
        val candidates = listOf(
            BubbleBorderMergeHelper.MergeCandidate(0, 0, 100, 100, BubbleType.OUT),
            BubbleBorderMergeHelper.MergeCandidate(50, 0, 150, 100, BubbleType.OUT)
        )
        val groups = BubbleBorderMergeHelper.computeBorderGroups(candidates)
        assertEquals(BubbleBorderMergeHelper.GROUP_OUT, groups[0])
        assertEquals(BubbleBorderMergeHelper.GROUP_OUT, groups[1])
    }
}
