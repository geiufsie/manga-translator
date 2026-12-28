package com.mangatranslator.bubble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NestedBubbleFilterTest {

    @Test
    fun singleSmallInsideBig_removesSmallKeepsBig() {
        val big = BubbleBox(100, 100, 400, 400)
        val small = BubbleBox(150, 150, 300, 300)

        val removed = NestedBubbleFilter.findIndicesToRemove(listOf(big, small))
        assertEquals(setOf(1), removed)
    }

    @Test
    fun twoDisjointSmallsCoveringOver50Percent_removesBigKeepsBothSmalls() {
        val big = BubbleBox(100, 100, 500, 300) // 400x200 = 80,000
        val small1 = BubbleBox(110, 110, 295, 290) // 185x180 = 33,300
        val small2 = BubbleBox(305, 110, 490, 290) // 185x180 = 33,300 (sum = 66,600 > 50% of 80,000)

        val removed = NestedBubbleFilter.findIndicesToRemove(listOf(big, small1, small2))
        assertEquals(setOf(0), removed)
    }

    @Test
    fun twoDisjointSmallsCoveringUnder50Percent_keepsBigRemovesBothSmalls() {
        val big = BubbleBox(100, 100, 500, 500) // 400x400 = 160,000
        val small1 = BubbleBox(120, 120, 220, 220) // 10,000
        val small2 = BubbleBox(350, 350, 450, 450) // 10,000 (sum = 20,000 <= 50%)

        val removed = NestedBubbleFilter.findIndicesToRemove(listOf(big, small1, small2))
        // Must NEVER keep both big and smalls
        assertEquals(setOf(1, 2), removed)
    }

    @Test
    fun twoHeavilyOverlappingSmallsInsideBig_keepsBigRemovesBothSmalls() {
        val big = BubbleBox(100, 100, 500, 400) // 400x300 = 120,000
        val small1 = BubbleBox(130, 130, 380, 350) // overlaps small2 heavily
        val small2 = BubbleBox(200, 140, 450, 360)

        val removed = NestedBubbleFilter.findIndicesToRemove(listOf(big, small1, small2))
        // Cannot keep both big and overlapping smalls -> keep big, remove both smalls
        assertEquals(setOf(1, 2), removed)
    }

    @Test
    fun threeSmallsWithTwoDisjointCoveringOver50PercentAndOneOverlapping_keepsDisjointSmallsOnly() {
        val big = BubbleBox(100, 100, 500, 300) // 80,000
        val small1 = BubbleBox(110, 110, 295, 290) // 33,300
        val small2 = BubbleBox(305, 110, 490, 290) // 33,300
        val overlapSmall = BubbleBox(150, 150, 260, 250) // 11,000, overlaps small1

        val removed = NestedBubbleFilter.findIndicesToRemove(listOf(big, small1, small2, overlapSmall))
        assertEquals(setOf(0, 3), removed)
    }

    @Test
    fun twoEqualAreaBubblesOverlapping45Percent_neitherRemoved() {
        // Two 200x200 bubbles overlapping by 90px horizontally (45% overlap, identical area)
        val a = BubbleBox(100, 100, 300, 300)
        val b = BubbleBox(210, 100, 410, 300)

        val removed = NestedBubbleFilter.findIndicesToRemove(listOf(a, b))
        assertTrue("Equal-area 45% overlapping bubbles must not mutually eliminate", removed.isEmpty())
    }

    @Test
    fun fourOfNinePointsInside_notTreatedAsContained_requiresFiveOfNine() {
        val big = BubbleBox(0, 0, 200, 200)
        // Small box 80x80 placed so grid points at gx=0 (px=180) and gx=1 (px=200 -> outside since < right),
        // let's place small at [130, 130, 210, 210]:
        // grid x = 150 (in), 170 (in), 190 (in) -> Wait, 3*3=9.
        // Place small at [150, 150, 230, 230]:
        // grid x = 170 (in), 190 (in), 210 (out) -> 2 columns in
        // grid y = 170 (in), 190 (in), 210 (out) -> 2 rows in
        // Total inside = 2 * 2 = 4 / 9 points (< 5/9 required)!
        val small4of9 = BubbleBox(150, 150, 230, 230)

        val removed = NestedBubbleFilter.findIndicesToRemove(listOf(big, small4of9))
        assertTrue("4/9 points inside must NOT be treated as nested", removed.isEmpty())
    }

    @Test
    fun concaveMaskSampler_smallInEmptyCornerOfBigBbox_notRemoved() {
        // Big bbox is [0, 0, 300, 300], but its mask only covers the left half (x < 150)
        val big = BubbleBox(0, 0, 300, 300) { px, py -> px in 0 until 150 && py in 0 until 300 }
        val smallInEmptyHalf = BubbleBox(170, 50, 280, 160)

        val removed = NestedBubbleFilter.findIndicesToRemove(listOf(big, smallInEmptyHalf))
        assertTrue("Small bubble outside big's actual mask must be kept", removed.isEmpty())
    }

    @Test
    fun unionCrossesAnyBubble_blocksOutsideTextBridgeOverSpeechBubble() {
        val speechBubble = BubbleBox(200, 100, 360, 300) // area = 160 * 200 = 32,000
        val leftOutside = BubbleBox(140, 150, 195, 250)
        val rightOutside = BubbleBox(365, 150, 420, 250)

        // Union of leftOutside + rightOutside is [140, 150, 420, 250], which covers 160x100 = 16,000 (50% > 15%) of speechBubble!
        assertTrue(
            NestedBubbleFilter.unionCrossesAnyBubble(leftOutside, rightOutside, listOf(speechBubble))
        )

        // Two outside texts cleanly above the bubble (0% overlap with speechBubble) -> allowed
        val topOutside1 = BubbleBox(140, 20, 240, 80)
        val topOutside2 = BubbleBox(250, 20, 350, 80)
        assertFalse(
            NestedBubbleFilter.unionCrossesAnyBubble(topOutside1, topOutside2, listOf(speechBubble))
        )

        // Empty bubble list -> always allowed
        assertFalse(
            NestedBubbleFilter.unionCrossesAnyBubble(leftOutside, rightOutside, emptyList())
        )
    }

    @Test
    fun emptyAndSingleBox_returnsEmptySet() {
        assertTrue(NestedBubbleFilter.findIndicesToRemove(emptyList()).isEmpty())
        assertTrue(NestedBubbleFilter.findIndicesToRemove(listOf(BubbleBox(0, 0, 100, 100))).isEmpty())
    }
}
