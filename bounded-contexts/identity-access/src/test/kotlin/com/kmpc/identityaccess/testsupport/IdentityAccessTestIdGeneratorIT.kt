package com.kmpc.identityaccess.testsupport

import com.kmpc.platform.domain.id.IdGenerator
import com.kmpc.platform.domain.id.SnowflakeIdGenerator
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import kotlin.test.assertFalse

/**
 * 回归用例：本模块的测试上下文**必须**提供确定性 id 替身。
 *
 * 它钉住的是一条真实的随机红灯（整仓 `./gradlew build --rerun-tasks` 实测过一次）：
 * `RoleCommandsIT`「并发定义同一 code 只有一个成功，唯一索引兜底」收到的异常是
 * `Duplicate entry '867463852781568' for key 't_role_9000601.PRIMARY'`——不是它要验证的
 * `uk_t_role_tenant_code`，而是**两次生成拿到了同一个 id**。原因是测试上下文原先直接吃
 * 自动装配的生产 `SnowflakeIdGenerator`，而它当时把节点号编码进了时间戳的低位，相邻毫秒的 id 可能相同
 * （位布局缺陷已于 2026-09-17 修好，`NODE_SHIFT` 12 → 22，确定性证据见 `platform/platform-domain`
 * 的 `SnowflakeIdGeneratorTest`）。
 *
 * **缺陷修好后这条规矩仍然成立**，理由与缺陷无关：本模块有两条 4 线程并发用例，断言
 * "除唯一索引裁决出的语义化异常外不得有别的异常"，这要求 id 生成**完全确定**、不随机器负载与
 * 线程调度变化（生产实现的 id 由系统时钟推导）。
 *
 * 继承 [IdentityAccessTestBase] 只为复用同一个 Spring 上下文（该基座已经拉起了本模块的上下文，
 * 另起一份既慢又多一份 Druid 池）；本用例自己不写任何数据。
 *
 * 这条断言是**确定性**的：任何人把 [IdentityAccessTestApplication.testIdGenerator] 删掉
 * （或让本模块用回生产实现），它立刻变红，不再依赖"多跑几次碰巧不红"。
 */
class IdentityAccessTestIdGeneratorIT : IdentityAccessTestBase() {

    @Autowired private lateinit var idGenerator: IdGenerator

    @Test
    fun `测试上下文必须提供确定性 id 替身而不是依赖系统时钟的雪花生成器`() {
        assertFalse(
            idGenerator is SnowflakeIdGenerator,
            "本模块的测试不得使用生产的雪花生成器：它的 id 由系统时钟推导，" +
                "而本模块的 4 线程并发用例需要 id 生成完全确定（否则断言会随机器负载与线程调度变化）。" +
                "请像 org-structure 一样提供固定起始号的 IdGenerator 替身。",
        )
    }
}
