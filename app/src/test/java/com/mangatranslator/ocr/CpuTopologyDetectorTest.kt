package com.mangatranslator.ocr

import org.junit.Assert.assertEquals
import org.junit.Test

class CpuTopologyDetectorTest {

    @Test
    fun `Tier 1 cpu_capacity accurately classifies Helio G95, 8s Gen 3, 8 Gen 3, and All-Big-Core flagships`() {
        // Realme 7 Helio G95: 6x 435 (A55) + 2x 1024 (A76) -> 2 big cores
        val helioG95 = CpuTopologyDetector.resolveTopology(
            capacities = listOf(435, 435, 435, 435, 435, 435, 1024, 1024),
            cpuParts = emptyList(),
            maxFreqsKhz = listOf(2000000, 2000000, 2000000, 2000000, 2000000, 2000000, 2050000, 2050000),
            availableProcessors = 8
        )
        assertEquals(2, helioG95.bigCores)
        assertEquals("cpu_capacity", helioG95.source)

        // Xiaomi Snapdragon 8s Gen 3: 3x 380 (A520) + 4x 873 (A720) + 1x 1024 (X4) -> 5 big cores
        val sd8sGen3 = CpuTopologyDetector.resolveTopology(
            capacities = listOf(380, 380, 380, 873, 873, 873, 873, 1024),
            cpuParts = emptyList(),
            maxFreqsKhz = emptyList(),
            availableProcessors = 8
        )
        assertEquals(5, sd8sGen3.bigCores)
        assertEquals("cpu_capacity", sd8sGen3.source)

        // All-Big-Core Dimensity 9300 / Snapdragon 8 Elite: 6x 820 + 2x 1024 -> all 8 big cores!
        val sd8Elite = CpuTopologyDetector.resolveTopology(
            capacities = listOf(820, 820, 820, 820, 820, 820, 1024, 1024),
            cpuParts = emptyList(),
            maxFreqsKhz = listOf(3530000, 3530000, 3530000, 3530000, 3530000, 3530000, 4320000, 4320000),
            availableProcessors = 8
        )
        assertEquals(8, sd8Elite.bigCores)
        assertEquals("cpu_capacity", sd8Elite.source)
    }

    @Test
    fun `Tier 2 ARM CPU part distinguishes little vs big cores when cpu_capacity is absent`() {
        // 6x Cortex-A55 (0xd05) + 2x Cortex-A76 (0xd0b)
        val g95 = CpuTopologyDetector.resolveTopology(
            capacities = emptyList(),
            cpuParts = listOf(0xd05, 0xd05, 0xd05, 0xd05, 0xd05, 0xd05, 0xd0b, 0xd0b),
            maxFreqsKhz = emptyList(),
            availableProcessors = 8
        )
        assertEquals(2, g95.bigCores)
        assertEquals("cpu_part", g95.source)

        // Dimensity 9300: 4x A720 (0xd81) + 4x X4 (0xd82) -> all 8 big cores
        val d9300 = CpuTopologyDetector.resolveTopology(
            capacities = emptyList(),
            cpuParts = listOf(0xd81, 0xd81, 0xd81, 0xd81, 0xd82, 0xd82, 0xd82, 0xd82),
            maxFreqsKhz = emptyList(),
            availableProcessors = 8
        )
        assertEquals(8, d9300.bigCores)
        assertEquals("cpu_part", d9300.source)
    }

    @Test
    fun `Tier 3 max_freq handles Helio G95 AND All-Big-Core 8 Elite without dropping 8 Elite to 2`() {
        // Helio G95 via freq only: min=2.00GHz (< 2.2GHz), max=2.05GHz -> 2 big cores
        val g95 = CpuTopologyDetector.resolveTopology(
            capacities = emptyList(),
            cpuParts = emptyList(),
            maxFreqsKhz = listOf(2000000, 2000000, 2000000, 2000000, 2000000, 2000000, 2050000, 2050000),
            availableProcessors = 8
        )
        assertEquals(2, g95.bigCores)
        assertEquals("max_freq", g95.source)

        // Snapdragon 8 Elite via freq only: min=3.53GHz (>= 2.2GHz) -> all 8 cores are performance cores
        val elite = CpuTopologyDetector.resolveTopology(
            capacities = emptyList(),
            cpuParts = emptyList(),
            maxFreqsKhz = listOf(3530000, 3530000, 3530000, 3530000, 3530000, 3530000, 4320000, 4320000),
            availableProcessors = 8
        )
        assertEquals(8, elite.bigCores)
        assertEquals("max_freq", elite.source)
    }

    @Test
    fun `Tier 4 fallback and parseCpuParts work safely under SELinux restrictions`() {
        val fb = CpuTopologyDetector.resolveTopology(emptyList(), emptyList(), emptyList(), availableProcessors = 8)
        assertEquals(4, fb.bigCores)
        assertEquals("fallback", fb.source)

        val sample = """
            processor	: 0
            CPU part	: 0xd05
            processor	: 1
            CPU part	: 0xd0b
        """.trimIndent()
        assertEquals(listOf(0xd05, 0xd0b), CpuTopologyDetector.parseCpuParts(sample))
    }
}
