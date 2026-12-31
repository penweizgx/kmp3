package com.kmpc.identityaccess.application.token

import com.kmpc.identityaccess.application.port.InvalidTokenException
import com.kmpc.identityaccess.application.port.IssuedTokens
import com.kmpc.identityaccess.application.port.JwtClaims
import com.kmpc.identityaccess.application.port.JwtCodec
import com.kmpc.identityaccess.application.port.TokenRevocationPort
import com.kmpc.identityaccess.application.port.TokenTtl
import com.kmpc.identityaccess.application.port.TokenType
import java.time.Clock
import java.time.Instant
import java.util.UUID

/**
 * 令牌签发 / 轮换 / 吊销服务（AD-6：短时访问令牌 + 刷新令牌轮换 + 吊销集）。
 *
 * ## 两条令牌的职责
 *
 * - **访问令牌**（15 分钟）：只携带 `sub`（账号）与自身元数据，**无状态**、
 *   每请求只验签不查库——这是"短时"换来的性能与可用性。
 *   权限与租户都**不进令牌**（见 [JwtClaims] 的 KDoc）：它们在每请求的鉴权里现算。
 * - **刷新令牌**（默认 14 天）：只携带 `sub`，**必须**查吊销集；
 *   每次使用即作废（轮换），旧令牌立刻进吊销集。被窃取的旧令牌第二次使用必然失败。
 *
 * ## 为什么轮换要显式吊销旧令牌
 *
 * 仅"发一对新令牌"并不使旧刷新令牌失效——它仍然有效到自然过期。轮换的真正语义是
 * "一次一密"：旧令牌用掉即废，于是"刷新令牌泄漏"的窗口从"14 天"收缩到"下一次刷新之前"。
 * 这条正是 AD-6 把吊销语义放进令牌体系内（而不是每请求查库）的落点。
 *
 * ## 本阶段刻意不做
 *
 * - 访问令牌不查吊销集（R4 明确接受 ≤15 分钟窗口；否则退化成 AD-6 所否决的"每请求查库"）；
 * - 无 RSA/JWKS 密钥轮换（HS256 单密钥 + 配置提供，见 Phase 5 的密钥管理议题）。
 *
 * 账号禁用与改密会调用 [revokeAllForAccount] 写入账号级吊销时间戳；
 * 校验刷新令牌时，凡 `iat <= revokedBefore(accountId)` 一律拒绝。
 * 由于 JWT `iat` 为秒级整数，禁用/改密同一秒内重新登录签发的令牌在跨入下一秒前也会被拒绝
 * （优先保证旧令牌必被拦截，最多 ≤1 秒窗口）。
 */
class TokenService(
    private val codec: JwtCodec,
    private val revocation: TokenRevocationPort,
    private val ttl: TokenTtl = TokenTtl(),
    private val clock: Clock = Clock.systemUTC(),
) {

    /** 签发一对新令牌（登录成功 / 轮换后）。 */
    fun issuePair(accountId: Long): IssuedTokens {
        val now = Instant.now(clock)
        val accessExpiresAt = now.plus(ttl.access)
        val refreshExpiresAt = now.plus(ttl.refresh)

        val accessToken = codec.sign(
            JwtClaims(
                subject = accountId.toString(),
                jwtId = UUID.randomUUID().toString(),
                type = TokenType.ACCESS,
                issuedAt = now,
                expiresAt = accessExpiresAt,
            ),
        )
        val refreshToken = codec.sign(
            JwtClaims(
                subject = accountId.toString(),
                jwtId = UUID.randomUUID().toString(),
                type = TokenType.REFRESH,
                issuedAt = now,
                expiresAt = refreshExpiresAt,
            ),
        )
        return IssuedTokens(accessToken, refreshToken, accessExpiresAt, refreshExpiresAt)
    }

    /**
     * 校验刷新令牌并返回声明。
     *
     * 除签名/过期/类型外，**必须**查吊销集：登出/轮换后的旧刷新令牌就在这里被拒。
     */
    fun verifyRefreshToken(refreshToken: String): JwtClaims {
        val claims = codec.verify(refreshToken, TokenType.REFRESH)
        if (revocation.isRevoked(claims.jwtId)) {
            throw InvalidTokenException("刷新令牌已被吊销（已登出或已被轮换）")
        }
        val accountId = claims.subject.toLongOrNull()
        if (accountId != null) {
            val revokedBefore = revocation.revokedBefore(accountId)
            if (revokedBefore != null && !claims.issuedAt.isAfter(revokedBefore)) {
                throw InvalidTokenException("刷新令牌已被吊销（账号状态或凭据已变更）")
            }
        }
        return claims
    }

    /**
     * 吊销指定账号在 [revokedAt]（含）之前签发的全部刷新令牌。
     *
     * 记录 TTL 等于 [ttl.refresh]：超过该时长后此前签发的刷新令牌均已自然过期。
     */
    fun revokeAllForAccount(accountId: Long, revokedAt: Instant = Instant.now(clock)) {
        revocation.revokeAllForAccount(accountId, revokedAt, ttl.refresh)
    }

    /**
     * 轮换：作废旧刷新令牌并签发新的一对。
     *
     * @param previous 已经过 [verifyRefreshToken] 校验的旧令牌声明（调用方负责先校验，
     *   避免"服务内部先验签、调用方又验一次"的重复；也保证作废的一定是可信的令牌）
     */
    fun rotate(previous: JwtClaims, accountId: Long): IssuedTokens {
        revocation.revoke(previous.jwtId, previous.expiresAt)
        return issuePair(accountId)
    }

    /**
     * 吊销刷新令牌（登出）。
     *
     * 幂等：同一令牌重复登出不报错（客户端重试、并发登出都很常见），
     * 因此这里只验签与类型，**不查吊销集**（已吊销的令牌再吊销一次是同一结果）。
     */
    fun revokeRefreshToken(refreshToken: String) {
        val claims = codec.verify(refreshToken, TokenType.REFRESH)
        revocation.revoke(claims.jwtId, claims.expiresAt)
    }
}
