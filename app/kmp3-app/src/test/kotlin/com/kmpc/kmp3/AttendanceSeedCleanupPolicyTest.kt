package com.kmpc.kmp3

import com.kmpc.kmp3.support.AttendanceSeedCleanupPolicy
import com.kmpc.kmp3.support.AttendanceSeedTenant
import kotlin.test.*

class AttendanceSeedCleanupPolicyTest {
    private val name = "考勤 D2 演示租户"
    private val tenant = AttendanceSeedTenant(9_080_003, name, 101)

    @Test
    fun `同名业务租户混入时任何清理都不执行`() {
        assertRejected(listOf(tenant, tenant.copy(id = 1_000_009)))
        assertRejected(listOf(tenant.copy(id = 9_080_000)))
        assertRejected(listOf(tenant.copy(id = 9_090_000)))
    }

    @Test
    fun `保留号段也必须有同名且相同创建者的证据`() {
        assertRejected(listOf(tenant.copy(name = "其他演示")))
        assertRejected(listOf(tenant.copy(creatorAccountId = 102)))
        assertRejected(listOf(tenant), operator = null)
        assertRejected(listOf(tenant), accounts = setOf(102))
    }

    @Test
    fun `演示账号关联其他租户或创建其他租户时拒绝全批清理`() {
        assertRejected(listOf(tenant), linked = setOf(tenant.id, 1_000_009))
        assertRejected(listOf(tenant), created = setOf(tenant.id, 1_000_009))
    }

    @Test
    fun `所有归属校验通过后仅清理已证明的保留租户`() {
        val other = tenant.copy(id = AttendanceSeedCleanupPolicy.FIRST_TENANT)
        var cleaned = emptyList<Long>()
        AttendanceSeedCleanupPolicy.clean(listOf(tenant, other), name, 101, setOf(101, 102),
            setOf(tenant.id), setOf(tenant.id, other.id)) { cleaned = it }
        assertEquals(listOf(other.id, tenant.id), cleaned)
    }

    @Test
    fun `没有种子租户时不顺带删除保留账号`() {
        AttendanceSeedCleanupPolicy.clean(emptyList(), name, null, emptySet(), emptySet(), emptySet()) {
            fail("无种子不执行任何清理")
        }
    }

    private fun assertRejected(
        tenants: List<AttendanceSeedTenant>, operator: Long? = 101, accounts: Set<Long> = setOf(101, 102),
        linked: Set<Long> = emptySet(), created: Set<Long> = emptySet(),
    ) {
        var invoked = false
        assertFailsWith<IllegalArgumentException> {
            AttendanceSeedCleanupPolicy.clean(tenants, name, operator, accounts, linked, created) { invoked = true }
        }
        assertFalse(invoked)
    }
}
