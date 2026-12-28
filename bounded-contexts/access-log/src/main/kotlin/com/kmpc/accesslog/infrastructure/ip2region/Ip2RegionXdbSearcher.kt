package com.kmpc.accesslog.infrastructure.ip2region

import com.kmpc.accesslog.application.port.IpRegionLookupPort
import com.kmpc.accesslog.domain.ClientIpResolver
import com.kmpc.accesslog.domain.IpRegion
import org.slf4j.LoggerFactory
import org.springframework.core.io.ResourceLoader
import java.nio.charset.StandardCharsets

/**
 * 标准 `ip2region` v2 `.xdb` 全内存无锁查询器（零外部依赖，兼容官方 `ip2region.xdb` 文件格式）。
 *
 * 格式规范（ip2region v2 xdb）：
 * - `[0..255]`：256 字节 Header
 * - `[256..256 + 256*256*8)`：VectorIndex（每项 8 字节：`startPtr` + `endPtr`，小端 uint32）
 * - Segment Index 每条 14 字节：`startIp`(4B) + `endIp`(4B) + `dataLen`(2B) + `dataPtr`(4B)，小端序
 */
class Ip2RegionXdbSearcher(
    private val buffer: ByteArray,
) {
    init {
        require(buffer.size >= HEADER_INFO_LENGTH + VECTOR_INDEX_TOTAL_BYTES) {
            "无效的 ip2region xdb 数据：长度不足（${buffer.size} 字节）"
        }
    }

    fun search(ip: String): String? {
        val ipLong = ipv4ToLong(ip) ?: return null
        val il0 = ((ipLong ushr 24) and 0xFF).toInt()
        val il1 = ((ipLong ushr 16) and 0xFF).toInt()
        val idx = HEADER_INFO_LENGTH + (il0 * VECTOR_INDEX_COLS + il1) * VECTOR_INDEX_SIZE

        val sPtr = getIntLong(buffer, idx).toInt()
        val ePtr = getIntLong(buffer, idx + 4).toInt()
        if (sPtr <= 0 || ePtr < sPtr || ePtr + SEGMENT_INDEX_SIZE > buffer.size) {
            return null
        }

        var l = 0
        var h = (ePtr - sPtr) / SEGMENT_INDEX_SIZE
        var dataLen = 0
        var dataPtr = 0

        while (l <= h) {
            val m = (l + h) ushr 1
            val p = sPtr + m * SEGMENT_INDEX_SIZE
            val sip = getIntLong(buffer, p)
            if (ipLong < sip) {
                h = m - 1
            } else {
                val eip = getIntLong(buffer, p + 4)
                if (ipLong > eip) {
                    l = m + 1
                } else {
                    dataLen = getInt2(buffer, p + 8)
                    dataPtr = getIntLong(buffer, p + 10).toInt()
                    break
                }
            }
        }

        if (dataLen <= 0 || dataPtr <= 0 || dataPtr + dataLen > buffer.size) {
            return null
        }
        return String(buffer, dataPtr, dataLen, StandardCharsets.UTF_8)
    }

    companion object {
        const val HEADER_INFO_LENGTH = 256
        const val VECTOR_INDEX_ROWS = 256
        const val VECTOR_INDEX_COLS = 256
        const val VECTOR_INDEX_SIZE = 8
        const val VECTOR_INDEX_TOTAL_BYTES = VECTOR_INDEX_ROWS * VECTOR_INDEX_COLS * VECTOR_INDEX_SIZE
        const val SEGMENT_INDEX_SIZE = 14

        fun ipv4ToLong(ip: String): Long? {
            val parts = ip.trim().split('.')
            if (parts.size != 4) return null
            var result = 0L
            for (part in parts) {
                val n = part.toIntOrNull() ?: return null
                if (n !in 0..255) return null
                result = (result shl 8) or n.toLong()
            }
            return result
        }

        private fun getInt2(b: ByteArray, offset: Int): Int =
            (b[offset].toInt() and 0xFF) or
                ((b[offset + 1].toInt() and 0xFF) shl 8)

        private fun getIntLong(b: ByteArray, offset: Int): Long =
            (b[offset].toLong() and 0xFFL) or
                ((b[offset + 1].toLong() and 0xFFL) shl 8) or
                ((b[offset + 2].toLong() and 0xFFL) shl 16) or
                ((b[offset + 3].toLong() and 0xFFL) shl 24)
    }
}

/**
 * 基于 `Ip2RegionXdbSearcher` 的 IP 地域解析服务。
 *
 * - 内网/回环 IP 直接返回 [IpRegion.INTERNAL]；
 * - 若未部署 `ip2region.xdb` 文件，启动期记录 `WARN` 并降级为 [IpRegion.UNKNOWN]，不阻塞服务启动。
 */
class Ip2RegionLookupService(
    private val ipResolver: ClientIpResolver,
    private val searcher: Ip2RegionXdbSearcher?,
) : IpRegionLookupPort {

    override fun lookup(ip: String): IpRegion {
        if (ip.isBlank()) return IpRegion.UNKNOWN
        if (ipResolver.isInternalIp(ip)) return IpRegion.INTERNAL
        val raw = searcher?.let { runCatching { it.search(ip) }.getOrNull() } ?: return IpRegion.UNKNOWN
        return IpRegion.parseRaw(raw)
    }

    companion object {
        private val log = LoggerFactory.getLogger(Ip2RegionLookupService::class.java)

        fun fromResource(
            ipResolver: ClientIpResolver,
            resourceLoader: ResourceLoader,
            xdbPath: String?,
        ): Ip2RegionLookupService {
            if (xdbPath.isNullOrBlank()) {
                log.warn("未配置 kmpc.access-log.ip2region.xdb-path，公网 IP 区域解析将降级为未知")
                return Ip2RegionLookupService(ipResolver, null)
            }
            val resource = resourceLoader.getResource(xdbPath)
            if (!resource.exists()) {
                log.warn(
                    "未找到 ip2region 数据文件（{}），公网 IP 区域解析将降级为未知；" +
                        "请将官方 ip2region.xdb 放置到该路径或通过 kmpc.access-log.ip2region.xdb-path 指定外部文件",
                    xdbPath,
                )
                return Ip2RegionLookupService(ipResolver, null)
            }
            return try {
                val bytes = resource.inputStream.use { it.readBytes() }
                val searcher = Ip2RegionXdbSearcher(bytes)
                log.info("已加载 ip2region xdb 全内存索引：{}（{} bytes）", xdbPath, bytes.size)
                Ip2RegionLookupService(ipResolver, searcher)
            } catch (ex: Exception) {
                log.warn("加载 ip2region 数据文件失败（{}），降级为未知：{}", xdbPath, ex.message)
                Ip2RegionLookupService(ipResolver, null)
            }
        }
    }
}
