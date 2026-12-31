package com.kmpc.identityaccess.infrastructure.security

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 吊销集的纯单测：进程内实现的行为 + Redis 实现的键/编码/TTL 计算（Redis I/O 由 IT 覆盖）。 */
class TokenRevocationStoreTest {

    private val now = Instant.parse("2026-09-16T08:00:00Z")

    private fun storeAt(instant: Instant = now) =
        InMemoryTokenRevocationStore(Clock.fixed(instant, ZoneOffset.UTC))

    @Test
    fun `吊销后即查到，未吊销的查不到`() {
        val store = storeAt()
        assertFalse(store.isRevoked("jti-1"))

        store.revoke("jti-1", now.plusSeconds(600))

        assertTrue(store.isRevoked("jti-1"))
        assertFalse(store.isRevoked("jti-2"), "吊销以 jti 为单位，不得影响其他令牌")
    }

    @Test
    fun `吊销记录只活到令牌自身过期`() {
        val store = storeAt()
        store.revoke("jti-1", now.plusSeconds(60))
        assertEquals(1, store.size())

        // 未过期：仍然吊销
        assertTrue(store.isRevoked("jti-1"))
        assertEquals(1, store.size())

        // 令牌已过期：记录被清掉（否则吊销集随运行时间无限增长）
        store.revoke("jti-2", now.minusSeconds(1))
        assertEquals(1, store.size(), "已过期的令牌不需要保留吊销记录")
        assertFalse(store.isRevoked("jti-2"))
    }

    @Test
    fun `重复吊销是幂等的`() {
        val store = storeAt()
        store.revoke("jti-1", now.plusSeconds(600))
        store.revoke("jti-1", now.plusSeconds(600))
        assertEquals(1, store.size())
        assertTrue(store.isRevoked("jti-1"))
    }

    @Test
    fun `账号级吊销记录相互隔离且保持单调不回退`() {
        val store = storeAt()
        assertNull(store.revokedBefore(1001L))

        val first = now.plusMillis(200)
        val later = now.plusMillis(800)
        store.revokeAllForAccount(1001L, later, Duration.ofDays(14))
        store.revokeAllForAccount(1001L, first, Duration.ofDays(14))

        assertEquals(later, store.revokedBefore(1001L), "较早时间戳不得覆盖较晚的吊销基准")
        assertNull(store.revokedBefore(1002L), "账号级吊销不得影响其他账号")
        assertFalse(store.isRevoked("1001"), "账号级吊销与 jti 键空间互不干扰")
        assertEquals(1, store.accountRevocationSize())
    }

    @Test
    fun `账号级吊销过期后自动失效且已过期请求不落记录`() {
        val current = AtomicReference(now)
        val clock = object : Clock() {
            override fun getZone(): ZoneOffset = ZoneOffset.UTC
            override fun withZone(zone: java.time.ZoneId?): Clock = this
            override fun instant(): Instant = current.get()
        }
        val store = InMemoryTokenRevocationStore(clock)

        store.revokeAllForAccount(1001L, now.minusSeconds(120), Duration.ofSeconds(60))
        assertNull(store.revokedBefore(1001L))
        assertEquals(0, store.accountRevocationSize())

        store.revokeAllForAccount(1001L, now, Duration.ofSeconds(30))
        assertEquals(now, store.revokedBefore(1001L))
        assertEquals(1, store.accountRevocationSize())

        current.set(now.plusSeconds(30))
        assertNull(store.revokedBefore(1001L))
        assertEquals(0, store.accountRevocationSize())
    }

    @Test
    fun `Redis 键名带前缀且账号级键与 jti 键空间隔离`() {
        val prefix = RedisTokenRevocationStore.DEFAULT_KEY_PREFIX
        assertEquals("${prefix}jti-1", RedisTokenRevocationStore.revocationKey(prefix, "jti-1"))
        assertEquals("custom:jti-1", RedisTokenRevocationStore.revocationKey("custom:", "jti-1"))
        assertEquals(
            "${prefix}account:1001",
            RedisTokenRevocationStore.accountRevocationKey(prefix, 1001L),
        )
        assertEquals(
            "custom:account:1001",
            RedisTokenRevocationStore.accountRevocationKey("custom:", 1001L),
        )
    }

    @Test
    fun `Redis 账号级吊销时间戳保留毫秒精度且单调判定正确`() {
        val instant = Instant.parse("2026-09-16T08:00:00.456Z")
        val encoded = RedisTokenRevocationStore.encodeRevokedAt(instant)
        assertEquals(instant.toEpochMilli().toString(), encoded)
        assertEquals(instant, RedisTokenRevocationStore.decodeRevokedAt(encoded))
        assertNull(RedisTokenRevocationStore.decodeRevokedAt(null))
        assertNull(RedisTokenRevocationStore.decodeRevokedAt("not-a-number"))

        assertTrue(RedisTokenRevocationStore.shouldReplaceRevocationTimestamp(null, 1000L))
        assertTrue(RedisTokenRevocationStore.shouldReplaceRevocationTimestamp(1000L, 1000L))
        assertTrue(RedisTokenRevocationStore.shouldReplaceRevocationTimestamp(1000L, 1001L))
        assertFalse(RedisTokenRevocationStore.shouldReplaceRevocationTimestamp(1001L, 1000L))
    }

    @Test
    fun `Redis TTL 等于令牌剩余寿命并按秒向上取整`() {
        val ttl = RedisTokenRevocationStore::revocationTtlSeconds

        // 900 秒整
        assertEquals(900L, ttl(now, now.plus(Duration.ofMinutes(15))))
        // 不足 1 秒的余量向上取整，避免"记录比令牌先消失"
        assertEquals(61L, ttl(now, now.plusMillis(60_500)))
        assertEquals(1L, ttl(now, now.plusMillis(1)))
        // 已过期：不写记录
        assertEquals(0L, ttl(now, now))
        assertEquals(0L, ttl(now, now.minusSeconds(1)))
    }
}
