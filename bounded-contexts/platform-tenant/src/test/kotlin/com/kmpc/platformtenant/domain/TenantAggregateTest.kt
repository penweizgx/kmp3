package com.kmpc.platformtenant.domain.model

import com.kmpc.contracts.event.TenantActivatedEvt
import com.kmpc.contracts.event.TenantRegisteredEvt
import com.kmpc.contracts.vo.TenantStatus
import com.kmpc.platform.domain.InvariantViolationException
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 租户聚合的不变量单测（纯领域，不启动 Spring）。
 *
 * 覆盖的是**租户 id 的 7 位编号范围**（`MIN_TENANT_ID`~`MAX_TENANT_ID`，非法值必须被拒）、
 * 状态机（ONBOARDING → ACTIVE）、R5（未就绪不得激活），
 * 以及一条容易在重构中被破坏的性质：**重建聚合不得产生事件**。
 */
class TenantAggregateTest {

    private val now: Instant = Instant.parse("2026-09-16T08:00:00Z")

    /**
     * 创建者账号 id（占位值）。
     *
     * 主键归一为 `Long` 之前这里用 `"admin-1"` 这类占位串；类型归一后非数字 id
     * **在类型上就不可表达**，因此换成任意正整数——本类是纯领域单测，
     * 账号 id 的唯一要求是 `> 0`（`Tenant.register` 的守卫）。
     */
    private val creatorAccountId: Long = 1L

    @Test
    fun `注册租户后为 ONBOARDING 并记录 E1`() {
        val tenant = newTenant()

        assertEquals(TenantStatus.ONBOARDING, tenant.status)
        assertNull(tenant.activatedAt)

        val event = tenant.pendingEvents.single() as TenantRegisteredEvt
        assertEquals(9000401L, event.tenantId)
        assertEquals("示范机构", event.name)
        assertEquals(creatorAccountId, event.creatorAccountId)
        assertEquals(now, event.registeredAt)
    }

    @Test
    fun `租户 id 不在 7 位编号范围内时拒绝注册`() {
        // 编号同时是分表后缀、单位 id 前缀与人工沟通凭据（旧设计的"6 位短码"已废弃），
        // 范围错了会让表名与单位 id 的推导一起错，必须在写入前拦住。
        //
        // 类型归一（String → Long）之后，"非数字字符"（旧的 "100000a"）与"空串"
        // **在类型上已不可能表达**，唯一还可能的非法值就是**越界**：
        // 下界之下（6 位编号 100001、刚被占用的 1000000）、上界之上（8 位编号 10000011）、
        // 以及非正数（0 / 负数）。这四类正是本条用例现在钉住的。
        listOf(0L, -1L, 100_001L, 1_000_000L, 10_000_011L, Long.MAX_VALUE).forEach { badId ->
            assertFailsWith<InvariantViolationException>("租户 id「$badId」应当被拒绝") {
                newTenant(tenantId = badId)
            }
        }
    }

    @Test
    fun `租户 id 落在 7 位编号范围内时接受注册`() {
        // 拒绝的**反面**同样要钉住：范围守卫若被写成"总是拒绝"（或边界写成开区间），
        // 上面那条用例照样全绿，而所有租户都开不出来。两个端点值都取一遍。
        listOf(Tenant.MIN_TENANT_ID, Tenant.MAX_TENANT_ID).forEach { boundaryId ->
            assertEquals(boundaryId, newTenant(tenantId = boundaryId).id)
        }
    }

    @Test
    fun `机构名称与创建者账号不能为空`() {
        assertFailsWith<InvariantViolationException> { newTenant(name = " ") }
        // 账号 id 是 `Long`：旧用例用空串表达"未提供"，现在用 0（以及负数）表达——
        // 守卫是 `creatorAccountId > 0`，"没给"与"给了个非法值"都被它拦住
        assertFailsWith<InvariantViolationException> { newTenant(creatorAccountId = 0L) }
        assertFailsWith<InvariantViolationException> { newTenant(creatorAccountId = -1L) }
    }

    @Test
    fun `步骤未收齐时不得激活`() {
        val tenant = newTenant()

        val failure = assertFailsWith<InvariantViolationException> {
            tenant.activate(onboardingReady = false, at = now)
        }

        assertTrue(failure.message!!.contains("入驻步骤未收齐"))
        assertEquals(TenantStatus.ONBOARDING, tenant.status)
        assertNull(tenant.activatedAt)
        // 失败的激活不得留下事件（E3 是"真的开通了"的事实，不能提前存在）
        assertEquals(1, tenant.pendingEvents.size)
    }

    @Test
    fun `步骤收齐后激活并发 E3`() {
        val tenant = newTenant()
        tenant.pullPendingEvents()

        tenant.activate(onboardingReady = true, at = now)

        assertEquals(TenantStatus.ACTIVE, tenant.status)
        assertEquals(now, tenant.activatedAt)
        assertTrue(tenant.isActive())

        val event = tenant.pendingEvents.single() as TenantActivatedEvt
        assertEquals(9000401L, event.tenantId)
        assertEquals(now, event.activatedAt)
    }

    @Test
    fun `已激活的租户不能再次激活`() {
        val tenant = newTenant()
        tenant.activate(onboardingReady = true, at = now)

        assertFailsWith<InvariantViolationException> {
            tenant.activate(onboardingReady = true, at = now.plusSeconds(60))
        }
    }

    @Test
    fun `重建聚合不产生任何事件`() {
        // 这条性质是防回归的关键：若重建复用 register(...)，
        // 每读一次租户就会重新发布一次 E1，发件箱里会堆出重复的注册事件
        val restored = Tenant.rehydrate(
            tenantId = 9000401L,
            name = "示范机构",
            address = null,
            creatorAccountId = creatorAccountId,
            registeredAt = now,
            status = TenantStatus.ACTIVE,
            activatedAt = now,
        )

        assertTrue(restored.pendingEvents.isEmpty())
        assertEquals(TenantStatus.ACTIVE, restored.status)
        assertTrue(restored.isActive())
    }

    @Test
    fun `重建不校验编号范围——读路径不得因历史数据弹守卫`() {
        // 库里已有的历史行可能早于新守卫上线（例如旧雪花 id 的租户）；
        // 读路径抛不变量异常会让"改这个租户"永远不可能，数据再也修不回来
        val restored = Tenant.rehydrate(
            tenantId = 867442011369472L,
            name = "历史租户",
            address = null,
            creatorAccountId = creatorAccountId,
            registeredAt = now,
            status = TenantStatus.ACTIVE,
            activatedAt = now,
        )

        assertEquals(867442011369472L, restored.id)
    }

    private fun newTenant(
        tenantId: Long = 9000401L,
        name: String = "示范机构",
        creatorAccountId: Long = this.creatorAccountId,
    ): Tenant = Tenant.register(
        tenantId = tenantId,
        name = name,
        creatorAccountId = creatorAccountId,
        registeredAt = now,
        address = "示例路 1 号",
    )
}
