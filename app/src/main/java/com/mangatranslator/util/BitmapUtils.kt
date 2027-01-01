package com.mangatranslator.util

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import okhttp3.OkHttpClient
import org.json.JSONArray
import java.util.concurrent.TimeUnit

/**
 * Load a file from the app's assets directory as a byte array.
 *
 * Used to load ONNX model files into memory for OrtSession creation.
 *
 * @param context Application or service context.
 * @param filename Name of the file in the assets directory.
 * @return File contents as ByteArray.
 */
fun loadAssetAsBytes(context: Context, filename: String): ByteArray {
    return context.assets.open(filename).use { it.readBytes() }
}

/**
 * Shared OkHttpClient for all network calls in the app.
 * Reusing one instance avoids spawning redundant thread pools and connection pools.
 */
private val preferIpv4Dns = object : okhttp3.Dns {
    override fun lookup(hostname: String): List<java.net.InetAddress> {
        return okhttp3.Dns.SYSTEM.lookup(hostname).sortedBy { if (it is java.net.Inet4Address) 0 else 1 }
    }
}

/** Client chung cho API calls thông thường (Google Translate). */
val sharedHttpClient: OkHttpClient by lazy {
    OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .dns(preferIpv4Dns)
        .build()
}

/** Client cho LLM inference (Gemini, Groq) — cân bằng thời gian chờ generate và phát hiện nghẽn mạng nhanh.
 *  Disable redirects & SSL downgrades so API keys in custom headers (e.g. x-goog-api-key) are never forwarded elsewhere. */
val llmHttpClient: OkHttpClient by lazy {
    OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .followRedirects(false)
        .followSslRedirects(false)
        .dns(preferIpv4Dns)
        .build()
}



/** Detect dark bg via 4 corner patches — 4 JNI calls thay vì ~300 getPixel() riêng lẻ. */
fun Bitmap.isDark(threshold: Float = 0.20f): Boolean {
    if (width < 4 || height < 4) return false
    val pw = minOf(6, width); val ph = minOf(6, height)
    val patch = IntArray(pw * ph)
    var total = 0L; var count = 0

    fun addPatch(x: Int, y: Int) {
        getPixels(patch, 0, pw, x, y, pw, ph)
        for (i in 0 until pw * ph) {
            val p = patch[i]
            total += ((p shr 16) and 0xFF) + ((p shr 8) and 0xFF) + (p and 0xFF)
            count++
        }
    }

    addPatch(0,          0)           // top-left
    addPatch(width - pw, 0)           // top-right
    addPatch(0,          height - ph) // bottom-left
    addPatch(width - pw, height - ph) // bottom-right

    return count > 0 && (total / (count.toFloat() * 3 * 255)) < threshold
}

/** Binarize: bright pixels → black ink, dark → white paper. `invert=true` reverses direction. */
fun Bitmap.binarizeForOcr(threshold: Int = 128, invert: Boolean = false): Bitmap {
    val result = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val pixels = IntArray(width * height)
    getPixels(pixels, 0, width, 0, 0, width, height)
    val ink = 0xFF000000.toInt(); val paper = 0xFFFFFFFF.toInt()
    for (i in pixels.indices) {
        val p = pixels[i]
        val brightness = ((p shr 16 and 0xFF) + (p shr 8 and 0xFF) + (p and 0xFF)) / 3
        pixels[i] = if (if (invert) brightness < threshold else brightness > threshold) ink else paper
    }
    result.setPixels(pixels, 0, width, 0, 0, width, height)
    return result
}

/** Convenience alias: dark pixels → black ink. Equivalent to binarizeForOcr(invert = true). */
fun Bitmap.invertedBinarizeForOcr(threshold: Int = 128): Bitmap = binarizeForOcr(threshold, invert = true)

/**
 * Otsu's adaptive binarization — automatically finds the optimal threshold
 * from the image histogram. Handles VN semi-transparent/gradient backgrounds
 * where fixed threshold (128) fails.
 *
 * Auto-detects dark-bg (white text) vs light-bg (dark text) and picks
 * the correct ink direction.
 */
fun Bitmap.otsuAdaptiveBinarize(): Bitmap {
    val n = width * height
    val pixels = IntArray(n)
    getPixels(pixels, 0, width, 0, 0, width, height)

    // Pass 1: compute grayscale + histogram in one scan; reuse pixels[] for gray values
    // (eliminates separate gray IntArray — saves 4n bytes of heap per call)
    val hist = IntArray(256)
    var sumAll = 0L
    for (i in pixels.indices) {
        val p = pixels[i]
        val g = ((77  * ((p shr 16) and 0xFF) +
                  150 * ((p shr 8)  and 0xFF) +
                  29  *  (p         and 0xFF)) ushr 8).coerceIn(0, 255)
        pixels[i] = g; hist[g]++; sumAll += g
    }

    // Otsu's between-class variance maximization
    var sumB = 0L; var wB = 0L; var maxVar = 0.0; var threshold = 128
    val nL = n.toLong()
    for (t in 0..255) {
        wB += hist[t]; if (wB == 0L) continue
        val wF = nL - wB; if (wF == 0L) break
        sumB += t.toLong() * hist[t]
        val mB = sumB.toDouble() / wB
        val mF = (sumAll - sumB).toDouble() / wF
        val v = wB.toDouble() * wF * (mB - mF) * (mB - mF) / (nL * nL)
        if (v > maxVar) { maxVar = v; threshold = t }
    }

    val lightIsInk = (sumAll.toDouble() / nL) < threshold

    // Pass 2: binarize in-place — reuse pixels[] for output (eliminates out IntArray)
    val ink   = 0xFF000000.toInt()
    val paper = 0xFFFFFFFF.toInt()
    for (i in pixels.indices) {
        pixels[i] = if (if (lightIsInk) pixels[i] > threshold else pixels[i] <= threshold) ink else paper
    }

    val result = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    result.setPixels(pixels, 0, width, 0, 0, width, height)
    return result
}

/**
 * Binarize cục bộ (local adaptive) dùng integral image — O(n).
 *
 * Tại sao cần adaptive thay vì ngưỡng cố định (Otsu hoặc 128)?
 *   Bong bóng manga thường có nền gradient, bóng đổ, hoặc nền bán trong suốt.
 *   Ngưỡng toàn cục (global threshold) sẽ binarize sai ở vùng tối/sáng cục bộ.
 *   Local adaptive tính ngưỡng riêng cho mỗi pixel dựa trên vùng lân cận.
 *
 * Thuật toán:
 *   threshold(x,y) = mean(neighborhood(x,y)) - C
 *   pixel là ink nếu: gray(x,y) ≤ threshold(x,y)   (dark text trên nền sáng)
 *   hay ngược lại nếu lightIsInk (white text trên nền tối).
 *
 * Integral image trick (ảnh tích phân):
 *   ii[y][x] = sum của tất cả pixels trong hình chữ nhật (0,0)→(x,y).
 *   Tính toàn bộ ii trong O(n), sau đó tra cứu mean của bất kỳ hình chữ nhật nào
 *   trong O(1) bằng công thức: sum = ii[y2][x2] - ii[y1][x2] - ii[y2][x1] + ii[y1][x1].
 *   Nhờ vậy toàn bộ hàm vẫn O(n) dù phải tính mean cho mỗi pixel.
 *
 * Tham số:
 *   C = 8: bias trừ đi từ mean — đủ để loại noise sáng nhẹ, không bỏ sót nét mỏng.
 *          Tăng C → binarize ít hơn (bỏ noise nhỏ); giảm C → binarize nhiều hơn (nhạy hơn).
 *   radius = min(w,h)/8, clamp [5, 30px]: tỉ lệ với kích thước ảnh để xử lý đúng
 *            cả ảnh nhỏ (bóng nhỏ ~50px) lẫn ảnh lớn (upscaled).
 *
 * Auto-detect hướng ink:
 *   globalMean < 128 → nền tối (dark bg) → pixel sáng là ink (white text).
 *   globalMean ≥ 128 → nền sáng (light bg) → pixel tối là ink (dark text, trường hợp phổ biến).
 */
fun Bitmap.localAdaptiveBinarize(C: Int = 8): Bitmap {
    val w = width; val h = height; val n = w * h
    val pixels = IntArray(n)
    getPixels(pixels, 0, w, 0, 0, w, h)

    // Convert to grayscale in-place (BT.601 luma)
    for (i in pixels.indices) {
        val p = pixels[i]
        pixels[i] = (77 * ((p shr 16) and 0xFF) + 150 * ((p shr 8) and 0xFF) + 29 * (p and 0xFF)) ushr 8
    }

    // Integral image — (w+1)×(h+1) padded with zeros on top/left.
    // IntArray is safe for images up to ~2897×2897 (max sum = 255×2897²≈2.14B < Int.MAX_VALUE).
    // Manga bubble crops are always well below this; use IntArray for faster ARM arithmetic.
    val ii = IntArray((w + 1) * (h + 1))
    val stride = w + 1
    for (y in 1..h) {
        for (x in 1..w) {
            ii[y * stride + x] = pixels[(y - 1) * w + (x - 1)] +
                ii[(y - 1) * stride + x] + ii[y * stride + (x - 1)] -
                ii[(y - 1) * stride + (x - 1)]
        }
    }

    // Determine ink direction from global mean
    val globalMean = ii[h * stride + w] / n
    val lightIsInk = globalMean < 128   // dark bg → white text → light pixels are ink

    val r = (minOf(w, h) / 8).coerceIn(5, 30)
    val ink = 0xFF000000.toInt(); val paper = 0xFFFFFFFF.toInt()
    val out = IntArray(n)
    for (y in 0 until h) {
        val y1 = maxOf(0, y - r); val y2 = minOf(h, y + r + 1)
        for (x in 0 until w) {
            val x1 = maxOf(0, x - r); val x2 = minOf(w, x + r + 1)
            val area = (y2 - y1) * (x2 - x1)
            val sum = ii[y2 * stride + x2] - ii[y1 * stride + x2] -
                      ii[y2 * stride + x1] + ii[y1 * stride + x1]
            val mean = sum / area
            val gray = pixels[y * w + x]
            out[y * w + x] = when {
                lightIsInk  -> if (gray >= mean - C) ink else paper
                else        -> if (gray <= mean - C) ink else paper
            }
        }
    }

    val result = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    result.setPixels(out, 0, w, 0, 0, w, h)
    return result
}

/**
 * Làm sắc nét ảnh bằng 3×3 Laplacian kernel trước khi OCR.
 *
 * Kernel (convolution):
 *   [ 0, -1,  0]
 *   [-1,  5, -1]
 *   [ 0, -1,  0]
 *   center=5, 4 neighbors=-1, corners=0.
 *
 * Công thức: out = 5*center - top - bottom - left - right
 *   (rút gọn từ: out = center + (center - blur); blur ≈ mean of neighbors)
 *   Kết quả được clamp về [0, 255] để tránh overflow.
 *
 * Tại sao dùng sau upscale?
 *   Khi upscale bitmap bằng bilinear interpolation (Bitmap.createScaledBitmap),
 *   các pixel được nội suy làm mờ cạnh chữ. Laplacian phục hồi lại độ sắc nét,
 *   giúp OCR nhận dạng chính xác hơn, đặc biệt với font manga mảnh.
 *
 * Pixel biên (border) giữ nguyên giá trị gốc — không có đủ neighbors để tính convolution.
 */
fun Bitmap.sharpenForOcr(): Bitmap {
    val w = width; val h = height
    val pixels = IntArray(w * h)
    getPixels(pixels, 0, w, 0, 0, w, h)

    val out = IntArray(w * h)
    // Copy borders unchanged
    for (x in 0 until w) { out[x] = pixels[x]; out[(h - 1) * w + x] = pixels[(h - 1) * w + x] }
    for (y in 0 until h) { out[y * w] = pixels[y * w]; out[y * w + w - 1] = pixels[y * w + w - 1] }

    for (y in 1 until h - 1) {
        for (x in 1 until w - 1) {
            val idx = y * w + x
            val c = pixels[idx]; val n2 = pixels[idx - w]; val s2 = pixels[idx + w]
            val ww = pixels[idx - 1]; val e2 = pixels[idx + 1]
            fun ch(shift: Int): Int =
                (5 * ((c shr shift) and 0xFF) - ((n2 shr shift) and 0xFF) -
                 ((s2 shr shift) and 0xFF) - ((ww shr shift) and 0xFF) -
                 ((e2 shr shift) and 0xFF)).coerceIn(0, 255)
            out[idx] = 0xFF000000.toInt() or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
        }
    }
    val result = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    result.setPixels(out, 0, w, 0, 0, w, h)
    return result
}

/**
 * Kéo giãn độ tương phản (contrast stretching) — chuẩn hóa dải pixel về 0–255.
 *
 * Thuật toán O(2n): pass 1 tìm [lo, hi]; pass 2 map tuyến tính out = (in - lo) * 255 / range.
 *
 * Khi nào là no-op (trả về this, không tạo bitmap mới):
 *   - range < 10: ảnh gần như đơn sắc (ví dụ: ảnh trắng tinh, hoặc ảnh đã binarize) →
 *     kéo giãn sẽ khuếch đại noise lên mức cực đoan, gây hại hơn là có ích.
 *   - range > 220: ảnh đã có contrast tốt → kéo giãn thêm không có tác dụng đáng kể.
 *
 * Trường hợp hữu ích: manga scan cũ bị faded (nền vàng, mực nhạt) → range ~80–150 →
 * sau stretch nền trắng tinh, mực đen đậm → OCR nhận dạng chính xác hơn.
 *
 * Áp dụng độc lập theo kênh R/G/B (không phải grayscale) để giữ màu cho debug overlay.
 */
fun Bitmap.contrastStretch(): Bitmap {
    val w = width; val h = height; val n = w * h
    val pixels = IntArray(n)
    getPixels(pixels, 0, w, 0, 0, w, h)
    var lo = 255; var hi = 0
    for (p in pixels) {
        val g = ((p shr 16 and 0xFF) + (p shr 8 and 0xFF) + (p and 0xFF)) / 3
        if (g < lo) lo = g; if (g > hi) hi = g
    }
    val range = hi - lo
    // No-op: range quá nhỏ (ảnh đơn sắc) hoặc đã full-range → không cần stretch
    if (range < 10 || range > 220) return this
    val inv = 255f / range
    for (i in pixels.indices) {
        val p = pixels[i]
        val r = (((p shr 16 and 0xFF) - lo) * inv).toInt().coerceIn(0, 255)
        val g = (((p shr 8  and 0xFF) - lo) * inv).toInt().coerceIn(0, 255)
        val b = (((p        and 0xFF) - lo) * inv).toInt().coerceIn(0, 255)
        pixels[i] = 0xFF000000.toInt() or (r shl 16) or (g shl 8) or b
    }
    val result = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    result.setPixels(pixels, 0, w, 0, 0, w, h)
    return result
}

/**
 * Chuyển toàn bộ ảnh sang ảnh xám (grayscale) bằng Skia ColorMatrix (nhanh ~3–5 ms trên toàn màn hình).
 * Trả về bitmap mới ARGB_8888; caller tự recycle ảnh gốc nếu không dùng nữa.
 */
fun Bitmap.toGrayscale(): Bitmap {
    val out = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val canvas = android.graphics.Canvas(out)
    val paint = android.graphics.Paint().apply {
        colorFilter = android.graphics.ColorMatrixColorFilter(
            android.graphics.ColorMatrix().apply { setSaturation(0f) }
        )
    }
    canvas.drawBitmap(this, 0f, 0f, paint)
    return out
}

/** Mask a key for display: show only the last 4 chars (or fully mask short keys). */
fun maskApiKey(key: String): String {
    if (key.length <= 8) return "****"
    return "****" + key.takeLast(4)
}

private const val KEY_GEMINI_KEYS     = "gemini_api_keys"
private const val KEY_GEMINI_LEGACY   = "gemini_api_key"
private const val KEY_GROQ            = "groq_api_key"   // legacy single-key
private const val KEY_GROQ_KEYS       = "groq_api_keys"
private const val KEY_CLOUDFLARE_KEYS = "cloudflare_api_keys"
private const val KEY_NVIDIA_KEYS     = "nvidia_api_keys"

fun loadGeminiKeys(prefs: SharedPreferences): List<String> =
    loadKeysWithLegacyMigration(prefs, KEY_GEMINI_KEYS, KEY_GEMINI_LEGACY)

fun saveGeminiKeys(prefs: SharedPreferences, keys: List<String>) =
    saveSanitizedKeys(prefs, KEY_GEMINI_KEYS, keys)

fun loadGroqKeys(prefs: SharedPreferences): List<String> =
    loadKeysWithLegacyMigration(prefs, KEY_GROQ_KEYS, KEY_GROQ)

fun saveGroqKeys(prefs: SharedPreferences, keys: List<String>) =
    saveSanitizedKeys(prefs, KEY_GROQ_KEYS, keys)

private fun loadKeysWithLegacyMigration(
    prefs: SharedPreferences,
    prefKey: String,
    legacyKey: String
): List<String> {
    if (prefs.getString(prefKey, null) != null) {
        return loadSanitizedKeys(prefs, prefKey)
    }
    val legacy = prefs.getString(legacyKey, null)
    val safeLegacy = legacy?.let { ApiKeySanitizer.sanitizeOrNull(it) }
    if (safeLegacy != null) {
        val keys = listOf(safeLegacy)
        val migrated = runCatching { saveSanitizedKeys(prefs, prefKey, keys) }.isSuccess
        if (migrated) {
            prefs.edit().remove(legacyKey).apply()
        } else {
            android.util.Log.w("ApiKeyCrypto", "Legacy key migration deferred for $prefKey due to Keystore error")
        }
        return keys
    }
    return emptyList()
}

private fun loadSanitizedKeys(prefs: SharedPreferences, prefKey: String): List<String> {
    val raw = prefs.getString(prefKey, null) ?: return emptyList()
    val wasEncrypted = ApiKeyCrypto.isEncrypted(raw)
    val json = if (wasEncrypted) {
        ApiKeyCrypto.decrypt(raw) ?: run {
            android.util.Log.w("ApiKeyCrypto", "Stored keys for $prefKey could not be decrypted (Keystore invalidated or corrupted)")
            return emptyList()
        }
    } else raw
    val keys = runCatching {
        val arr = JSONArray(json)
        (0 until arr.length()).mapNotNull { ApiKeySanitizer.sanitizeOrNull(arr.optString(it)) }.distinct()
    }.getOrElse { return emptyList() }

    if (!wasEncrypted && ApiKeyCrypto.canEncrypt()) {
        runCatching { saveSanitizedKeys(prefs, prefKey, keys) }
            .onFailure { e ->
                android.util.Log.w("ApiKeyCrypto", "Failed to migrate plaintext keys for $prefKey: ${e.message}")
            }
    }
    return keys
}

private fun saveSanitizedKeys(prefs: SharedPreferences, prefKey: String, keys: List<String>) {
    val arr = JSONArray().also { a ->
        keys.mapNotNull { ApiKeySanitizer.sanitizeOrNull(it) }.distinct().forEach { a.put(it) }
    }
    val serialized = arr.toString()
    val stored = try {
        ApiKeyCrypto.encrypt(serialized)
    } catch (e: Exception) {
        android.util.Log.e("ApiKeyCrypto", "Failed to save encrypted keys for $prefKey: ${e.javaClass.simpleName}: ${e.message}", e)
        throw IllegalStateException("Không thể mã hóa API key bằng Android Keystore", e)
    }
    prefs.edit().putString(prefKey, stored).apply()
}

fun loadCloudflareKeys(prefs: SharedPreferences): List<String> =
    loadSanitizedKeys(prefs, KEY_CLOUDFLARE_KEYS)

fun saveCloudflareKeys(prefs: SharedPreferences, keys: List<String>) =
    saveSanitizedKeys(prefs, KEY_CLOUDFLARE_KEYS, keys)

fun loadNvidiaKeys(prefs: SharedPreferences): List<String> =
    loadSanitizedKeys(prefs, KEY_NVIDIA_KEYS)

fun saveNvidiaKeys(prefs: SharedPreferences, keys: List<String>) =
    saveSanitizedKeys(prefs, KEY_NVIDIA_KEYS, keys)


/** Cheap perceptual hash for frame-change detection in VN real-time mode.
 *  Downscales to 8×8 (1 hardware op + 1 JNI call) instead of 64 individual getPixels calls. */
fun Bitmap.quickHash(): Long {
    if (width < 1 || height < 1) return 0L
    val tw = minOf(width, 8); val th = minOf(height, 8)
    val t = if (tw < width || th < height) Bitmap.createScaledBitmap(this, tw, th, false) else this
    val p = IntArray(tw * th)
    t.getPixels(p, 0, tw, 0, 0, tw, th)
    if (t !== this) t.recycle()
    var h = 1L
    for (px in p) h = h * 31L + px
    return h
}

/**
 * Upscale thông minh: chỉ phóng to nếu ảnh thực sự nhỏ
 */
fun Bitmap.smartUpscale(): Bitmap {
    return when {
        height < 80 -> Bitmap.createScaledBitmap(this, width * 3, height * 3, true)
        height < 150 -> Bitmap.createScaledBitmap(this, width * 2, height * 2, true)
        else -> this // Do nothing, already large enough
    }
}
