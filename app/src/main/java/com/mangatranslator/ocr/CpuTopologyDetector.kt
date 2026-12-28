package com.mangatranslator.ocr

import android.util.Log
import java.io.File

/**
 * Universal big-core CPU topology detector for Android ARM64 SoCs.
 *
 * Uses a 4-tier cascade so every Android SoC family (big.LITTLE 2+6 like Helio G95,
 * tri-cluster 1+4+3 like Snapdragon 8s Gen 3, 1+5+2 like 8 Gen 3, All-Big-Core like
 * Dimensity 9300/9400 & Snapdragon 8 Elite, Exynos, Tensor, and SELinux-restricted devices)
 * gets the exact performance-core count without stalling big cores on little-core barriers:
 *
 *  1. Kernel EAS `cpu_capacity` (`0..1024`, reflects true IPC × max frequency)
 *  2. `/proc/cpuinfo` ARM `CPU part` hex IDs (microarchitecture-exact)
 *  3. `cpuinfo_max_freq` cluster analysis (with All-Big-Core >= 2.2 GHz guard)
 *  4. Safe `availableProcessors / 2` fallback
 */
object CpuTopologyDetector {

    private const val TAG = "CpuTopology"

    /** Relative `cpu_capacity` threshold separating true little cores (~35-48%) from big/prime cores (~70-100%). */
    private const val CAPACITY_BIG_CORE_RATIO = 0.55

    /** Minimum clock (kHz) above which even the lowest cluster is considered performance-class (e.g. 8 Elite 3.53 GHz). */
    private const val ALL_BIG_MIN_FREQ_KHZ = 2_200_000L

    /** Known ARM / Qualcomm efficiency (little) core `CPU part` IDs from `/proc/cpuinfo`. */
    private val KNOWN_LITTLE_CPU_PARTS = setOf(
        0xd03, // Cortex-A53
        0xd04, // Cortex-A35
        0xd05, // Cortex-A55
        0xd46, // Cortex-A510
        0xd80, // Cortex-A520
        0xd88, // Cortex-A520AE
        0x801, // Kryo 260/280 Silver
        0x803, // Kryo 385 Silver
        0x805  // Kryo 485 Silver
    )

    data class CpuTopology(
        val totalCores: Int,
        val bigCores: Int,
        val source: String
    )

    @Volatile
    private var cachedTopology: CpuTopology? = null

    /** Pure JVM-testable topology resolver given already-read sysfs/proc signals. */
    internal fun resolveTopology(
        capacities: List<Int>,
        cpuParts: List<Int>,
        maxFreqsKhz: List<Long>,
        availableProcessors: Int = Runtime.getRuntime().availableProcessors()
    ): CpuTopology {
        val total = maxOf(
            availableProcessors.coerceAtLeast(1),
            capacities.size,
            cpuParts.size,
            maxFreqsKhz.size
        )

        // Tier 1: Kernel EAS cpu_capacity (best signal — accounts for IPC + clock on all SoCs)
        val validCaps = capacities.filter { it > 0 }
        if (validCaps.size >= 2) {
            val maxCap = validCaps.max()
            val threshold = maxCap * CAPACITY_BIG_CORE_RATIO
            val big = validCaps.count { it >= threshold }
            if (big > 0) {
                return CpuTopology(totalCores = total, bigCores = big, source = "cpu_capacity")
            }
        }

        // Tier 2: ARM CPU part IDs from /proc/cpuinfo (microarchitecture-exact)
        val validParts = cpuParts.filter { it > 0 }
        if (validParts.size >= 2) {
            val nonLittle = validParts.count { it !in KNOWN_LITTLE_CPU_PARTS }
            if (nonLittle > 0) {
                return CpuTopology(totalCores = total, bigCores = nonLittle, source = "cpu_part")
            }
        }

        // Tier 3: cpuinfo_max_freq cluster heuristic (handles Helio G95 2.00 vs 2.05 GHz AND All-Big-Core >= 2.2 GHz)
        val validFreqs = maxFreqsKhz.filter { it > 0L }
        if (validFreqs.size >= 2) {
            val minFreq = validFreqs.min()
            val maxFreq = validFreqs.max()
            val big = when {
                minFreq >= ALL_BIG_MIN_FREQ_KHZ -> validFreqs.size
                maxFreq > minFreq -> validFreqs.count { it > minFreq }
                else -> (validFreqs.size / 2).coerceAtLeast(2)
            }
            if (big > 0) {
                return CpuTopology(totalCores = total, bigCores = big, source = "max_freq")
            }
        }

        // Tier 4: Safe fallback when sysfs/proc are restricted
        val fallbackBig = (total / 2).coerceAtLeast(2).coerceAtMost(total)
        return CpuTopology(totalCores = total, bigCores = fallbackBig, source = "fallback")
    }

    /** Parse `CPU part : 0x...` entries from `/proc/cpuinfo` text. */
    internal fun parseCpuParts(cpuinfoText: String): List<Int> {
        val parts = mutableListOf<Int>()
        for (line in cpuinfoText.lineSequence()) {
            if (line.startsWith("CPU part", ignoreCase = true)) {
                val hex = line.substringAfter(':', "").trim().removePrefix("0x").removePrefix("0X")
                hex.toIntOrNull(16)?.let { parts.add(it) }
            }
        }
        return parts
    }

    fun detect(): CpuTopology {
        cachedTopology?.let { return it }

        val cpuDir = File("/sys/devices/system/cpu")
        val cpuDirs = cpuDir.listFiles { f -> f.isDirectory && f.name.matches(Regex("cpu\\d+")) }
            ?.sortedBy { it.name.removePrefix("cpu").toIntOrNull() ?: 0 }
            ?: emptyList()

        val capacities = cpuDirs.mapNotNull { d ->
            runCatching { File(d, "cpu_capacity").readText().trim().toInt() }.getOrNull()
        }
        val cpuParts = runCatching {
            parseCpuParts(File("/proc/cpuinfo").readText())
        }.getOrDefault(emptyList())
        val maxFreqs = cpuDirs.mapNotNull { d ->
            runCatching { File(d, "cpufreq/cpuinfo_max_freq").readText().trim().toLong() }.getOrNull()
        }

        val topo = resolveTopology(
            capacities = capacities,
            cpuParts = cpuParts,
            maxFreqsKhz = maxFreqs,
            availableProcessors = Runtime.getRuntime().availableProcessors()
        )
        cachedTopology = topo
        Log.i(TAG, "Detected CPU topology: total=${topo.totalCores}, bigCores=${topo.bigCores} (via ${topo.source})")
        return topo
    }

    /** Optimal ONNX intra-op thread count clamped to `[minThreads, maxThreads]`. */
    fun optimalThreads(minThreads: Int = 2, maxThreads: Int = 4): Int =
        detect().bigCores.coerceIn(minThreads, maxThreads)
}
