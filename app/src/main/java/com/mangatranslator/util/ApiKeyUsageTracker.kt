package com.mangatranslator.util

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

data class KeyStats(
    val date: Long,
    val successes: Int,
    val failures: Int,
    val errors: List<String>
)

object ApiKeyUsageTracker {

    private val lock = Any()

    // In-memory Cooldown & Health Tracking
    private val keyCooldowns = ConcurrentHashMap<String, Long>()
    private val modelKeyCooldowns = ConcurrentHashMap<String, Long>()
    private val invalidKeys = ConcurrentHashMap.newKeySet<String>()

    data class CandidateKey(val originalIndex: Int, val key: String)

    private fun modelCooldownKey(apiKey: String, model: String): String = "$apiKey\u0000$model"

    private fun todayEpochDay(): Long =
        java.time.LocalDate.now().toEpochDay()

    internal const val STATS_PREFIX = "api_stats_v2_"
    private const val LEGACY_STATS_PREFIX = "api_stats_"

    private fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(input.toByteArray(Charsets.UTF_8))
        val hex = CharArray(digest.size * 2)
        val digits = "0123456789abcdef"
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            hex[i * 2] = digits[v ushr 4]
            hex[i * 2 + 1] = digits[v and 0x0F]
        }
        return String(hex)
    }

    internal fun getStorageKey(apiKey: String): String =
        "$STATS_PREFIX${sha256Hex(apiKey)}"

    private fun getLegacyStorageKey(apiKey: String): String =
        "$LEGACY_STATS_PREFIX$apiKey"

    /**
     * Migrates legacy plaintext `api_stats_<rawKey>` entries to hashed `api_stats_v2_<sha256>`
     * keys and removes every plaintext key entry from SharedPreferences.
     * Returns the number of legacy entries purged.
     */
    fun migrateLegacyStats(prefs: SharedPreferences): Int {
        synchronized(lock) {
            val legacyEntries = prefs.all.filterKeys { k ->
                k.startsWith(LEGACY_STATS_PREFIX) && !k.startsWith(STATS_PREFIX)
            }
            if (legacyEntries.isEmpty()) return 0
            val editor = prefs.edit()
            for ((legacyKey, value) in legacyEntries) {
                val rawApiKey = legacyKey.removePrefix(LEGACY_STATS_PREFIX)
                if (rawApiKey.isNotBlank() && value is String) {
                    val newKey = getStorageKey(rawApiKey)
                    if (!prefs.contains(newKey)) {
                        editor.putString(newKey, value)
                    }
                }
                editor.remove(legacyKey)
            }
            editor.apply()
            return legacyEntries.size
        }
    }

    /**
     * Removes persisted usage stats (including any legacy plaintext entry) and clears
     * in-memory cooldown/invalid state for the given API key.
     */
    fun removeStats(prefs: SharedPreferences, apiKey: String) {
        if (apiKey.isBlank()) return
        synchronized(lock) {
            clearKeyStatus(apiKey)
            prefs.edit()
                .remove(getStorageKey(apiKey))
                .remove(getLegacyStorageKey(apiKey))
                .apply()
        }
    }

    /**
     * Đặt thời gian cooldown cho key (ví dụ khi gặp 429 hoặc 504).
     * Khi truyền [model], cooldown chỉ áp dụng cho cặp (key, model) để không khóa nhầm model khác.
     */
    fun markCooldown(apiKey: String, durationMs: Long = 60_000L, model: String? = null) {
        if (apiKey.isBlank() || durationMs <= 0L) return
        val expiry = System.currentTimeMillis() + durationMs
        if (!model.isNullOrBlank()) {
            modelKeyCooldowns.merge(modelCooldownKey(apiKey, model), expiry) { existing, incoming ->
                maxOf(existing, incoming)
            }
        } else {
            keyCooldowns.merge(apiKey, expiry) { existing, incoming -> maxOf(existing, incoming) }
        }
    }

    /**
     * Đánh dấu key không hợp lệ (ví dụ khi gặp 401 hoặc 403).
     * Key sẽ bị xếp cuối cùng trong vòng xoay tua để tránh làm chậm translation pipeline.
     */
    fun markInvalid(apiKey: String) {
        if (apiKey.isBlank()) return
        invalidKeys.add(apiKey)
    }

    /**
     * Xóa trạng thái cooldown và invalid (ví dụ khi dịch thành công hoặc khi test key OK).
     * Nếu truyền [model], chỉ xóa cooldown của model đó + global để giữ nguyên cooldown 429 của model khác.
     */
    fun clearKeyStatus(apiKey: String, model: String? = null) {
        if (apiKey.isBlank()) return
        keyCooldowns.remove(apiKey)
        invalidKeys.remove(apiKey)
        if (!model.isNullOrBlank()) {
            modelKeyCooldowns.remove(modelCooldownKey(apiKey, model))
        } else {
            val prefix = "$apiKey\u0000"
            modelKeyCooldowns.keys.removeIf { it.startsWith(prefix) }
        }
    }

    fun isKeyInCooldown(apiKey: String, model: String? = null): Boolean {
        if (apiKey.isBlank()) return false
        val now = System.currentTimeMillis()
        val globalExp = keyCooldowns[apiKey]
        if (globalExp != null) {
            if (now < globalExp) return true
            keyCooldowns.remove(apiKey, globalExp)
        }
        if (!model.isNullOrBlank()) {
            val mk = modelCooldownKey(apiKey, model)
            val modelExp = modelKeyCooldowns[mk]
            if (modelExp != null) {
                if (now < modelExp) return true
                modelKeyCooldowns.remove(mk, modelExp)
            }
        }
        return false
    }

    fun isKeyInvalid(apiKey: String): Boolean {
        return apiKey.isNotBlank() && invalidKeys.contains(apiKey)
    }

    fun getCooldownExpiry(apiKey: String, model: String? = null): Long {
        val globalExp = keyCooldowns[apiKey] ?: 0L
        val modelExp = if (!model.isNullOrBlank()) modelKeyCooldowns[modelCooldownKey(apiKey, model)] ?: 0L else 0L
        return maxOf(globalExp, modelExp)
    }

    private data class PriorityKey(
        val originalIndex: Int,
        val key: String,
        val priority: Int,
        val cooldownExpiry: Long
    )

    /**
     * Trả về danh sách key theo thứ tự xoay tua thông minh:
     * 1. Key khả dụng (không cooldown, không invalid) theo đúng thứ tự round-robin bắt đầu từ [startIndex].
     * 2. Key đang trong cooldown (sắp xếp theo thời gian cooldown còn lại ít nhất lên trước).
     * 3. Key invalid (401/403) nằm cuối cùng.
     *
     * Đảm bảo: Không bao giờ bị kẹt chết ở 1 dead key; nếu tất cả key đều bị rate-limit thì
     * key sắp hết hạn rate-limit nhất sẽ được thử trước thay vì quăng lỗi ngay.
     */
    fun getCandidateKeys(keys: List<String>, startIndex: Int, model: String? = null): List<CandidateKey> {
        if (keys.isEmpty()) return emptyList()
        val safeStart = if (startIndex in keys.indices) startIndex else 0
        val now = System.currentTimeMillis()

        val list = keys.indices.map { offset ->
            val idx = (safeStart + offset) % keys.size
            val key = keys[idx]
            val isInv = isKeyInvalid(key)
            val expiry = getCooldownExpiry(key, model)
            val inCool = expiry > now

            val priority = when {
                !isInv && !inCool -> 0 // Available
                !isInv && inCool  -> 1 // In cooldown
                else              -> 2 // Invalid (401/403)
            }
            PriorityKey(idx, key, priority, if (inCool) expiry else 0L)
        }

        return list
            .sortedWith(compareBy({ it.priority }, { it.cooldownExpiry }))
            .map { CandidateKey(it.originalIndex, it.key) }
    }

    // Persistent Daily Stats

    fun getStats(prefs: SharedPreferences, apiKey: String): KeyStats {
        val today = todayEpochDay()
        if (apiKey.isBlank()) return KeyStats(today, 0, 0, emptyList())
        val storageKey = getStorageKey(apiKey)
        val jsonStr = prefs.getString(storageKey, null) ?: return KeyStats(today, 0, 0, emptyList())

        try {
            val json = JSONObject(jsonStr)
            val date = json.optLong("date", today)
            // Nếu là ngày mới khác với ngày lưu trong stats -> tự động reset về 0
            if (date != today) {
                return KeyStats(today, 0, 0, emptyList())
            }

            val successes = json.optInt("successes", 0)
            val failures = json.optInt("failures", 0)
            val errorsJson = json.optJSONArray("errors")
            val errors = mutableListOf<String>()
            if (errorsJson != null) {
                for (i in 0 until errorsJson.length()) {
                    val err = errorsJson.optString(i)
                    if (err.isNotBlank()) errors.add(err)
                }
            }

            return KeyStats(today, successes, failures, errors)

        } catch (e: Exception) {
            return KeyStats(today, 0, 0, emptyList())
        }
    }

    private fun saveStats(prefs: SharedPreferences, apiKey: String, stats: KeyStats) {
        val storageKey = getStorageKey(apiKey)
        val json = JSONObject().apply {
            put("date", stats.date)
            put("successes", stats.successes)
            put("failures", stats.failures)
            put("errors", JSONArray(stats.errors))
        }
        prefs.edit().putString(storageKey, json.toString()).apply()
    }

    fun recordSuccess(prefs: SharedPreferences, apiKey: String, model: String? = null) {
        if (apiKey.isBlank()) return
        synchronized(lock) {
            clearKeyStatus(apiKey, model)
            val today = todayEpochDay()
            val currentStats = getStats(prefs, apiKey)
            val baseSuccesses = if (currentStats.date == today) currentStats.successes else 0
            val newStats = KeyStats(
                date = today,
                successes = baseSuccesses + 1,
                failures = if (currentStats.date == today) currentStats.failures else 0,
                errors = emptyList()
            )
            saveStats(prefs, apiKey, newStats)
        }
    }

    fun clearErrors(prefs: SharedPreferences, apiKey: String) {
        if (apiKey.isBlank()) return
        synchronized(lock) {
            clearKeyStatus(apiKey)
            val currentStats = getStats(prefs, apiKey)
            saveStats(prefs, apiKey, currentStats.copy(errors = emptyList()))
        }
    }

    fun recordFailure(prefs: SharedPreferences, apiKey: String, errorMsg: String, model: String? = null) {
        if (apiKey.isBlank()) return
        val cleanCode = if (errorMsg.startsWith("E") && errorMsg.length in 4..5) {
            errorMsg
        } else {
            com.mangatranslator.model.ErrorCode.fromThrowable(Exception(errorMsg)).code
        }

        // Phân loại cooldown theo mã lỗi — lỗi server/model (E503, E400) không phạt cooldown lên key
        when (cleanCode) {
            "E429"         -> markCooldown(apiKey, 60_000L, model) // Rate limit / quota -> cooldown 60s (theo model nếu có)
            "E504"         -> markCooldown(apiKey, 15_000L)        // Network timeout -> cooldown 15s
            "E401", "E403" -> markInvalid(apiKey)                  // Sai key / hết hạn -> mark invalid
            "E503", "E400" -> { /* Lỗi hạ tầng / model — không phạt cooldown lên API key */ }
            else           -> markCooldown(apiKey, 15_000L, model) // Các lỗi tạm thời khác -> cooldown 15s
        }

        synchronized(lock) {
            val today = todayEpochDay()
            val currentStats = getStats(prefs, apiKey)
            val baseFailures = if (currentStats.date == today) currentStats.failures else 0
            val baseSuccesses = if (currentStats.date == today) currentStats.successes else 0

            val newErrors = if (currentStats.date == today) currentStats.errors.toMutableList() else mutableListOf()
            newErrors.remove(cleanCode)
            newErrors.add(0, cleanCode)
            if (newErrors.size > 5) {
                newErrors.removeAt(newErrors.size - 1)
            }
            val newStats = KeyStats(
                date = today,
                successes = baseSuccesses,
                failures = baseFailures + 1,
                errors = newErrors
            )
            saveStats(prefs, apiKey, newStats)
        }
    }
}


