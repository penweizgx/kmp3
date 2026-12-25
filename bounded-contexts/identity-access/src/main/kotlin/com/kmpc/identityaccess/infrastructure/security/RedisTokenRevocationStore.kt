package com.kmpc.identityaccess.infrastructure.security

import com.kmpc.identityaccess.application.port.TokenRevocationPort
import io.lettuce.core.RedisClient
import io.lettuce.core.api.StatefulRedisConnection
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * Redis 刷新令牌吊销集（多实例部署选择；使用 `lettuce-core` 以免 starter 健康检查在无 Redis 环境致 `/actuator/health` DOWN）。
 * 键为 `<prefix><jti>`、TTL 等于令牌剩余寿命；惰性建连并在装配期 [verifyConnection] 探活。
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

        /** 吊销集键名（纯函数，便于单测）。 */
        fun revocationKey(prefix: String, jwtId: String): String = "$prefix$jwtId"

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
