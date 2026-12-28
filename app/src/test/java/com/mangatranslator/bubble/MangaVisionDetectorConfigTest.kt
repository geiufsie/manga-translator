package com.mangatranslator.bubble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MangaVisionDetectorConfigTest {

    @Test
    fun resolveYoloConfig_2BigCores_givesBubble2ThreadsAndPanel1BgThread() {
        // Helio G95 (2xA76 + 6xA55): Bubble uses both A76 cores; Panel runs 1 thread at bg priority (on idle A55)
        val cfg = MangaVisionDetector.resolveYoloConfig(bigCores = 2)
        assertEquals(2, cfg.bubbleThreads)
        assertEquals(1, cfg.panelThreads)
        assertTrue(cfg.panelBackgroundPriority)
    }

    @Test
    fun resolveYoloConfig_3BigCores_givesBubble3ThreadsAndPanel1BgThread() {
        val cfg = MangaVisionDetector.resolveYoloConfig(bigCores = 3)
        assertEquals(3, cfg.bubbleThreads)
        assertEquals(1, cfg.panelThreads)
        assertTrue(cfg.panelBackgroundPriority)
    }

    @Test
    fun resolveYoloConfig_5BigCores_givesBubble4ThreadsAndPanel1NormalThread() {
        // Snapdragon 8s Gen 3 (5 big cores): Bubble uses 4 big cores; Panel runs 1 normal-priority thread
        val cfg = MangaVisionDetector.resolveYoloConfig(bigCores = 5)
        assertEquals(4, cfg.bubbleThreads)
        assertEquals(1, cfg.panelThreads)
        assertFalse(cfg.panelBackgroundPriority)
    }

    @Test
    fun resolveYoloConfig_6BigCores_givesBubble4ThreadsAndPanel2Threads() {
        val cfg = MangaVisionDetector.resolveYoloConfig(bigCores = 6)
        assertEquals(4, cfg.bubbleThreads)
        assertEquals(2, cfg.panelThreads)
        assertFalse(cfg.panelBackgroundPriority)
    }

    @Test
    fun resolveYoloConfig_8BigCores_capsBubbleAt4AndPanelAt2() {
        val cfg = MangaVisionDetector.resolveYoloConfig(bigCores = 8)
        assertEquals(4, cfg.bubbleThreads)
        assertEquals(2, cfg.panelThreads)
        assertFalse(cfg.panelBackgroundPriority)
    }

    @Test
    fun resolveYoloConfig_clampsInvalidZeroOrNegative() {
        val cfg = MangaVisionDetector.resolveYoloConfig(bigCores = 0)
        assertEquals(1, cfg.bubbleThreads)
        assertEquals(1, cfg.panelThreads)
        assertTrue(cfg.panelBackgroundPriority)
    }

    @Test
    fun shouldRunPanel_skipsForZeroOrOneBubbleUnlessOcrTestMode() {
        assertFalse(MangaVisionDetector.shouldRunPanel(enablePanel = false, bubbleCount = 5, ocrOnlyMode = false))
        assertFalse(MangaVisionDetector.shouldRunPanel(enablePanel = false, bubbleCount = 5, ocrOnlyMode = true))
        assertFalse(MangaVisionDetector.shouldRunPanel(enablePanel = true, bubbleCount = 0, ocrOnlyMode = false))
        assertFalse(MangaVisionDetector.shouldRunPanel(enablePanel = true, bubbleCount = 1, ocrOnlyMode = false))
        assertTrue(MangaVisionDetector.shouldRunPanel(enablePanel = true, bubbleCount = 2, ocrOnlyMode = false))
        assertTrue(MangaVisionDetector.shouldRunPanel(enablePanel = true, bubbleCount = 1, ocrOnlyMode = true))
    }
}
