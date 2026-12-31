package com.kmpc.identityaccess.infrastructure.security

import com.kmpc.identityaccess.application.port.TokenRevocationPort
import io.lettuce.core.RedisClient
import io.lettuce.core.ScriptOutputType
import io.lettuce.core.api.StatefulRedisConnection
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * Redis 刷新令牌吊销集（多实例部署选择；使用 `lettuce-core` 以免 starter 健康检查在无 Redis 环境致 `/actuator/health` DOWN）。
 * jti 键为 `<prefix><jti>`、账号级吊销键为 `<prefix>account:<accountId>`（值为 epoch 毫秒，单调不回退）；
 * TTL 等于令牌剩余寿命；惰性建连并在装配期 [verifyConnection] 探活。
 * 详见 `docs/backend/design-notes/identity-access.md`。
 */
class RedisTokenRevocationStore(
    private val redisUri: String,
    private val keyPrefix: String = DEFAULT_KEY_PREFIX,
    private val clock: Clock = Clock.systemUTC(),
    private val clientFactory: (String) -> RedisClient = { RedisClient.create(it) },
) : TokenRevocationPort, AutoCloseable {

    private val log = LoggerFactory.getLogger(javaClass)

    private val client: RedisClient by lazy { clientFactory(redisUri) }

    private val connection: StatefulRedisConnection<String, String> by lazy {
        log.info("identity-access 吊销集连接 Redis：{}", redisUri)
        client.connect()
    }

    override fun revoke(jwtId: String, expiresAt: Instant) {
        val ttlSeconds = revocationTtlSeconds(Instant.now(clock), expiresAt)
        if (ttlSeconds <= 0) return // 令牌已过期：无需吊销（过期令牌本来就不可用）
        connection.sync().setex(revocationKey(keyPrefix, jwtId), ttlSeconds, "1")
    }

    override fun isRevoked(jwtId: String): Boolean =
        connection.sync().exists(revocationKey(keyPrefix, jwtId)) > 0

    override fun revokeAllForAccount(accountId: Long, revokedAt: Instant, ttl: Duration) {
        val ttlSeconds = revocationTtlSeconds(Instant.now(clock), revokedAt.plus(ttl))
        if (ttlSeconds <= 0) return
        val key = accountRevocationKey(keyPrefix, accountId)
        val nextMillis = encodeRevokedAt(revokedAt)
        // 用 Lua 原子执行单调比较与 TTL 续期，避免并发禁用/改密下较早时间戳覆盖较晚时间戳
        connection.sync().eval<Long>(
            MONOTONIC_ACCOUNT_REVOCATION_SCRIPT,
            ScriptOutputType.INTEGER,
            arrayOf(key),
            nextMillis,
            ttlSeconds.toString(),
        )
    }

    override fun revokedBefore(accountId: Long): Instant? {
        val raw = connection.sync().get(accountRevocationKey(keyPrefix, accountId)) ?: return null
        return decodeRevokedAt(raw)
    }

    /** 启动期探活：连不上立即失败（"配了 redis 却没连上"不该留到用户登出时才暴露）。 */
    fun verifyConnection() {
        val pong = connection.sync().ping()
        check(pong == "PONG") { "Redis 连接异常：PING 返回 $pong" }
    }

    override fun close() {
        if (connection.isOpen) connection.close()
        client.shutdown()
    }

    companion object {

        /** 默认键前缀。 */
        const val DEFAULT_KEY_PREFIX = "kmpc:identity:revoked:"

        /** 账号级吊销键分段（与 jti UUID 键空间隔离，避免键冲突）。 */
        const val ACCOUNT_KEY_SEGMENT = "account:"

        /**
         * 原子单调更新账号级吊销时刻与 TTL（秒）：
         * - 若不存在旧值，或新时间戳 >= 旧时间戳：写入新时间戳，TTL 取 max(现有 TTL, 新 TTL)；
         * - 若旧时间戳更晚：保留旧时间戳，仅在需要时延长 TTL。
         */
        internal const val MONOTONIC_ACCOUNT_REVOCATION_SCRIPT = """
            local current = tonumber(redis.call('GET', KEYS[1]))
            local incoming = tonumber(ARGV[1])
            local incomingTtl = tonumber(ARGV[2])
            local currentTtl = redis.call('TTL', KEYS[1])
            local targetTtl = incomingTtl
            if currentTtl > targetTtl then
                targetTtl = currentTtl
            end
            if not current or incoming >= current then
                redis.call('SETEX', KEYS[1], targetTtl, ARGV[1])
                return 1
            end
            if targetTtl > currentTtl then
                redis.call('EXPIRE', KEYS[1], targetTtl)
            end
            return 0
        """

        /** jti 吊销集键名（纯函数，便于单测）。 */
        fun revocationKey(prefix: String, jwtId: String): String = "$prefix$jwtId"

        /** 账号级吊销键名（纯函数，便于单测）。 */
        fun accountRevocationKey(prefix: String, accountId: Long): String = "$prefix$ACCOUNT_KEY_SEGMENT$accountId"

        /** 将吊销基准时刻编码为 epoch 毫秒字符串（保留毫秒精度，与 JWT 秒级 `iat` 比较时不漏拦）。 */
        fun encodeRevokedAt(revokedAt: Instant): String = revokedAt.toEpochMilli().toString()

        /** 将 Redis 中的 epoch 毫秒字符串解码为 [Instant]；非法值返回 null。 */
        fun decodeRevokedAt(raw: String?): Instant? =
            raw?.toLongOrNull()?.let { Instant.ofEpochMilli(it) }

        /** 判断新吊销时刻是否应覆盖现有吊销时刻（单调不回退）。 */
        fun shouldReplaceRevocationTimestamp(existingMillis: Long?, nextMillis: Long): Boolean =
            existingMillis == null || nextMillis >= existingMillis

        /**
         * 吊销记录的 TTL（秒，向上取整到至少 1 秒）。
         *
         * 向上取整而不是截断：截断会让"剩余 0.5 秒"的令牌拿到 TTL=0（=不过期写入失败或立即失效），
         * 宁可可多留 1 秒的记录，也不能出现"记录比令牌先消失"。
         */
        fun revocationTtlSeconds(now: Instant, expiresAt: Instant): Long {
            val remaining = Duration.between(now, expiresAt)
            if (remaining.isNegative || remaining.isZero) return 0
            return maxOf(1L, (remaining.toMillis() + 999) / 1000)
        }
    }
}
