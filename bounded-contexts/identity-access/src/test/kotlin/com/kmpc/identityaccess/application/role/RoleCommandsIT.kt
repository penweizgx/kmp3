package com.kmpc.identityaccess.application.role

import com.kmpc.identityaccess.application.RoleCodeAlreadyExistsException
import com.kmpc.identityaccess.application.RoleNotFoundException
import com.kmpc.identityaccess.application.port.RoleRepository
import com.kmpc.identityaccess.domain.role.ResourceCatalog
import com.kmpc.identityaccess.testsupport.IdentityAccessTestBase
import com.kmpc.identityaccess.testsupport.IdentityEventTypes
import com.kmpc.platform.domain.InvariantViolationException
import com.kmpc.platform.persistence.tenant.TenantContext
import com.kmpc.platform.persistence.tenant.TenantContextMissingException
import com.kmpc.platform.testing.TestTenants
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

/**
 * 角色目录命令的集成测试：`t_role` 是**租户表**，因此这里同时验证
 * 命令语义（E10/E11、code 唯一、全量替换）与**表级隔离**（分表路由、跨租户不可见）。
 */
class RoleCommandsIT : IdentityAccessTestBase() {

    @Autowired
    private lateinit var roles: RoleRepository

    /**
     * 用例用的两个权限码：从**资源目录**取（本模块声明的那一支），而不是写死字面量。
     *
     * 写死字面量会在目录改码时静默失效——用例仍"通过"，但它验证的已经不是真实存在的码了。
     */
    private val read = ResourceCatalog.IDENTITY_ACCOUNT.permissionCode!!
    private val manage = ResourceCatalog.IDENTITY_ROLE_MANAGE.permissionCode!!

    @Test
    fun `定义角色写入租户分表并记录 E10`() {
        val result = define(TestTenants.IDENTITY_A, "STUDENT_AFFAIRS")

        assertEquals(1, countRows("t_role_${TestTenants.IDENTITY_A}"))
        assertEquals(1, countRows("t_role_resource_${TestTenants.IDENTITY_A}", "resource_code = '$read'"))
        assertEquals(1, outboxCount(TestTenants.IDENTITY_A, IdentityEventTypes.ROLE_DEFINED))
        assertEquals(result.roleId, roleIdIn(TestTenants.IDENTITY_A, "STUDENT_AFFAIRS"))
    }

    @Test
    fun `模版表始终为空——写入必须落在租户分表`() {
        define(TestTenants.IDENTITY_A, "STUDENT_AFFAIRS")
        define(TestTenants.IDENTITY_B, "STUDENT_AFFAIRS")

        // 漏过租户改写的写入会落到模版表，这里立刻失败（基座的 @AfterEach 也会再断言一次）
        assertEquals(0, countRows("t_role"))
        assertEquals(0, countRows("t_role_resource"))
        assertEquals(1, countRows("t_role_${TestTenants.IDENTITY_A}"))
        assertEquals(1, countRows("t_role_${TestTenants.IDENTITY_B}"))
    }

    @Test
    fun `同一租户内角色 code 唯一，重复定义被拒绝`() {
        define(TestTenants.IDENTITY_A, "STUDENT_AFFAIRS")

        assertFailsWith<RoleCodeAlreadyExistsException> { define(TestTenants.IDENTITY_A, "STUDENT_AFFAIRS") }
        assertEquals(1, countRows("t_role_${TestTenants.IDENTITY_A}"))
        assertEquals(1, outboxCount(TestTenants.IDENTITY_A, IdentityEventTypes.ROLE_DEFINED))
    }

    @Test
    fun `不同租户可以有同名 code，且互相看不到对方的角色`() {
        val roleA = define(TestTenants.IDENTITY_A, "STUDENT_AFFAIRS")
        val roleB = define(TestTenants.IDENTITY_B, "STUDENT_AFFAIRS")

        // 权限码在租户分表里各自独立（同一 code 指向不同角色 id）
        assertEquals(1, countRows("t_role_${TestTenants.IDENTITY_A}"))
        assertEquals(1, countRows("t_role_${TestTenants.IDENTITY_B}"))
        // 同一 code 在两个租户里指向各自独立的角色（不是同一行被共享）
        assertNotEquals(roleA.roleId, roleB.roleId, "不同租户的同名 code 必须是两个独立角色")
        assertEquals(roleB.roleId, roleIdIn(TestTenants.IDENTITY_B, "STUDENT_AFFAIRS"))

        // B 租户上下文里读不到 A 的角色（表级隔离的直接断言）
        val foundInB = TenantContext.runWith(TestTenants.IDENTITY_B) { roles.findById(roleA.roleId) }
        assertNull(foundInB, "跨租户读取必须查无此角色（Druid 改写把查询指向了 B 的分表）")
    }

    @Test
    fun `变更角色权限是全量替换并记录 E11`() {
        val role = define(TestTenants.IDENTITY_A, "STUDENT_AFFAIRS", resources = setOf(read))

        TenantContext.runWith(TestTenants.IDENTITY_A) {
            changeRoleResourcesHandler.handle(ChangeRoleResourcesCmd(role.roleId, setOf(read, manage)))
        }

        assertEquals(2, countRows("t_role_resource_${TestTenants.IDENTITY_A}"))
        assertEquals(1, outboxCount(TestTenants.IDENTITY_A, IdentityEventTypes.ROLE_RESOURCES_CHANGED))

        // 再次替换为更小的集合：旧权限必须消失（"全量替换"而不是"追加"）
        TenantContext.runWith(TestTenants.IDENTITY_A) {
            changeRoleResourcesHandler.handle(ChangeRoleResourcesCmd(role.roleId, setOf(manage)))
        }
        assertEquals(1, countRows("t_role_resource_${TestTenants.IDENTITY_A}", "resource_code = '$manage'"))
        assertEquals(0, countRows("t_role_resource_${TestTenants.IDENTITY_A}", "resource_code = '$read'"))
    }

    @Test
    fun `未知权限码被拒绝，且不留下任何写入`() {
        assertFailsWith<InvariantViolationException> {
            define(TestTenants.IDENTITY_A, "STUDENT_AFFAIRS", resources = setOf("nope:nope:nope"))
        }
        assertEquals(0, countRows("t_role_${TestTenants.IDENTITY_A}"))
        assertEquals(0, outboxCount(TestTenants.IDENTITY_A, IdentityEventTypes.ROLE_DEFINED))
    }

    @Test
    fun `变更不存在的角色返回角色不存在`() {
        assertFailsWith<RoleNotFoundException> {
            TenantContext.runWith(TestTenants.IDENTITY_A) {
                changeRoleResourcesHandler.handle(ChangeRoleResourcesCmd(UNKNOWN_ROLE_ID, setOf(read)))
            }
        }
    }

    @Test
    fun `缺租户上下文时拒绝写入租户表`() {
        TenantContext.clear()

        assertFailsWith<TenantContextMissingException> {
            defineRoleHandler.handle(DefineRoleCmd("自定义角色", "STUDENT_AFFAIRS", setOf(read)))
        }
        assertEquals(0, countRows("t_role"))
        assertEquals(0, countRows("t_role_${TestTenants.IDENTITY_A}"))
    }

    @Test
    fun `并发定义同一 code 只有一个成功，唯一索引兜底`() {
        val threads = 4
        val start = CountDownLatch(1)
        val successes = AtomicInteger()
        val semanticFailures = AtomicInteger()
        val unexpected = java.util.Collections.synchronizedList(mutableListOf<Throwable>())
        val pool = Executors.newFixedThreadPool(threads)

        try {
            val futures = (1..threads).map {
                pool.submit {
                    start.await()
                    try {
                        define(TestTenants.IDENTITY_A, "STUDENT_AFFAIRS")
                        successes.incrementAndGet()
                    } catch (exception: RoleCodeAlreadyExistsException) {
                        semanticFailures.incrementAndGet()
                    } catch (exception: Throwable) {
                        unexpected.add(exception)
                    }
                }
            }
            start.countDown()
            futures.forEach { it.get(60, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }

        assertEquals(emptyList(), unexpected.map { "${it::class.simpleName}: ${it.message}" })
        assertEquals(1, successes.get(), "uk_t_role_tenant_code 必须只放行一个定义")
        assertEquals(threads - 1, semanticFailures.get())
        assertEquals(1, countRows("t_role_${TestTenants.IDENTITY_A}"))
    }

    private fun define(
        tenantId: Long,
        code: String,
        resources: Set<String> = setOf(read),
    ): DefineRoleResult = TenantContext.runWith(tenantId) {
        defineRoleHandler.handle(DefineRoleCmd(name = "自定义角色", code = code, localResourceCodes = resources))
    }

    private fun roleIdIn(tenantId: Long, code: String): Long? =
        TenantContext.runWith(tenantId) { roles.findByCode(code)?.id }

    private companion object {

        /**
         * 一个**不存在**的角色 id。
         *
         * 角色 id 是 `bigint` 主键，原先的占位值 `"not-a-role"` 不再成立；这里取一个正数
         * （`ChangeRoleResourcesHandler` 只把非正数当"空 id"拒绝，见它的 `requireInvariant`），
         * 但远在本模块测试用的 id 号段之外，因此必然查无此角色。
         */
        const val UNKNOWN_ROLE_ID = 999_999_999_999L
    }
}
