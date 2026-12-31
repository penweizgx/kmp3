package com.kmpc.identityaccess.application.auth

import com.kmpc.contracts.port.EmployeeRef
import com.kmpc.contracts.port.ParentDirectoryPort
import com.kmpc.contracts.port.StaffDirectoryPort
import com.kmpc.contracts.port.TenantBrief
import com.kmpc.contracts.port.TenantIdentity
import com.kmpc.contracts.port.TenantViewPort
import com.kmpc.contracts.port.WorkspaceBrief
import com.kmpc.contracts.vo.TenantStatus
import com.kmpc.identityaccess.application.platform.PlatformAccessService
import com.kmpc.identityaccess.application.port.PlatformOperatorRepository
import com.kmpc.identityaccess.application.port.RoleRepository
import com.kmpc.identityaccess.application.port.RoleTemplateRepository
import com.kmpc.identityaccess.application.port.UserAccountRepository
import com.kmpc.identityaccess.domain.account.Credential
import com.kmpc.identityaccess.domain.account.UserAccount
import com.kmpc.identityaccess.domain.platform.PlatformOperator
import com.kmpc.identityaccess.domain.role.ResourceTree
import com.kmpc.identityaccess.domain.role.Role
import com.kmpc.identityaccess.domain.role.RoleTemplate
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * M1 纯 Kotlin 单元测试：验证多租户工作空间合并（员工 + 家长双身份）与 `TenantAccessService` 家长准入/权限隔离。
 */
class ParentIdentityAccessTest {

    private val accountId = 1001L
    private val phone = "13800000001"
    private val tenantA = 1000001L
    private val tenantB = 1000002L
    private val tenantSuspended = 1000003L

    @Test
    fun `WorkspaceQueryService 合并员工与家长工作空间，排除非 ACTIVE 的家长租户`() {
        val staffDir = object : StaffDirectoryPort {
            override fun findWorkspaces(accountId: Long): List<WorkspaceBrief> = listOf(
                WorkspaceBrief(
                    tenantId = tenantA,
                    tenantName = "城北示范学校",
                    employeeId = 100000100001L,
                    employeeName = "王老师",
                    unitName = "城北校区",
                    platformAdmin = false,
                    tenantStatus = TenantStatus.ACTIVE,
                ),
            )
            override fun employeeOf(accountId: Long, tenantId: Long): EmployeeRef? = null
            override fun hasActiveGrants(roleCodes: Collection<String>): Boolean = false
            override fun countActiveGrants(roleCode: String): Long = 0L
        }
        val tenantView = object : TenantViewPort {
            override fun statusOf(tenantId: Long): TenantStatus? = when (tenantId) {
                tenantA, tenantB -> TenantStatus.ACTIVE
                tenantSuspended -> TenantStatus.SUSPENDED
                else -> null
            }
            override fun nameOf(tenantId: Long): String? = null
            override fun briefsOf(tenantIds: Collection<Long>): Map<Long, TenantBrief> = mapOf(
                tenantB to TenantBrief(tenantB, "阳光实验小学", TenantStatus.ACTIVE),
                tenantSuspended to TenantBrief(tenantSuspended, "停用学校", TenantStatus.SUSPENDED),
            ).filterKeys { it in tenantIds }
            override fun allTenants(): List<TenantBrief> = emptyList()
        }
        val parentDir = object : ParentDirectoryPort {
            override fun findParentTenantIds(phone: String): Set<Long> = setOf(tenantA, tenantB, tenantSuspended)
            override fun hasActiveGuardianInTenant(phone: String, tenantId: Long): Boolean = true
        }

        val query = WorkspaceQueryService(staffDir, tenantView, parentDir)
        val result = query.workspacesOf(accountId, phone, platformAdmin = false)

        assertEquals(listOf(tenantA, tenantB), result.map { it.tenantId })
        assertEquals(listOf(TenantIdentity.STAFF, TenantIdentity.PARENT), result[0].identities)
        assertEquals(100000100001L, result[0].employeeId)

        assertEquals(listOf(TenantIdentity.PARENT), result[1].identities)
        assertNull(result[1].employeeId)
        assertEquals("阳光实验小学", result[1].tenantName)
    }

    @Test
    fun `TenantAccessService 允许纯家长进入 ACTIVE 租户且权限码为空集，无关系时拒绝`() {
        val account = UserAccount.register(
            accountId = accountId,
            phone = phone,
            credential = Credential("bcrypt-v1", "hashed"),
            email = null,
            registeredAt = Instant.parse("2026-01-01T00:00:00Z"),
        )
        val accounts = object : UserAccountRepository {
            override fun findById(accountId: Long): UserAccount? = if (accountId == this@ParentIdentityAccessTest.accountId) account else null
            override fun findByPhone(phone: String): UserAccount? = null
            override fun findPage(
                keyword: String?,
                disabled: Boolean?,
                offset: Int,
                limit: Int,
            ): Pair<List<UserAccount>, Long> = emptyList<UserAccount>() to 0L
            override fun save(account: UserAccount) {}
        }
        val staffDir = object : StaffDirectoryPort {
            override fun findWorkspaces(accountId: Long): List<WorkspaceBrief> = emptyList()
            override fun employeeOf(accountId: Long, tenantId: Long): EmployeeRef? = null
            override fun hasActiveGrants(roleCodes: Collection<String>): Boolean = false
            override fun countActiveGrants(roleCode: String): Long = 0L
        }
        val tenantView = object : TenantViewPort {
            override fun statusOf(tenantId: Long): TenantStatus? =
                if (tenantId == tenantA || tenantId == tenantB) TenantStatus.ACTIVE else null
            override fun nameOf(tenantId: Long): String? = null
            override fun briefsOf(tenantIds: Collection<Long>): Map<Long, TenantBrief> = emptyMap()
            override fun allTenants(): List<TenantBrief> = emptyList()
        }
        val parentDir = object : ParentDirectoryPort {
            override fun findParentTenantIds(phone: String): Set<Long> = setOf(tenantA)
            override fun hasActiveGuardianInTenant(phone: String, tenantId: Long): Boolean = tenantId == tenantA
        }
        val emptyRoles = object : RoleRepository {
            override fun findById(roleId: Long): Role? = null
            override fun findByCode(code: String): Role? = null
            override fun findAllByCodes(codes: Collection<String>): List<Role> = emptyList()
            override fun findAllByTemplateCodes(templateCodes: Collection<String>): List<Role> = emptyList()
            override fun findAll(): List<Role> = emptyList()
            override fun save(role: Role) {}
        }
        val emptyTemplates = object : RoleTemplateRepository {
            override fun findByCode(templateCode: String): RoleTemplate? = null
            override fun findByCodes(templateCodes: Collection<String>): List<RoleTemplate> = emptyList()
            override fun findByRoleCode(roleCode: String): RoleTemplate? = null
            override fun findAll(): List<RoleTemplate> = emptyList()
            override fun save(template: RoleTemplate): RoleTemplate = template
        }
        val emptyOps = object : PlatformOperatorRepository {
            override fun findEnabledByAccountId(accountId: Long): List<PlatformOperator> = emptyList()
        }
        val tree = ResourceTree(
            listOf(
                com.kmpc.contracts.vo.ResourceNode(
                    code = "demo.menu",
                    type = com.kmpc.contracts.vo.ResourceType.MENU,
                    name = "演示菜单",
                    route = "/demo",
                    component = "DemoView",
                    permissionCode = "demo:item:read",
                ),
            ),
        )
        val platformAccess = PlatformAccessService(emptyOps, tree)

        val service = TenantAccessService(
            staffDirectory = staffDir,
            tenantView = tenantView,
            roles = emptyRoles,
            templates = emptyTemplates,
            resourceTree = tree,
            platformAccess = platformAccess,
            accounts = accounts,
            parentDirectory = parentDir,
        )

        val access = service.authorize(accountId, tenantA, platformAdmin = false)
        assertEquals(tenantA, access.tenantId)
        assertNull(access.employeeId)
        assertEquals(phone, access.phone)
        assertEquals(setOf(TenantIdentity.PARENT), access.identities)
        assertTrue(access.authorities.isEmpty(), "纯家长权限码必须为空集")

        assertFailsWith<TenantAccessDeniedException> {
            service.authorize(accountId, tenantB, platformAdmin = false)
        }
    }
}
