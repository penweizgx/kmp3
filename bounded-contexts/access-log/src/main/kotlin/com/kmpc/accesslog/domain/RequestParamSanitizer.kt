package com.kmpc.accesslog.domain

import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * 请求参数脱敏与安全截断器（纯领域逻辑，无框架依赖）。
 *
 * 严格遵守「先脱敏，后截断」原则，防止超长截断破坏 JSON 结构后绕过脱敏。
 */
class RequestParamSanitizer(
    sensitiveFields: Collection<String> = DEFAULT_SENSITIVE_FIELDS,
    private val maxQueryLength: Int = 1024,
    private val maxBodyLength: Int = 2000,
) {
    private val normalizedSensitiveKeys: Set<String> =
        sensitiveFields.map { normalizeKey(it) }.filter { it.isNotEmpty() }.toSet()

    fun sanitizeQuery(rawQuery: String?): String? {
        if (rawQuery.isNullOrBlank()) return null
        val sanitized = rawQuery.split('&').joinToString("&") { pair ->
            val eqIdx = pair.indexOf('=')
            if (eqIdx < 0) {
                pair
            } else {
                val rawKey = pair.substring(0, eqIdx)
                val decodedKey = runCatching { URLDecoder.decode(rawKey, StandardCharsets.UTF_8) }.getOrDefault(rawKey)
                if (isSensitiveKey(decodedKey)) {
                    "$rawKey=$MASK"
                } else {
                    pair
                }
            }
        }
        return truncate(sanitized, maxQueryLength)
    }

    fun sanitizeBody(rawBody: String?, contentType: String?, truncatedAtRead: Boolean = false): String? {
        val ct = contentType?.lowercase().orEmpty()
        if (ct.contains("multipart/form-data")) return "[multipart skipped]"
        if (ct.contains("octet-stream") || ct.startsWith("image/") || ct.startsWith("video/") || ct.startsWith("audio/")) {
            return "[binary skipped]"
        }
        if (rawBody.isNullOrBlank()) return null
        if (!isTextContentType(ct)) return "[non-text skipped]"

        val sanitized = when {
            ct.contains("application/x-www-form-urlencoded") -> sanitizeForm(rawBody)
            else -> sanitizeJsonOrText(rawBody)
        }
        return truncate(sanitized, maxBodyLength, forceTruncatedSuffix = truncatedAtRead)
    }

    fun isSensitiveKey(key: String): Boolean {
        val norm = normalizeKey(key)
        if (norm.isEmpty()) return false
        return normalizedSensitiveKeys.any { sensitive -> norm == sensitive || norm.contains(sensitive) }
    }

    private fun sanitizeForm(raw: String): String =
        raw.split('&').joinToString("&") { pair ->
            val eqIdx = pair.indexOf('=')
            if (eqIdx < 0) {
                pair
            } else {
                val key = pair.substring(0, eqIdx)
                val decoded = runCatching { URLDecoder.decode(key, StandardCharsets.UTF_8) }.getOrDefault(key)
                if (isSensitiveKey(decoded)) "$key=$MASK" else pair
            }
        }

    /**
     * 对 JSON（含可能已被采集缓存截断的不完整 JSON）与纯文本执行键名脱敏：
     * 匹配 `"key": "value"` / `"key": 12345` / `"key": true` 等常见形态。
     */
    private fun sanitizeJsonOrText(raw: String): String {
        val maskedQuoted = JSON_QUOTED_VALUE_REGEX.replace(raw) { match ->
            val key = match.groupValues[1]
            if (isSensitiveKey(key)) "\"$key\":\"$MASK\"" else match.value
        }
        return JSON_PRIMITIVE_VALUE_REGEX.replace(maskedQuoted) { match ->
            val key = match.groupValues[1]
            if (isSensitiveKey(key)) "\"$key\":\"$MASK\"" else match.value
        }
    }

    private fun isTextContentType(lowerContentType: String): Boolean {
        if (lowerContentType.isBlank()) return true
        return lowerContentType.contains("json") ||
            lowerContentType.contains("application/x-www-form-urlencoded") ||
            lowerContentType.startsWith("text/") ||
            lowerContentType.contains("xml")
    }

    fun truncate(value: String?, maxLength: Int, forceTruncatedSuffix: Boolean = false): String? {
        if (value == null) return null
        if (maxLength <= 0) return ""
        if (value.length <= maxLength && !forceTruncatedSuffix) return value
        val suffix = TRUNCATED_SUFFIX
        if (maxLength <= suffix.length) return value.take(maxLength)
        val body = if (value.length > maxLength - suffix.length) {
            value.substring(0, maxLength - suffix.length)
        } else {
            value
        }
        return body + suffix
    }

    private fun normalizeKey(key: String): String =
        key.lowercase().filter { it.isLetterOrDigit() }

    companion object {
        const val MASK = "***"
        const val TRUNCATED_SUFFIX = "...[truncated]"

        val DEFAULT_SENSITIVE_FIELDS: List<String> = listOf(
            "password",
            "pwd",
            "oldPassword",
            "newPassword",
            "secret",
            "token",
            "accessToken",
            "refreshToken",
            "authorization",
            "captcha",
            "smsCode",
            "verifyCode",
            "idCard",
            "bankCard",
        )

        private val JSON_QUOTED_VALUE_REGEX = Regex(""""([^"\\]{1,64})"\s*:\s*"((?:\\.|[^"\\])*)"""")
        private val JSON_PRIMITIVE_VALUE_REGEX = Regex(""""([^"\\]{1,64})"\s*:\s*(-?\d+(?:\.\d+)?|true|false)""")
    }
}

/** 轻量客户端类型识别器。 */
object ClientTypeDetector {
    fun detect(userAgent: String?): ClientType {
        if (userAgent.isNullOrBlank()) return ClientType.OTHER
        val ua = userAgent.lowercase()
        return when {
            ua.contains("miniprogram") || ua.contains("micromessenger") -> ClientType.WECHAT_MINI
            BOT_KEYWORDS.any { ua.contains(it) } -> ClientType.BOT
            ua.contains("mobile") || ua.contains("android") || ua.contains("iphone") || ua.contains("ipad") -> ClientType.MOBILE_H5
            ua.contains("mozilla") || ua.contains("chrome") || ua.contains("safari") || ua.contains("firefox") || ua.contains("edg") -> ClientType.WEB
            else -> ClientType.OTHER
        }
    }

    private val BOT_KEYWORDS = listOf(
        "bot", "spider", "crawler", "curl/", "wget/", "python-requests", "httpclient", "go-http-client", "postman", "nikto", "sqlmap", "nmap",
    )
}
