package com.kmpc.identityaccess.application.port

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode

import java.time.Duration
import java.time.Instant

/** 令牌类型（写入 JWT 的 `typ` 声明，用于拒绝"拿访问令牌去换新令牌"这类混用）。 */
enum class TokenType {
    /** 访问令牌：15 分钟，随请求携带。 */
    ACCESS,

    /** 刷新令牌：轮换使用，每次刷新后旧令牌立即作废。 */
    REFRESH,
}

/**
 * 已签名的令牌对。
 *
 * 返回里带 `expiresAt` 而不是让调用方自己算：过期时间由签发侧（唯一知道 TTL 的地方）给出，
 * 客户端展示与会话管理才有单一事实来源。
 */
data class IssuedTokens(
    val accessToken: String,
    val refreshToken: String,
    val accessExpiresAt: Instant,
    val refreshExpiresAt: Instant,
)

/**
 * JWT 声明（本上下文的内部视图）。
 *
 * HS256 实现见 `infrastructure.security.Hs256JwtCodec`。
 *
 * ## 刻意只有四个字段（2026-09-18 认证模型切换）
 *
 * 令牌**只回答"你是谁"**（`sub` = 账号 id）与自身元数据（`jti`/`typ`/`iat`/`exp`）：
 * - **没有 `tid`**：租户不再由令牌决定，而是每个请求用 `X-Tenant-Id` 请求头指定，
 *   并经"该账号在本租户是否有有效员工关系"校验。这样"换个租户"不需要换令牌，
 *   而"令牌里写死了某个租户、用户却已离职"这类不一致从结构上不存在。
 * - **没有 `auth`**：权限码来自**员工持有的角色**，按请求解析（两个点查、不缓存）。
 *   写进令牌等于把权限快照冻结 15 分钟，撤权要等令牌过期才生效——
 *   而"员工离职/被撤角色后立刻失效"是这套模型的核心诉求。
 */
data class JwtClaims(
    /** `sub`：账号 id。 */
    val subject: String,
    /** `jti`：令牌唯一 id（吊销集以它为单位）。 */
    val jwtId: String,
    /** `typ`：令牌类型。 */
    val type: TokenType,
    /** `iat`。 */
    val issuedAt: Instant,
    /** `exp`。 */
    val expiresAt: Instant,
)

/** 令牌签名/校验端口（算法与密钥管理属基础设施）。 */
interface JwtCodec {

    /** 签发：把声明序列化成 `header.payload.signature`。 */
    fun sign(claims: JwtClaims): String

    /**
     * 校验并解析令牌。
     *
     * 必须验证：签名、`alg`（防算法混淆攻击）、`exp`、`typ` 与 [expectedType] 一致。
     * 任一条不满足都抛 [InvalidTokenException]，**绝不返回部分可信的声明**。
     */
    fun verify(token: String, expectedType: TokenType): JwtClaims
}

/** 令牌非法、过期、类型不符或签名不通过。 */
class InvalidTokenException(message: String, cause: Throwable? = null) :
    BizException(ErrorCode.INVALID_REFRESH_TOKEN, message, cause = cause)

/**
 * 令牌吊销集端口（AD-6：登出/失效把刷新令牌的 `jti` 放进吊销集）。
 *
 * ## 实现与语义差距（必须显式承认）
 *
 * 默认实现是**进程内**的（`InMemoryTokenRevocationStore`）：它只在**单实例**部署下成立——
 * 多实例时"在实例 A 登出"不会传播到实例 B，B 仍认为旧刷新令牌有效。
 * 因此多实例部署**必须**切到 Redis 实现（`kmpc.identity.revocation.store=redis`），
 * 这一取舍同时写在实现的 KDoc 与启动 WARN 日志里，避免它只在文档里存在。
 *
 * ## 为什么只吊销刷新令牌
 *
 * 访问令牌只有 15 分钟且随请求携带，R4 明确接受"禁用后 ≤15 分钟内旧访问令牌仍有效"的窗口；
 * 若访问令牌也要每请求查吊销集，AD-6 否决的那套"每请求查库兜底"就又回来了。
 */
interface TokenRevocationPort {

    /**
     * 把令牌加入吊销集。
     *
     * @param jwtId 令牌的 `jti`
     * @param expiresAt 令牌自身的过期时间——吊销记录只需存活到这一刻
     *   （过期令牌本来就无法使用，留着记录纯属垃圾）
     */
    fun revoke(jwtId: String, expiresAt: Instant)

    /** 令牌是否已被吊销。 */
    fun isRevoked(jwtId: String): Boolean

    /**
     * 账号级吊销：使该账号在 [revokedAt]（含）之前签发的全部刷新令牌失效。
     *
     * 实现必须保证单调性：若已存在更晚的吊销时刻，不得被较早的 [revokedAt] 覆盖。
     *
     * @param accountId 目标账号 id
     * @param revokedAt 吊销基准时刻（含该时刻及之前签发的令牌一律拒绝）
     * @param ttl 吊销记录存活时长（应不短于刷新令牌最长有效期）
     */
    fun revokeAllForAccount(accountId: Long, revokedAt: Instant, ttl: Duration)

    /**
     * 查询账号级吊销基准时刻；无有效记录或已过期返回 null。
     */
    fun revokedBefore(accountId: Long): Instant?
}

/** 令牌有效期配置（默认值即 AD-6：访问 15 分钟；刷新令牌时长蓝图未规定，此处取 14 天）。 */
data class TokenTtl(
    val access: Duration = Duration.ofMinutes(15),
    val refresh: Duration = Duration.ofDays(14),
) {
    init {
        require(!access.isNegative && !access.isZero) { "访问令牌有效期必须为正" }
        require(!refresh.isNegative && !refresh.isZero) { "刷新令牌有效期必须为正" }
    }
}
