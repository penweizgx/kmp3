package com.kmpc.accesslog.domain

import com.kmpc.accesslog.infrastructure.ip2region.Ip2RegionLookupService
import com.kmpc.accesslog.infrastructure.ip2region.Ip2RegionXdbSearcher
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AccessLogDomainTest {

    private val ipResolver = ClientIpResolver()

    @Test
    fun `双层反代下从 X-Forwarded-For 自右向左提取真实公网 IP 并防伪造`() {
        // Client -> Caddy -> Nginx -> Backend
        assertEquals(
            "114.114.114.114",
            ipResolver.resolve("114.114.114.114, 172.18.0.2", "172.18.0.3"),
        )
        // 攻击者伪造左侧 X-Forwarded-For: 1.2.3.4，自右向左应取紧邻 Caddy 的真实公网 IP
        assertEquals(
            "203.0.113.9",
            ipResolver.resolve("1.2.3.4, 203.0.113.9, 10.0.0.5", "192.168.1.10"),
        )
        // 全链路均为内网时回退最左侧内网 IP
        assertEquals(
            "127.0.0.1",
            ipResolver.resolve(null, "127.0.0.1"),
        )
        assertTrue(ipResolver.isInternalIp("10.0.0.8"))
        assertFalse(ipResolver.isInternalIp("114.114.114.114"))
    }

    @Test
    fun `请求参数先脱敏后截断且支持跳过二进制上传`() {
        val sanitizer = RequestParamSanitizer(maxQueryLength = 60, maxBodyLength = 80)

        val query = sanitizer.sanitizeQuery("keyword=abc&password=mySecret123&page=1")
        assertEquals("keyword=abc&password=***&page=1", query)

        val body = sanitizer.sanitizeBody(
            rawBody = """{"username":"alice","oldPassword":"p1","newPassword":"p2","note":"${"a".repeat(200)}"}""",
            contentType = "application/json;charset=UTF-8",
        )
        assertNotNull(body)
        assertFalse(body.contains("p1"))
        assertFalse(body.contains("p2"))
        assertTrue(body.contains("\"oldPassword\":\"***\""))
        assertTrue(body.endsWith(RequestParamSanitizer.TRUNCATED_SUFFIX))
        assertTrue(body.length <= 80)

        // 即使 JSON 因采集上限被截断不完整，依然能脱敏敏感字段
        val truncatedJson = sanitizer.sanitizeBody(
            rawBody = """{"phone":"13800001111","password":"secretValue999","extra":"unclosed""",
            contentType = "application/json",
            truncatedAtRead = true,
        )
        assertNotNull(truncatedJson)
        assertFalse(truncatedJson.contains("secretValue999"))
        assertTrue(truncatedJson.contains("\"password\":\"***\""))
        assertTrue(truncatedJson.endsWith(RequestParamSanitizer.TRUNCATED_SUFFIX))

        assertEquals(
            "[multipart skipped]",
            sanitizer.sanitizeBody("ignored", "multipart/form-data; boundary=---123"),
        )
        assertEquals(
            "[binary skipped]",
            sanitizer.sanitizeBody("ignored", "application/octet-stream"),
        )
        assertNull(sanitizer.sanitizeBody("", "application/json"))
    }

    @Test
    fun `客户端类型识别准确区分小程序、移动端、桌面端与扫描器`() {
        assertEquals(
            ClientType.WECHAT_MINI,
            ClientTypeDetector.detect("Mozilla/5.0 MicroMessenger/8.0 MiniProgramEnv/android"),
        )
        assertEquals(
            ClientType.MOBILE_H5,
            ClientTypeDetector.detect("Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) Mobile/15E148"),
        )
        assertEquals(
            ClientType.WEB,
            ClientTypeDetector.detect("Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) Chrome/131.0.0.0"),
        )
        assertEquals(
            ClientType.BOT,
            ClientTypeDetector.detect("python-requests/2.31.0"),
        )
    }

    @Test
    fun `ip2region v2 xdb 全内存解析器能精确解析 IPv4 段并区分内网`() {
        val xdbBytes = buildMinimalXdb(
            startIp = "114.114.0.0",
            endIp = "114.114.255.255",
            regionRaw = "中国|0|江苏省|南京市|电信",
        )
        val service = Ip2RegionLookupService(ipResolver, Ip2RegionXdbSearcher(xdbBytes))

        val hit = service.lookup("114.114.114.114")
        assertEquals("中国", hit.country)
        assertEquals("江苏省", hit.province)
        assertEquals("南京市", hit.city)
        assertEquals("电信", hit.isp)

        assertEquals(IpRegion.INTERNAL, service.lookup("192.168.1.20"))
        assertEquals(IpRegion.UNKNOWN, service.lookup("8.8.8.8"))
    }

    @Test
    fun `真实官方 ip2region xdb 文件能准确解析公网 IP 区域`() {
        val xdbFile = java.io.File("../../app/kmp3-app/src/main/resources/ip2region/ip2region.xdb")
        assertTrue(xdbFile.isFile, "缺少官方 ip2region.xdb 文件：${xdbFile.absolutePath}")
        val service = Ip2RegionLookupService(ipResolver, Ip2RegionXdbSearcher(xdbFile.readBytes()))

        val cn = service.lookup("171.88.163.173")
        println("171.88.163.173 => $cn")
        assertEquals("中国", cn.country)
        assertEquals("四川省", cn.province)
        assertEquals("成都市", cn.city)
        assertEquals("电信", cn.isp)

        val other = service.lookup("152.67.152.24")
        println("152.67.152.24 => $other")
        assertEquals("United Kingdom", other.country)
        assertEquals("England", other.province)
        assertEquals("London", other.city)
    }

    /** 构造符合 ip2region v2 规范的最小内存 xdb 字节数组用于单测。 */
    private fun buildMinimalXdb(startIp: String, endIp: String, regionRaw: String): ByteArray {
        val regionBytes = regionRaw.toByteArray(StandardCharsets.UTF_8)
        val headerAndVectorSize = Ip2RegionXdbSearcher.HEADER_INFO_LENGTH + Ip2RegionXdbSearcher.VECTOR_INDEX_TOTAL_BYTES
        val dataPtr = headerAndVectorSize
        val segmentPtr = dataPtr + regionBytes.size

        val out = ByteArrayOutputStream(segmentPtr + Ip2RegionXdbSearcher.SEGMENT_INDEX_SIZE)
        val prefix = ByteArray(headerAndVectorSize)

        val startLong = Ip2RegionXdbSearcher.ipv4ToLong(startIp)!!
        val endLong = Ip2RegionXdbSearcher.ipv4ToLong(endIp)!!
        val il0 = ((startLong ushr 24) and 0xFF).toInt()
        val il1 = ((startLong ushr 16) and 0xFF).toInt()
        val vecOffset = Ip2RegionXdbSearcher.HEADER_INFO_LENGTH +
            (il0 * Ip2RegionXdbSearcher.VECTOR_INDEX_COLS + il1) * Ip2RegionXdbSearcher.VECTOR_INDEX_SIZE
        writeIntLE(prefix, vecOffset, segmentPtr.toLong())
        writeIntLE(prefix, vecOffset + 4, segmentPtr.toLong())

        out.write(prefix)
        out.write(regionBytes)

        val segment = ByteArray(Ip2RegionXdbSearcher.SEGMENT_INDEX_SIZE)
        writeIntLE(segment, 0, startLong)
        writeIntLE(segment, 4, endLong)
        segment[8] = (regionBytes.size and 0xFF).toByte()
        segment[9] = ((regionBytes.size ushr 8) and 0xFF).toByte()
        writeIntLE(segment, 10, dataPtr.toLong())
        out.write(segment)
        return out.toByteArray()
    }

    private fun writeIntLE(buf: ByteArray, offset: Int, value: Long) {
        buf[offset] = (value and 0xFF).toByte()
        buf[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        buf[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        buf[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }
}
