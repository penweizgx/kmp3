package com.kmpc.accesslog.domain

import java.net.InetAddress

/**
 * 真实客户端 IP 解析器（穿透 Caddy + Nginx 双层反代并防止公网伪造 `X-Forwarded-For`）。
 *
 * 算法：将 `X-Forwarded-For` 链与 `remoteAddr` 拼接为完整跳点列表，**自右向左**跳过受信任代理网段，
 * 遇到的第一个非受信任 IP 即真实客户端 IP；若全部命中受信任网段（如本机/内网直连），则取最左侧有效 IP。
 */
class ClientIpResolver(
    trustedProxyCidrs: List<String> = DEFAULT_TRUSTED_PROXIES,
) {
    private val trustedRanges: List<CidrRange> = trustedProxyCidrs.mapNotNull { CidrRange.parse(it) }

    fun resolve(xForwardedFor: String?, remoteAddr: String?): String {
        val hops = buildList {
            if (!xForwardedFor.isNullOrBlank()) {
                xForwardedFor.split(',').forEach { raw ->
                    val cleaned = normalizeIp(raw)
                    if (cleaned != null) add(cleaned)
                }
            }
            normalizeIp(remoteAddr)?.let { add(it) }
        }
        if (hops.isEmpty()) return "0.0.0.0"

        for (i in hops.indices.reversed()) {
            val candidate = hops[i]
            if (!isTrusted(candidate)) {
                return candidate
            }
        }
        return hops.first()
    }

    fun isInternalIp(ip: String): Boolean {
        val addr = parseInetAddress(ip) ?: return false
        return addr.isAnyLocalAddress ||
            addr.isLoopbackAddress ||
            addr.isSiteLocalAddress ||
            addr.isLinkLocalAddress
    }

    private fun isTrusted(ip: String): Boolean {
        val addr = parseInetAddress(ip) ?: return false
        return trustedRanges.any { it.matches(addr) }
    }

    private fun normalizeIp(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        var value = raw.trim()
        if (value.equals("unknown", ignoreCase = true)) return null
        // 兼容带引号或 IPv6 方括号形式（如 "[::1]:8080"）
        if (value.startsWith("\"") && value.endsWith("\"") && value.length >= 2) {
            value = value.substring(1, value.length - 1).trim()
        }
        if (value.startsWith("[")) {
            val closing = value.indexOf(']')
            if (closing > 1) value = value.substring(1, closing)
        } else if (value.count { it == ':' } == 1 && value.contains('.')) {
            // IPv4:port
            value = value.substringBefore(':')
        }
        if (value.isEmpty() || value.length > 45) return null
        return value.takeIf { parseInetAddress(it) != null }
    }

    private fun parseInetAddress(ip: String): InetAddress? {
        // 避免触发 DNS 解析：仅接受数字/冒号/点/十六进制字面量
        if (!IP_LITERAL_CHARS.matches(ip)) return null
        return runCatching { InetAddress.getByName(ip) }.getOrNull()
    }

    private data class CidrRange(
        val networkBytes: ByteArray,
        val prefixLength: Int,
    ) {
        fun matches(candidate: InetAddress): Boolean {
            val addrBytes = candidate.address
            if (addrBytes.size != networkBytes.size) return false
            val fullBytes = prefixLength / 8
            val remainingBits = prefixLength % 8
            for (i in 0 until fullBytes) {
                if (addrBytes[i] != networkBytes[i]) return false
            }
            if (remainingBits > 0) {
                val mask = (0xFF shl (8 - remainingBits)) and 0xFF
                if ((addrBytes[fullBytes].toInt() and mask) != (networkBytes[fullBytes].toInt() and mask)) {
                    return false
                }
            }
            return true
        }

        companion object {
            fun parse(cidr: String): CidrRange? {
                val trimmed = cidr.trim()
                if (trimmed.isEmpty()) return null
                val parts = trimmed.split('/')
                val ipPart = parts[0].trim()
                if (!IP_LITERAL_CHARS.matches(ipPart)) return null
                val addr = runCatching { InetAddress.getByName(ipPart) }.getOrNull() ?: return null
                val maxBits = addr.address.size * 8
                val prefix = if (parts.size == 2) {
                    parts[1].trim().toIntOrNull()?.coerceIn(0, maxBits) ?: return null
                } else {
                    maxBits
                }
                return CidrRange(addr.address, prefix)
            }
        }
    }

    companion object {
        private val IP_LITERAL_CHARS = Regex("^[0-9a-fA-F:.]+$")

        val DEFAULT_TRUSTED_PROXIES: List<String> = listOf(
            "127.0.0.1/8",
            "10.0.0.0/8",
            "172.16.0.0/12",
            "192.168.0.0/16",
            "::1/128",
            "fc00::/7",
        )
    }
}
