package com.kmpc.identityaccess.infrastructure.security

import io.lettuce.core.RedisClient
import io.lettuce.core.api.StatefulRedisConnection
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import java.time.Instant
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [RedisTokenRevocationStore] 真实 Redis 集成测试（可选依赖，通过 `-Dkmpc.redis.uri=...` 启用；密码勿入库）。
 * 未提供连接串时整类跳过，提供但连不上则失败；验证 `SETEX`/`EXISTS`/`TTL` 与过期语义。
 * 详见 `docs/backend/design-notes/identity-access.md`。
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfSystemProperty(
    named = "kmpc.redis.uri",
    matches = ".+",
    disabledReason = "未提供 -Dkmpc.redis.uri=<Redis 连接串>（或环境变量 KMPC_REDIS_URI），本机/CI 无 Redis 时跳过",
)
class RedisTokenRevocationStoreIT {

    /** 每次运行用独立前缀：不碰同实例上其它环境的数据（绝不 FLUSH，那是共享实例上的破坏性操作）。 */
    private val keyPrefix = "kmpc:identity:revoked:it:${UUID.randomUUID()}:"

    private val store = RedisTokenRevocationStore(redisUri = redisUri(), keyPrefix = keyPrefix)

    /** 断言与清理用的直连客户端（被测对象不暴露 TTL/DEL，用例需要绕到 Redis 侧看事实）。 */
    private val client: RedisClient = RedisClient.create(redisUri())
    private val admin: StatefulRedisConnection<String, String> = client.connect()

    /** 用例自己写过的键，逐条 DEL（清理用删除，不用 FLUSH）。 */
    private val writtenKeys = mutableListOf<String>()

    @BeforeAll
    fun verifyRedisReachable() {
        // 提供了连接串就必须连得上：把"配了但不可达"变成失败，而不是静默跳过。
        val pong = admin.sync().ping()
        check(pong == "PONG") { "Redis 不可达：PING 返回 $pong（连接串由 -Dkmpc.redis.uri 提供）" }
    }

    @AfterEach
    fun deleteWrittenKeys() {
        writtenKeys.forEach { admin.sync().del(it) }
        writtenKeys.clear()
    }

    @AfterAll
    fun closeConnections() {
        store.close()
        admin.close()
        client.shutdown()
    }

    @Test
    fun `revoke 写入键 且 TTL 等于令牌剩余寿命`() {
        val jwtId = "jti-ttl-${UUID.randomUUID()}"

        store.revoke(jwtId, Instant.now().plusSeconds(90))

        val ttl = admin.sync().ttl(revocationKey(jwtId))
        // 向上取整 + 命令往返的毫秒级损耗 ⇒ 断言区间而不是精确值。
        // 区间同时钉住"TTL 必须来自令牌剩余寿命"：若误写成固定值（如 1 小时/7 天），这里立刻报红。
        assertTrue(ttl in 85..90, "TTL 应等于令牌剩余寿命（约 90 秒），实际 $ttl")
    }

    @Test
    fun `revoke 后 isRevoked 为真 未吊销的 jti 为假`() {
        val revoked = "jti-yes-${UUID.randomUUID()}"
        val untouched = "jti-no-${UUID.randomUUID()}"

        store.revoke(revoked, Instant.now().plusSeconds(60))

        assertTrue(store.isRevoked(revoked), "已吊销的 jti 必须判为已吊销")
        assertFalse(store.isRevoked(untouched), "未吊销的 jti 不得被误判（否则用户会被莫名踢出）")
    }

    @Test
    fun `TTL 到点后吊销记录自动失效`() {
        val jwtId = "jti-expire-${UUID.randomUUID()}"

        // 令牌 400ms 后过期 ⇒ TTL 向上取整为 1 秒（见 revocationTtlSeconds 的取整理由）
        store.revoke(jwtId, Instant.now().plusMillis(400))
        assertEquals(1L, admin.sync().ttl(revocationKey(jwtId)), "TTL 应向上取整为 1 秒")

        Thread.sleep(1_400)

        // 方向很重要：现在保证的是"记录不早于令牌失效"。反过来（记录先消失）会让已吊销的令牌复活。
        // 附带结论：吊销记录不需要任何清理任务，Redis 自己过期即可。
        assertFalse(store.isRevoked(jwtId), "TTL 到点后吊销记录应自动失效")
        assertEquals(-2L, admin.sync().ttl(revocationKey(jwtId)), "键应已被 Redis 自动删除")
    }

    @Test
    fun `已过期令牌不写吊销记录`() {
        val jwtId = "jti-already-expired-${UUID.randomUUID()}"

        store.revoke(jwtId, Instant.now().minusSeconds(1))

        // 过期令牌本来就不可用，写记录只会白占内存
        assertEquals(0L, admin.sync().exists(revocationKey(jwtId)), "已过期令牌不应写吊销记录")
    }

    @Test
    fun `verifyConnection 能连上真实 Redis`() {
        store.verifyConnection() // 连不上即抛异常（"配了 redis 却没连上"必须在启动期暴露）
    }

    @Test
    fun `与进程内实现的 isRevoked 语义一致`() {
        val inMemory = InMemoryTokenRevocationStore()
        val expiresAt = Instant.now().plusSeconds(60)
        val jtis = (1..5).map { "jti-parity-$it-${UUID.randomUUID()}" }

        // 两边必须施加**同一组**事实，否则"一致"没有意义（本用例第一版就是错在这里：
        // Redis 侧吊销 5 个、内存侧只吊销 3 个，却断言两边判定相同）。
        // 留 2 个不吊销，让断言里既有 true 也有 false —— 两边都恒为 true 时"一致"是假通过。
        jtis.take(3).forEach { jwtId ->
            store.revoke(jwtId, expiresAt)
            inMemory.revoke(jwtId, expiresAt)
        }

        jtis.forEach { jwtId ->
            assertEquals(
                inMemory.isRevoked(jwtId),
                store.isRevoked(jwtId),
                "同一组吊销事实在两种实现下的判定必须一致：$jwtId",
            )
        }
        assertFalse(store.isRevoked(jtis.last()), "未吊销项在 Redis 实现里也必须为假")
        assertFalse(inMemory.isRevoked(jtis.last()), "未吊销项在进程内实现里也必须为假")
    }

    @Test
    fun `账号级吊销在 Redis 上保持毫秒精度 单调性与 TTL`() {
        val accountId = 900001L + (System.nanoTime() and 0xFFFF)
        val key = RedisTokenRevocationStore.accountRevocationKey(keyPrefix, accountId).also { writtenKeys += it }
        val earlier = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS)
        val later = earlier.plusMillis(250)

        store.revokeAllForAccount(accountId, later, java.time.Duration.ofSeconds(60))
        store.revokeAllForAccount(accountId, earlier, java.time.Duration.ofSeconds(30))

        assertEquals(later, store.revokedBefore(accountId), "较早时间戳不得覆盖较晚时间戳")
        val ttl = admin.sync().ttl(key)
        assertTrue(ttl in 55..60, "TTL 应保持为较长的 60 秒区间，实际 $ttl")
    }

    private fun revocationKey(jwtId: String): String =
        RedisTokenRevocationStore.revocationKey(keyPrefix, jwtId).also { writtenKeys += it }

    /** 连接串只从运行时参数读取：`-Dkmpc.redis.uri` 优先于环境变量 `KMPC_REDIS_URI`。 */
    private fun redisUri(): String =
        System.getProperty("kmpc.redis.uri")?.takeIf { it.isNotBlank() }
            ?: System.getenv("KMPC_REDIS_URI")?.takeIf { it.isNotBlank() }
            ?: error("缺少 Redis 连接串：请传 -Dkmpc.redis.uri=... 或设置 KMPC_REDIS_URI")
}
