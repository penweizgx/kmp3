package com.kmpc.identityaccess.infrastructure.security

import com.kmpc.identityaccess.application.port.TokenRevocationPort
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * **进程内**刷新令牌吊销集（默认实现）。
 *
 * ## 语义差距（必须显式承认，这是本阶段最重要的一条"不诚实就会出事"的项）
 *
 * 进程内吊销集**只在单实例部署下成立**：
 * 多实例时，用户"在实例 A 登出"只把 jti 写进 A 的内存，负载均衡把下一个刷新请求转到实例 B，
 * B 的吊销集里没有这条记录 → **旧的刷新令牌仍然可用**。同理，实例重启会**清空整个吊销集**，
 * 使所有"已登出但未过期"的刷新令牌重新生效。
 *
 * 因此：
 * - 多实例部署**必须**设置 `kmpc.identity.revocation.store=redis`；
 * - 本实现构造时打印一次 WARN（不是文档里的口头约定，而是启动日志里看得见的一行）；
 * - 缓解因素：访问令牌只有 15 分钟，禁用账号由认证时的账号态复查即时拒绝
 *   （不依赖吊销集），所以最坏情况是"登出后旧刷新令牌仍可换新令牌"，
 *   而不是"禁用账号仍能登录"。
 *
 * 内存用 `ConcurrentHashMap` + 惰性清理：每条记录只活到令牌自身过期，
 * 因此容量有界于"未过期的已吊销令牌数"，不需要额外的定时任务。
 */
class InMemoryTokenRevocationStore(
    private val clock: Clock = Clock.systemUTC(),
) : TokenRevocationPort {

    private val log = LoggerFactory.getLogger(javaClass)

    /** jti → 该令牌的过期时刻（到期即可丢弃记录）。 */
    private val revoked = ConcurrentHashMap<String, Instant>()

    /** accountId → 账号级吊销基准与过期时刻。 */
    private val accountRevocations = ConcurrentHashMap<Long, AccountRevocation>()

    init {
        log.warn(
            "identity-access 的刷新令牌吊销集使用**进程内**实现（kmpc.identity.revocation.store=in-memory）：" +
                "登出/轮换的吊销记录不会跨实例传播，且实例重启即丢失。" +
                "多实例部署必须改为 redis（kmpc.identity.revocation.store=redis）。",
        )
    }

    override fun revoke(jwtId: String, expiresAt: Instant) {
        purgeExpired()
        // 已过期的令牌不需要吊销记录（它本来就换不到新令牌）。
        // 与 Redis 实现（按剩余寿命写 TTL，剩余 <= 0 直接跳过）保持同一语义：
        // 两个实现的行为差异一旦存在，就会变成"换实现后行为变了"的隐性故障。
        if (!Instant.now(clock).isBefore(expiresAt)) return
        revoked[jwtId] = expiresAt
    }

    override fun isRevoked(jwtId: String): Boolean {
        val expiresAt = revoked[jwtId] ?: return false
        if (!Instant.now(clock).isBefore(expiresAt)) {
            revoked.remove(jwtId)
            return false
        }
        return true
    }

    override fun revokeAllForAccount(accountId: Long, revokedAt: Instant, ttl: Duration) {
        val now = Instant.now(clock)
        val expiresAt = revokedAt.plus(ttl)
        if (!now.isBefore(expiresAt)) return
        purgeExpired()
        accountRevocations.compute(accountId) { _, existing ->
            if (existing != null && now.isBefore(existing.expiresAt) && existing.revokedAt.isAfter(revokedAt)) {
                AccountRevocation(
                    revokedAt = existing.revokedAt,
                    expiresAt = maxOf(existing.expiresAt, expiresAt),
                )
            } else {
                val mergedExpiresAt = if (existing != null && now.isBefore(existing.expiresAt)) {
                    maxOf(existing.expiresAt, expiresAt)
                } else {
                    expiresAt
                }
                AccountRevocation(revokedAt = revokedAt, expiresAt = mergedExpiresAt)
            }
        }
    }

    override fun revokedBefore(accountId: Long): Instant? {
        val entry = accountRevocations[accountId] ?: return null
        if (!Instant.now(clock).isBefore(entry.expiresAt)) {
            accountRevocations.remove(accountId, entry)
            return null
        }
        return entry.revokedAt
    }

    /** 当前 jti 记录数（测试与运维观测用）。 */
    fun size(): Int = revoked.size

    /** 当前账号级吊销记录数（测试与运维观测用）。 */
    fun accountRevocationSize(): Int = accountRevocations.size

    private fun purgeExpired() {
        val now = Instant.now(clock)
        revoked.entries.removeIf { !now.isBefore(it.value) }
        accountRevocations.entries.removeIf { !now.isBefore(it.value.expiresAt) }
    }

    private data class AccountRevocation(
        val revokedAt: Instant,
        val expiresAt: Instant,
    )
}
