package com.mangatranslator.model

import com.mangatranslator.translate.QuotaExceededException
import com.mangatranslator.translate.TranslationException

/**
 * Clean, comprehensive set of custom error codes for Manga Translator failure scenarios:
 *
 * Code convention:
 * - E0xx: General / System / Model Initialization
 * - E1xx: Screen Capture / VirtualDisplay / Permissions
 * - E2xx: Bubble / Panel / Text Detection
 * - E3xx: OCR Engine / Recognition
 * - E4xx: API Authentication / Quota / Rate Limits (aligned with HTTP 4xx)
 * - E5xx: Translation Pipeline / Server / Network / Parsing (aligned with HTTP 5xx)
 * - E9xx: Unexpected / Unknown
 */
enum class ErrorCode(val code: String, val message: String) {
    // Model / Initialization
    MODEL_LOADING("E001", "Model đang tải"),

    // Screen Capture
    CAPTURE_FAILED("E101", "Chụp màn hình thất bại"),
    PROJECTION_STOPPED("E102", "Dịch vụ chụp màn hình đã dừng"),

    // Detection
    DETECTOR_FAILED("E201", "Lỗi nhận dạng bong bóng/khung tranh"),
    NO_DETECTION("E202", "Không tìm thấy vùng văn bản"),

    // OCR
    OCR_INIT_FAILED("E301", "Khởi tạo OCR thất bại"),
    OCR_FAILED("E302", "Lỗi nhận dạng chữ"),
    OCR_EMPTY("E303", "Không nhận dạng được văn bản"),
    TEXT_INVALID("E304", "Văn bản không hợp lệ hoặc chỉ có nhiễu"),

    // Auth & Quota (4xx)
    BAD_REQUEST("E400", "Yêu cầu không hợp lệ"),
    NO_API_KEY("E401", "Chưa cài đặt API key"),
    AUTH_FAILED("E403", "API key không hợp lệ hoặc bị từ chối"),
    QUOTA_EXCEEDED("E429", "Vượt giới hạn request hoặc hết quota"),

    // Translation & Server (5xx)
    TRANSLATION_FAILED("E500", "Dịch thuật thất bại"),
    SERVER_ERROR("E503", "Máy chủ dịch quá tải hoặc gặp sự cố"),
    NETWORK_TIMEOUT("E504", "Hết thời gian chờ kết nối mạng"),
    PARSE_ERROR("E505", "Lỗi xử lý kết quả trả về từ API"),

    // Unknown
    UNKNOWN("E999", "Lỗi không xác định");

    companion object {
        fun fromHttpCode(httpCode: Int, message: String? = null): ErrorCode {
            return when (httpCode) {
                400, 404 -> BAD_REQUEST
                401 -> if (message?.contains("Chưa cài", ignoreCase = true) == true) NO_API_KEY else AUTH_FAILED
                403 -> AUTH_FAILED
                429, 456 -> QUOTA_EXCEEDED
                500, 502, 503 -> SERVER_ERROR
                504 -> NETWORK_TIMEOUT
                else -> if (httpCode in 400..499) AUTH_FAILED else if (httpCode in 500..599) SERVER_ERROR else TRANSLATION_FAILED
            }
        }

        private fun classifyByMessage(msg: String): ErrorCode = when {
            msg.contains("capture") || msg.contains("screenshot") || msg.contains("virtualdisplay") -> CAPTURE_FAILED
            msg.contains("projection") -> PROJECTION_STOPPED
            msg.contains("detector") || msg.contains("yolo") || msg.contains("bubble") -> DETECTOR_FAILED
            msg.contains("ocr") || msg.contains("tess") -> OCR_FAILED
            msg.contains("quota") || msg.contains("429") || msg.contains("rate limit") -> QUOTA_EXCEEDED
            msg.contains("401") || msg.contains("403") || (msg.contains("key") && (msg.contains("không hợp lệ") || msg.contains("invalid"))) -> AUTH_FAILED
            msg.contains("chưa cài") || msg.contains("no api key") -> NO_API_KEY
            msg.contains("400") || msg.contains("bad request") || msg.contains("404") || msg.contains("not found") -> BAD_REQUEST
            msg.contains("timeout") || msg.contains("timed out") -> NETWORK_TIMEOUT
            msg.contains("500") || msg.contains("502") || msg.contains("503") ||
                msg.contains("overloaded") || msg.contains("bad gateway") ||
                msg.contains("internal server error") || msg.contains("service unavailable") -> SERVER_ERROR
            msg.contains("json") || msg.contains("parse") -> PARSE_ERROR
            else -> UNKNOWN
        }

        fun fromThrowable(t: Throwable?): ErrorCode {
            if (t == null) return UNKNOWN
            val unwrapped = if (t is RuntimeException && t !is TranslationException && t.cause != null) t.cause!! else t
            return when (unwrapped) {
                is QuotaExceededException -> QUOTA_EXCEEDED
                is TranslationException -> fromHttpCode(unwrapped.httpCode, unwrapped.message)
                is java.net.SocketTimeoutException -> NETWORK_TIMEOUT
                is java.net.ConnectException,
                is java.net.UnknownHostException -> NETWORK_TIMEOUT
                is java.io.IOException -> NETWORK_TIMEOUT
                is org.json.JSONException -> PARSE_ERROR
                is ai.onnxruntime.OrtException -> {
                    val msg = "${unwrapped.message.orEmpty()} ${t.message.orEmpty()}".lowercase()
                    val isOcr = msg.contains("ocr") || msg.contains("encoder") || msg.contains("decoder") ||
                        msg.contains("hayai") || msg.contains("prefill") ||
                        msg.contains("bert") || unwrapped.stackTrace.any {
                            it.className.contains("HayaiOcr", ignoreCase = true) ||
                                it.className.contains("CharspotOcr", ignoreCase = true) ||
                                it.className.contains("PaddleOcr", ignoreCase = true) ||
                                it.className.contains("BertOcr", ignoreCase = true)
                        }
                    if (isOcr) OCR_FAILED else DETECTOR_FAILED
                }
                is android.view.WindowManager.BadTokenException,
                is android.view.WindowManager.InvalidDisplayException -> CAPTURE_FAILED
                is IllegalArgumentException -> {
                    val msg = (unwrapped.message ?: t.message ?: "").lowercase()
                    when {
                        msg.contains("unexpected char") || msg.contains("authorization") ||
                            (msg.contains("header") && msg.contains("value")) -> AUTH_FAILED
                        msg.contains("width and height") || msg.contains("must be <=") ||
                            msg.contains("empty range") -> CAPTURE_FAILED
                        else -> classifyByMessage(msg)
                    }
                }
                is IllegalStateException -> {
                    val msg = (unwrapped.message ?: t.message ?: "").lowercase()
                    if (msg.contains("recycled")) CAPTURE_FAILED else classifyByMessage(msg)
                }
                else -> classifyByMessage((unwrapped.message ?: t.message ?: "").lowercase())
            }
        }
    }
}
