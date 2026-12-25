package com.kmpc.identityaccess.infrastructure.security

import com.kmpc.identityaccess.application.port.InvalidTokenException
import com.kmpc.identityaccess.application.port.JwtClaims
import com.kmpc.identityaccess.application.port.JwtCodec
import com.kmpc.identityaccess.application.port.TokenType
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.json.JsonMapper
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 手写 HS256 JWT 编解码实现（AD-6，减少外部依赖并显式控制验签步骤）。
 * 先验签后解析、强制 `HS256`、常量时间比对签名、校验 `exp`/`typ`，密钥缺失或过短构造即失败。
 * 详见 `docs/backend/design-notes/identity-access.md`。
 */
class Hs256JwtCodec(
    secret: String,
    private val clock: Clock = Clock.systemUTC(),
    private val mapper: ObjectMapper = JsonMapper.builder().build(),
) : JwtCodec {

    private val key: SecretKeySpec

    init {
        check(secret.isNotBlank()) {
            "配置项 kmpc.identity.jwt.secret 为空：JWT 密钥必须由配置提供，" +
                "**不会**自动生成临时密钥（临时密钥会让重启后全部令牌静默失效，多实例下更是不一致）"
        }
        val bytes = secret.toByteArray(StandardCharsets.UTF_8)
        check(bytes.size >= MIN_SECRET_BYTES) {
            "kmpc.identity.jwt.secret 过短（${bytes.size} 字节）：HS256 的密钥至少需要 $MIN_SECRET_BYTES 字节" +
                "（HMAC-SHA256 的安全强度上限就是密钥长度，密钥短于摘要长度时强度由密钥决定）"
        }
        key = SecretKeySpec(bytes, MAC_ALGORITHM)
    }

    override fun sign(claims: JwtClaims): String {
        val header = encodeSegment("""{"alg":"$ALGORITHM","typ":"JWT"}""".toByteArray(StandardCharsets.UTF_8))
        val payloadJson = mapper.writeValueAsString(
            linkedMapOf<String, Any?>(
                CLAIM_SUBJECT to claims.subject,
                CLAIM_JWT_ID to claims.jwtId,
                CLAIM_TOKEN_TYPE to tokenTypeClaim(claims.type),
                CLAIM_ISSUED_AT to claims.issuedAt.epochSecond,
                CLAIM_EXPIRES_AT to claims.expiresAt.epochSecond,
            ),
        )
        val body = encodeSegment(payloadJson.toByteArray(StandardCharsets.UTF_8))
        val signingInput = "$header.$body"
        val signature = encodeSegment(hmac(signingInput))
        return "$signingInput.$signature"
    }

    override fun verify(token: String, expectedType: TokenType): JwtClaims {
        val parts = token.split('.')
        if (parts.size != 3 || parts.any { it.isEmpty() }) {
            throw InvalidTokenException("令牌格式不正确（应为 header.payload.signature 三段）")
        }
        val (headerPart, payloadPart, signaturePart) = parts
        val signingInput = "$headerPart.$payloadPart"

        // ① 头部：alg 必须是我们唯一支持的算法（先看头部也要验签，因此这里只做"拒绝"不做"信任"）
        val header = readJson(decodeSegment(headerPart))
        val algorithm = header.get(CLAIM_ALGORITHM)?.asString()
        if (algorithm != ALGORITHM) {
            throw InvalidTokenException("令牌算法不受支持：$algorithm（仅接受 $ALGORITHM）")
        }

        // ② 签名（常量时间比较）——**在解析负载之前**
        val provided = try {
            Base64.getUrlDecoder().decode(signaturePart)
        } catch (exception: IllegalArgumentException) {
            throw InvalidTokenException("令牌签名段不是合法 Base64URL", exception)
        }
        if (!MessageDigest.isEqual(hmac(signingInput), provided)) {
            throw InvalidTokenException("令牌签名校验失败")
        }

        // ③ 负载（此刻才可信）
        val payload = readJson(decodeSegment(payloadPart))
        val subject = payload.get(CLAIM_SUBJECT)?.asString()?.takeIf { it.isNotBlank() }
            ?: throw InvalidTokenException("令牌缺少 sub 声明")
        val jwtId = payload.get(CLAIM_JWT_ID)?.asString()?.takeIf { it.isNotBlank() }
            ?: throw InvalidTokenException("令牌缺少 jti 声明（吊销集以 jti 为单位，缺它无法吊销）")
        val type = parseTokenType(payload.get(CLAIM_TOKEN_TYPE)?.asString())
            ?: throw InvalidTokenException("令牌缺少可识别的 tokenType 声明")
        val issuedAt = payload.get(CLAIM_ISSUED_AT)?.asLong()
            ?: throw InvalidTokenException("令牌缺少 iat 声明")
        val expiresAt = payload.get(CLAIM_EXPIRES_AT)?.asLong()
            ?: throw InvalidTokenException("令牌缺少 exp 声明")

        if (type != expectedType) {
            throw InvalidTokenException(
                "令牌类型不符：期望 ${tokenTypeClaim(expectedType)}，实际 ${tokenTypeClaim(type)}",
            )
        }
        if (!Instant.now(clock).isBefore(Instant.ofEpochSecond(expiresAt))) {
            throw InvalidTokenException("令牌已过期")
        }

        return JwtClaims(
            subject = subject,
            jwtId = jwtId,
            type = type,
            issuedAt = Instant.ofEpochSecond(issuedAt),
            expiresAt = Instant.ofEpochSecond(expiresAt),
        )
    }

    private fun hmac(signingInput: String): ByteArray {
        // 注意 JCA 的算法名是 `HmacSHA256`，不是 JWT 的 `HS256`——两者只在 JWT 头部里叫同一个名字。
        val mac = Mac.getInstance(MAC_ALGORITHM)
        mac.init(key)
        return mac.doFinal(signingInput.toByteArray(StandardCharsets.UTF_8))
    }

    private fun readJson(json: String): JsonNode = try {
        mapper.readTree(json)
    } catch (exception: RuntimeException) {
        throw InvalidTokenException("令牌段不是合法 JSON", exception)
    }

    private fun encodeSegment(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private fun decodeSegment(segment: String): String = try {
        String(Base64.getUrlDecoder().decode(segment), StandardCharsets.UTF_8)
    } catch (exception: IllegalArgumentException) {
        throw InvalidTokenException("令牌段不是合法 Base64URL", exception)
    }

    private companion object {
        /** 唯一支持的 JWT 算法标识（写在头部 `alg` 里）。 */
        const val ALGORITHM = "HS256"

        /** JCA 里对应的 MAC 算法名（`Mac.getInstance` 只认这个名字）。 */
        const val MAC_ALGORITHM = "HmacSHA256"

        /** HS256 密钥的最小长度（字节）：短于摘要长度时 HMAC 强度由密钥决定，32 字节 = 256 位。 */
        const val MIN_SECRET_BYTES = 32

        const val CLAIM_ALGORITHM = "alg"
        const val CLAIM_SUBJECT = "sub"
        const val CLAIM_JWT_ID = "jti"
        const val CLAIM_TOKEN_TYPE = "tokenType"
        const val CLAIM_ISSUED_AT = "iat"
        const val CLAIM_EXPIRES_AT = "exp"
    }
}

/** 令牌类型的声明值（`access` / `refresh`）。 */
private fun tokenTypeClaim(type: TokenType): String = when (type) {
    TokenType.ACCESS -> "access"
    TokenType.REFRESH -> "refresh"
}

/** 把声明值解析回令牌类型；不可识别返回 null（由调用方拒绝）。 */
private fun parseTokenType(value: String?): TokenType? = when (value) {
    "access" -> TokenType.ACCESS
    "refresh" -> TokenType.REFRESH
    else -> null
}
