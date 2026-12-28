package com.mangatranslator.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PipelineStateControllerTest {

    @Test
    fun clampMonotonicPercent_neverMovesBackwardsAndStaysInBounds() {
        assertEquals(0, PipelineStateController.clampMonotonicPercent(0, -10))
        assertEquals(35, PipelineStateController.clampMonotonicPercent(0, 35))
        assertEquals(35, PipelineStateController.clampMonotonicPercent(35, 20))
        assertEquals(100, PipelineStateController.clampMonotonicPercent(80, 140))
    }

    @Test
    fun mapStageProgress_interpolatesLinearlyAcrossStageBounds() {
        assertEquals(18, PipelineStateController.mapStageProgress(0, 10, 18, 46))
        assertEquals(32, PipelineStateController.mapStageProgress(5, 10, 18, 46))
        assertEquals(46, PipelineStateController.mapStageProgress(10, 10, 18, 46))
        assertEquals(46, PipelineStateController.mapStageProgress(15, 10, 18, 46))
        assertEquals(46, PipelineStateController.mapStageProgress(0, 0, 18, 46))
    }

    @Test
    fun computeNextCreepTarget_easesAsymptoticallyWithoutStallingEarlyAtCeiling() {
        var cur = 54f
        val ceiling = 90f
        // Simulate 2.5s in 60fps steps: should progress smoothly without slamming into ceiling yet
        for (i in 0 until 150) {
            val next = PipelineStateController.computeNextCreepTarget(cur, ceiling, 1f / 60f)
            assertTrue(next >= cur && next <= ceiling)
            cur = next
        }
        assertTrue("Expected gradual easing (~72-76%), got $cur", cur in 70f..78f)

        // Simulate long wait (another 12s): continues climbing but never overshoots ceiling
        for (i in 0 until 720) {
            cur = PipelineStateController.computeNextCreepTarget(cur, ceiling, 1f / 60f)
        }
        assertTrue("Expected convergence close to ceiling without overshoot, got $cur", cur in 88f..ceiling)

        // Snaps when within 0.05% of ceiling and never moves past ceiling
        assertEquals(90f, PipelineStateController.computeNextCreepTarget(89.97f, 90f, 1f / 60f), 0.0001f)
        assertEquals(95f, PipelineStateController.computeNextCreepTarget(95f, 90f, 1f / 60f), 0.0001f)
    }
}
