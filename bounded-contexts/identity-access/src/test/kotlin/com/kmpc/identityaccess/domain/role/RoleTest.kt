package com.kmpc.identityaccess.domain.role

import com.kmpc.contracts.vo.PermissionTier
import com.kmpc.contracts.vo.ResourceNode
import com.kmpc.contracts.vo.ResourceType
import com.kmpc.platform.domain.InvariantViolationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** 角色聚合的纯单测（不启动 Spring）。 */
class RoleTest {

    private val read = "identity:account:read"
    private val manage = "identity:role:manage"

    /** 本用例用的可绑定权限集合：两个租户层码 + 一个平台层码（用于跨层校验）。 */
    private val bindable = BindablePermissions(
        tenantCodes = setOf(read, manage),
        platformCodes = setOf("tenant:onboarding:manage"),
    )

    @Test
    fun `定义角色产生 E10`() {
        val role = Role.define(
            roleId = ROLE_ID,
            tenantId = 9000601L,
            name = " 班主任 ",
            code = "HEAD_TEACHER",
            localResourceCodes = setOf(read),
            bindable = bindable,
        )

        assertEquals(ROLE_ID, role.id)
        assertEquals(9000601L, role.tenantId)
        assertEquals("班主任", role.name, "名称应去掉首尾空白")
        assertEquals(setOf(read), role.localResourceCodes)

        val event = role.pendingEvents.single() as RoleDefinedEvt
        assertEquals(ROLE_ID.toString(), event.aggregateId, "发件箱的 aggregateId 是通用字符串字段")
        assertEquals("HEAD_TEACHER", event.code)
        assertEquals(false, event.builtin)
        assertEquals(setOf(read), event.localResourceCodes)
    }

    @Test
    fun `定义角色时权限码必须在目录内且非空`() {
        assertFailsWith<InvariantViolationException> {
            Role.define(ROLE_ID, 9000601L, "班主任", "HEAD_TEACHER", setOf("does:not:exist"), bindable)
        }
        assertFailsWith<InvariantViolationException> {
            Role.define(ROLE_ID, 9000601L, "班主任", "HEAD_TEACHER", emptySet(), bindable)
        }
    }

    /**
     * 租户角色不得绑定平台层权限码（跨层提权）。
     *
     * 没有这条守卫，租户管理员可以给自己绑上 `tenant:onboarding:manage`——
     * 一条纯凭角色配置就能完成的提权。
     */
    @Test
    fun `定义角色时拒绝平台层权限码`() {
        val failure = assertFailsWith<InvariantViolationException> {
            Role.define(
                ROLE_ID, 9000601L, "班主任", "HEAD_TEACHER",
                setOf("tenant:onboarding:manage"), bindable,
            )
        }
        assertTrue(
            failure.message!!.contains("平台层"),
            "报错要点名是层级问题（而不是笼统的「不在目录内」）：${failure.message}",
        )
    }

    @Test
    fun `定义角色时 code 格式受校验`() {
        listOf("1BAD", "bad code", "x", "").forEach { code ->
            assertFailsWith<InvariantViolationException>("期望拒绝 code=$code") {
                Role.define(ROLE_ID, 9000601L, "班主任", code, setOf(read), bindable)
            }
        }
    }

    @Test
    fun `变更角色权限产生 E11 且是全量替换`() {
        val role = Role.define(ROLE_ID, 9000601L, "班主任", "HEAD_TEACHER", setOf(read), bindable)
        role.pullPendingEvents()

        role.changeResources(setOf(read, manage), bindable)

        assertEquals(setOf(manage, read), role.localResourceCodes)
        val event = role.pendingEvents.single() as RoleResourcesChangedEvt
        assertEquals(setOf(manage, read), event.localResourceCodes, "事件携带的是替换后的全量清单")
        assertEquals(9000601L, event.tenantId)
    }

    @Test
    fun `变更角色权限同样拒绝平台层权限码`() {
        val role = Role.define(ROLE_ID, 9000601L, "班主任", "HEAD_TEACHER", setOf(read), bindable)
        role.pullPendingEvents()

        assertFailsWith<InvariantViolationException> {
            role.changeResources(setOf("tenant:onboarding:manage"), bindable)
        }
        assertTrue(role.pendingEvents.isEmpty(), "被拒的变更不得留下事件")
    }

    /**
     * **2026-10-03 起 `builtin` 不再等于"不可改权限"**（本用例替换了原来的
     * `内置角色不可修改`）。
     *
     * 原来那条断言把两个属性混成了一个：`builtin` 保护的是"角色**本体**不可退役"，
     * 而"权限码能不能改"由 `customizable` 决定。租户管理员**必须**可改权限，
     * 否则"目录新增一条权限码，存量租户拿不到"这个病仍然无解（ADR-0008）。
     * 防自锁改由模板的 `retainedCodes` 守卫承担——见 `RoleTemplateStateTest`。
     */
    @Test
    fun `内置角色仍可定制（改权限），保护的是角色本体`() {
        val builtin = Role.define(
            ROLE_ID, null, "租户管理员", "TENANT_ADMIN", setOf(read), bindable, builtin = true,
        )
        builtin.pullPendingEvents()

        builtin.changeResources(setOf(read, manage), bindable)

        assertEquals(setOf(manage, read), builtin.localResourceCodes)
        assertEquals(1, builtin.pendingEvents.size, "内置角色改权限要发 E11（它不是不可触碰的）")
    }

    /**
     * `customizable = false`（三类教师角色）⇒ **任何路径**都不得把权限码存到租户本地。
     *
     * 这是 §4.4 的安全面：允许教师角色定制等于**每个老师都能把自己改成管理员**
     * （教师角色的权限来自任教派生，不是来自角色配置）。
     */
    @Test
    fun `不可定制的角色任何路径都改不了权限`() {
        val teacher = Role.define(
            ROLE_ID, 9000601L, "教师", "TEACHER", setOf(read), bindable,
            builtin = true, isAssignable = false, customizable = false,
        )
        teacher.pullPendingEvents()

        val failure = assertFailsWith<InvariantViolationException> {
            teacher.changeResources(setOf(manage), bindable)
        }
        assertTrue(
            failure.message!!.contains("不可定制"),
            "报错要点名 customizable（而不是笼统的「内置角色不可修改」）：${failure.message}",
        )
        assertTrue(teacher.pendingEvents.isEmpty(), "被拒的变更不得留下事件")
        assertEquals(setOf(read), teacher.localResourceCodes, "被拒的变更不得改动状态")
    }

    /** 内置角色的保护改在**退役**上：它是租户里唯一的自举入口，删掉后没有第二条路回来。 */
    @Test
    fun `内置角色不可退役`() {
        val builtin = Role.define(
            ROLE_ID, null, "租户管理员", "TENANT_ADMIN", setOf(read), bindable, builtin = true,
        )
        builtin.pullPendingEvents()

        val failure = assertFailsWith<InvariantViolationException> {
            builtin.retire(java.time.Instant.EPOCH, activeGrants = 0)
        }
        assertTrue(failure.message!!.contains("内置角色不可退役"))
        assertTrue(builtin.pendingEvents.isEmpty())
    }

    /** 退役的角色不得再改权限码：它的权限已经全部失效，"改一个失效对象"没有意义。 */
    @Test
    fun `退役角色不可变更权限`() {
        val role = Role.define(ROLE_ID, 9000601L, "班主任", "HEAD_TEACHER", setOf(read), bindable)
        role.retire(java.time.Instant.EPOCH, activeGrants = 0)
        role.pullPendingEvents()

        assertFailsWith<InvariantViolationException> {
            role.changeResources(setOf(manage), bindable)
        }
        assertTrue(role.pendingEvents.isEmpty())
    }

    /** 仍有生效授予的角色不可退役（否则被授予人会静默失去权限）。 */
    @Test
    fun `仍有生效授予的角色不可退役`() {
        val role = Role.define(ROLE_ID, 9000601L, "班主任", "HEAD_TEACHER", setOf(read), bindable)

        val failure = assertFailsWith<InvariantViolationException> {
            role.retire(java.time.Instant.EPOCH, activeGrants = 3)
        }
        assertTrue(failure.message!!.contains("3"), "报错要带上授予人数：${failure.message}")
        assertEquals(RoleStatus.ACTIVE, role.status)
    }

    @Test
    fun `权限清单未变化时拒绝记录无意义事件`() {
        val role = Role.define(ROLE_ID, 9000601L, "班主任", "HEAD_TEACHER", setOf(read), bindable)
        role.pullPendingEvents()

        assertFailsWith<InvariantViolationException> { role.changeResources(setOf(read), bindable) }
        assertTrue(role.pendingEvents.isEmpty())
    }

    @Test
    fun `从持久化重建不产生事件`() {
        val role = Role.rehydrate(
            roleId = ROLE_ID,
            tenantId = 9000601L,
            name = "班主任",
            code = "HEAD_TEACHER",
            localResourceCodes = setOf(read),
            builtin = false,
            isAssignable = true,
            customizable = true,
            templateCode = null,
            customized = false,
            status = RoleStatus.ACTIVE,
            createdAt = java.time.Instant.EPOCH,
            version = 2,
        )
        assertTrue(role.pendingEvents.isEmpty())
        assertEquals(2, role.version)
    }

    private companion object {

        /**
         * 角色 id：`bigint` 主键（原来是字符串）。用例里取一个普通的正整数编号，
         * 断言的是"id 被原样带进聚合与事件"，与具体的编号规则无关。
         */
        const val ROLE_ID = 2001L
    }
}

/**
 * 可绑定权限集合的纯单测。
 *
 * 它守的是"角色→权限码"这条链上的三道门：非空、存在、**层级**。
 * 第三道是 2026-09-23 新增的，前两道沿用自旧的 `PermissionCatalog.requireKnown`。
 */
class BindablePermissionsTest {

    private val bindable = BindablePermissions(
        tenantCodes = setOf("staff:employee:list", "org:node:read"),
        platformCodes = setOf("tenant:onboarding:manage"),
    )

    @Test
    fun `归一化去空白并按字典序返回`() {
        assertEquals(
            setOf("org:node:read", "staff:employee:list"),
            bindable.normalize(listOf(" staff:employee:list ", "org:node:read", "")),
        )
    }

    @Test
    fun `空清单被拒`() {
        assertFailsWith<InvariantViolationException> { bindable.normalize(emptyList()) }
        assertFailsWith<InvariantViolationException> { bindable.normalize(listOf("", "  ")) }
    }

    @Test
    fun `目录外的码被拒且点名到具体码`() {
        val failure = assertFailsWith<InvariantViolationException> {
            bindable.normalize(listOf("nope:nope:nope"))
        }
        assertTrue(failure.message!!.contains("nope:nope:nope"))
    }

    @Test
    fun `平台层的码被拒且报错与「不在目录」可区分`() {
        val failure = assertFailsWith<InvariantViolationException> {
            bindable.normalize(listOf("tenant:onboarding:manage"))
        }
        assertTrue(failure.message!!.contains("平台层"), "报错要点名层级：${failure.message}")
        assertTrue(
            !failure.message!!.contains("不在目录内"),
            "层级问题不该报成「不在目录内」，否则排查方向会跑偏",
        )
    }

    /** `fromResources` 只认有权限码的节点，并按 tier 分流。 */
    @Test
    fun `从资源树构造时按 tier 分流`() {
        val nodes = listOf(
            ResourceNode(
                code = "staff", type = ResourceType.DIRECTORY, name = "员工",
                tier = PermissionTier.TENANT,
            ),
            ResourceNode(
                code = "staff.employee", type = ResourceType.MENU, parentCode = "staff",
                name = "员工管理", route = "/x", component = "x",
                permissionCode = "staff:employee:list",
            ),
            ResourceNode(
                code = "tenant.onboarding", type = ResourceType.MENU, name = "入驻",
                route = "/y", component = "y", permissionCode = "tenant:onboarding:manage",
                tier = PermissionTier.PLATFORM,
            ),
        )

        val fromTree = BindablePermissions.fromResources(nodes)
        assertEquals(setOf("staff:employee:list"), fromTree.normalize(setOf("staff:employee:list")))
        assertFailsWith<InvariantViolationException> {
            fromTree.normalize(setOf("tenant:onboarding:manage"))
        }
    }
}
