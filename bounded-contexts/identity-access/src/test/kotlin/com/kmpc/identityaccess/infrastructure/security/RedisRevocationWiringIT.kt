package com.kmpc.identityaccess.infrastructure.security

import com.kmpc.identityaccess.application.port.TokenRevocationPort
import com.kmpc.identityaccess.testsupport.IdentityAccessTestApplication
import io.lettuce.core.RedisClient
import io.lettuce.core.api.StatefulRedisConnection
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.time.Instant
import java.util.UUID
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * `kmpc.identity.revocation.store=redis` 的**接线**验证：切到 redis 是否真的换了实现。
 *
 * 与 [RedisTokenRevocationStoreIT] 的分工：那个用例验证存储本身在真实 Redis 上的行为
 * （`SETEX`/`EXISTS`/TTL 到期），这个用例验证**配置开关到 Bean 的那一段接线**——
 * 单元测试与"存储本身正确"都证明不了"生产把开关拨到 redis 之后真的用上了它"。
 * 多实例部署必须切到 redis（进程内实现重启即丢、实例间不共享），因此这条接线值得一条用例。
 *
 * 关键断言是"事实出现在 Redis 里"而不是"Bean 的类型看起来对"：吊销后直接连 Redis 查键，
 * 键不存在就说明写入其实落在了别处（例如某个进程内实现），而这正是最坏的一类误接线：
 * 单实例测试全绿、上多实例后被吊销的令牌照常可用。
 *
 * 运行方式同 [RedisTokenRevocationStoreIT]（`-Dkmpc.redis.uri=...`），未提供连接串时整类跳过。
 *
 * **未覆盖**（诚实标注）："配了 redis 但连不上 ⇒ 启动失败"这条负向行为没有自动化用例——
 * 它需要一个**注定失败的上下文**，而目前测试基座只有一个共享上下文；该行为由
 * `RedisTokenRevocationStore.verifyConnection()` 的启动期探活实现，并已在本类的 KDoc
 * 与实现 KDoc 中标注，引入 Redis 的部署环境应人工确认一次。
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfSystemProperty(
    named = "kmpc.redis.uri",
    matches = ".+",
    disabledReason = "未提供 -Dkmpc.redis.uri=<Redis 连接串>（或环境变量 KMPC_REDIS_URI），本机/CI 无 Redis 时跳过",
)
@SpringBootTest(
    classes = [IdentityAccessTestApplication::class],
    properties = [
        "kmpc.identity.revocation.store=redis",
    ],
)
class RedisRevocationWiringIT {

    @Autowired
    private lateinit var revocation: TokenRevocationPort

    @Test
    fun `store 配置为 redis 时注入的是 Redis 实现而不是进程内实现`() {
        assertIs<RedisTokenRevocationStore>(
            revocation,
            "store=redis 时 TokenRevocationPort 必须是 Redis 实现；" +
                "拿到进程内实现意味着多实例部署下吊销会静默失效",
        )
    }

    @Test
    fun `通过端口吊销后 事实真的落在 Redis 里`() {
        val jwtId = "jti-wiring-${UUID.randomUUID()}"

        revocation.revoke(jwtId, Instant.now().plusSeconds(60))

        assertTrue(revocation.isRevoked(jwtId), "通过端口吊销后必须判定为已吊销")
        // 决定性证据：绕到 Redis 侧查键。若写入落在进程内实现，这里会查不到。
        val physicalKey = RedisTokenRevocationStore.revocationKey(keyPrefix(), jwtId)
        assertTrue(
            admin.sync().exists(physicalKey) > 0,
            "吊销事实必须在 Redis 里可见（键 $physicalKey）；查不到说明实际用的是别的存储实现",
        )
        assertFalse(
            revocation.isRevoked("jti-wiring-never-${UUID.randomUUID()}"),
            "未吊销的 jti 不得被误判",
        )
    }

    @AfterAll
    fun closeConnections() {
        // 清掉本类写下的键（逐个 DEL，绝不对共享实例 FLUSH）
        admin.sync().keys("${keyPrefix()}*").forEach { admin.sync().del(it) }
        admin.close()
        client.shutdown()
    }

    /** 与 `@DynamicPropertySource` 里写入的键前缀保持一致（每次运行独立，避免与其它环境互相污染）。 */
    private fun keyPrefix(): String = companionPrefix

    private val client: RedisClient = RedisClient.create(redisUri())
    private val admin: StatefulRedisConnection<String, String> = client.connect()

    private fun redisUri(): String = companionUri

    companion object {

        /** 本次运行的独立键前缀：存于常量，供 `@DynamicPropertySource` 与用例清理共用。 */
        private val companionPrefix = "kmpc:identity:revoked:it-wiring:${UUID.randomUUID()}:"

        private val companionUri: String =
            System.getProperty("kmpc.redis.uri")?.takeIf { it.isNotBlank() }
                ?: System.getenv("KMPC_REDIS_URI")?.takeIf { it.isNotBlank() }
                ?: error("缺少 Redis 连接串：请传 -Dkmpc.redis.uri=... 或设置 KMPC_REDIS_URI")

        @JvmStatic
        @DynamicPropertySource
        fun redisProperties(registry: DynamicPropertyRegistry) {
            registry.add("kmpc.identity.revocation.redis.uri") { companionUri }
            registry.add("kmpc.identity.revocation.redis.key-prefix") { companionPrefix }
        }
    }
}
