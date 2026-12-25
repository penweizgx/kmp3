package com.kmpc.identityaccess.infrastructure.security

import com.kmpc.identityaccess.application.port.InvalidTokenException
import com.kmpc.identityaccess.application.port.JwtClaims
import com.kmpc.identityaccess.application.port.TokenType
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * HS256 编解码的纯单测（不启动 Spring、不连数据库）。
 *
 * 重点不是"能签发/能解析"，而是**每条拒绝路径**：JWT 的经典漏洞都出在
 * "相信了未验证的内容"上，因此这里逐条钉住：类型混用、篡改负载、算法混淆、过期、换密钥。
 */
class Hs256JwtCodecTest {

    /**
     * 测试密钥：36 字节，满足 HS256 至少 32 字节的要求。
     *
     * **刻意写成低熵的重复短语**，不只是为了可读：CI 的 secret-scan（gitleaks 的
     * `generic-api-key` 规则）按香农熵判断"像不像泄漏的密钥"，均匀分布的随机串
     * （如 `0123456789abcdef...`，熵 4.0）会被误报成真密钥而让 CI 变红。
     * 用 `"test-key-"` 这类重复片段既表达"这是测试值"，也不会越过熵阈值。
     * **不要**把它改成随机串或哈希样式的十六进制串。
     */
    private val secret = "test-key-".repeat(4)
    private val now = Instant.parse("2026-09-16T08:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val codec = Hs256JwtCodec(secret = secret, clock = clock)

    private fun claims(
        type: TokenType = TokenType.ACCESS,
        expiresAt: Instant = now.plusSeconds(900),
    ) = JwtClaims(
        subject = "1001",
        jwtId = UUID.randomUUID().toString(),
        type = type,
        issuedAt = now,
        expiresAt = expiresAt,
    )

    @Test
    fun `签发与校验往返一致`() {
        val original = claims()
        val verified = codec.verify(codec.sign(original), TokenType.ACCESS)

        assertEquals(original.subject, verified.subject)
        assertEquals(original.jwtId, verified.jwtId)
        assertEquals(TokenType.ACCESS, verified.type)
        assertEquals(original.issuedAt.epochSecond, verified.issuedAt.epochSecond)
    }

    @Test
    fun `令牌三段且头部声明 HS256`() {
        val token = codec.sign(claims())
        val parts = token.split('.')
        assertEquals(3, parts.size)
        val header = String(Base64.getUrlDecoder().decode(parts[0]))
        assertTrue(header.contains("\"alg\":\"HS256\""), "头部应声明 HS256：$header")
    }

    @Test
    fun `令牌类型不符即拒绝——拿访问令牌换新令牌必须失败`() {
        val accessToken = codec.sign(claims(type = TokenType.ACCESS))
        val failure = assertFailsWith<InvalidTokenException> { codec.verify(accessToken, TokenType.REFRESH) }
        assertTrue(failure.message!!.contains("类型不符"))
    }

    @Test
    fun `篡改负载导致签名校验失败`() {
        val token = codec.sign(claims())
        val parts = token.split('.')
        val forgedPayload = Base64.getUrlEncoder().withoutPadding()
            .encodeToString("""{"sub":"9999","jti":"x","tokenType":"access","iat":0,"exp":99999999999}""".toByteArray())
        val forged = "${parts[0]}.$forgedPayload.${parts[2]}"

        val failure = assertFailsWith<InvalidTokenException> { codec.verify(forged, TokenType.ACCESS) }
        assertTrue(failure.message!!.contains("签名"))
    }

    @Test
    fun `拒绝 none 算法——算法混淆是最经典的 JWT 漏洞`() {
        val header = base64("""{"alg":"none","typ":"JWT"}""")
        val payload = base64("""{"sub":"1001","jti":"x","tokenType":"access","iat":0,"exp":99999999999}""")
        val forged = "$header.$payload.${base64("signature")}"

        val failure = assertFailsWith<InvalidTokenException> { codec.verify(forged, TokenType.ACCESS) }
        assertTrue(failure.message!!.contains("算法不受支持"))
    }

    @Test
    fun `拒绝其他 HMAC 算法（不得按声明算法自适应）`() {
        val header = base64("""{"alg":"HS512","typ":"JWT"}""")
        val payload = base64("""{"sub":"1001","jti":"x","tokenType":"access","iat":0,"exp":99999999999}""")
        val signingInput = "$header.$payload"
        val mac = Mac.getInstance("HmacSHA512")
        mac.init(SecretKeySpec(secret.toByteArray(), "HmacSHA512"))
        val forged = "$signingInput.${Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(signingInput.toByteArray()))}"

        assertFailsWith<InvalidTokenException> { codec.verify(forged, TokenType.ACCESS) }
    }

    @Test
    fun `过期令牌被拒绝`() {
        val expired = codec.sign(claims(expiresAt = now.minusSeconds(1)))
        val failure = assertFailsWith<InvalidTokenException> { codec.verify(expired, TokenType.ACCESS) }
        assertTrue(failure.message!!.contains("过期"))
    }

    @Test
    fun `换密钥后旧令牌不再可信`() {
        // 另一把低熵测试密钥（同样刻意避开高熵随机串，见 `secret` 的说明）
        val other = Hs256JwtCodec(secret = "0".repeat(32), clock = clock)
        assertFailsWith<InvalidTokenException> {
            other.verify(codec.sign(claims()), TokenType.ACCESS)
        }
    }

    @Test
    fun `格式不合法的令牌被拒绝`() {
        listOf("", "abc", "a.b", "a.b.c.d").forEach { token ->
            assertFailsWith<InvalidTokenException>("期望拒绝：$token") { codec.verify(token, TokenType.ACCESS) }
        }
    }

    @Test
    fun `缺少 jti 的令牌被拒绝——吊销集以 jti 为单位，缺它无法吊销`() {
        val header = base64("""{"alg":"HS256","typ":"JWT"}""")
        val payload = base64("""{"sub":"1001","tokenType":"access","iat":0,"exp":99999999999}""")
        val signingInput = "$header.$payload"
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(), "HmacSHA256"))
        val token = "$signingInput.${Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(signingInput.toByteArray()))}"

        val failure = assertFailsWith<InvalidTokenException> { codec.verify(token, TokenType.ACCESS) }
        assertTrue(failure.message!!.contains("jti"))
    }

    @Test
    fun `密钥为空或过短时构造失败——绝不生成临时密钥`() {
        assertFailsWith<IllegalStateException> { Hs256JwtCodec(secret = "   ") }
        assertFailsWith<IllegalStateException> { Hs256JwtCodec(secret = "too-short") }
    }

    /**
     * 令牌里**不得**再出现租户与权限码（2026-09-18 认证模型切换的回归守卫）。
     *
     * 这两条声明一旦回到令牌里，等于把"员工离职/被撤角色后立刻失效"重新变成
     * "等令牌过期才失效"，而且这种回归**不会让任何现有用例变红**——
     * 它只会让撤权悄悄延迟 15 分钟。因此这里直接断言负载里没有这两个键。
     */
    @Test
    fun `负载里不再有租户与权限码声明`() {
        val token = codec.sign(claims())
        val payload = String(Base64.getUrlDecoder().decode(token.split('.')[1]))

        assertTrue(!payload.contains("\"tid\""), "令牌不得携带租户（租户来自 X-Tenant-Id 请求头）：$payload")
        assertTrue(!payload.contains("\"auth\""), "令牌不得携带权限码（权限来自员工角色，每请求现算）：$payload")
    }

    private fun base64(json: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray())
}
