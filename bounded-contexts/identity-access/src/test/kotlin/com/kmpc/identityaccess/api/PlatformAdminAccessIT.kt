package com.kmpc.identityaccess.api

import com.kmpc.contracts.vo.PermissionTier
import com.kmpc.contracts.vo.TenantStatus
import com.kmpc.identityaccess.domain.platform.PlatformRoleCodes
import com.kmpc.identityaccess.testsupport.IdentityAccessTestBase
import com.kmpc.platform.testing.TestTenants
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 平台管理员准入与权限集成测试（M5）：守护 fail-closed、授予/撤销即时生效、
 * 以及进租户权限码与内置 `tenant-admin` 完全一致三条性质。
 * 详见 `docs/backend/design-notes/identity-access.md`。
 */
class PlatformAdminAccessIT : IdentityAccessTestBase() {

    @Test
    fun `未登记平台授权的账号不是平台管理员`() {
        register(DEFAULT_PHONE)

        val response = login(DEFAULT_PHONE)
        assertEquals(200, response.status, response.contentAsString)
        assertEquals(false, read<Boolean>(response, "$.data.platformAdmin"))
        assertEquals(
            emptyList(),
            readLongList(response, "$.data.workspaces[*].tenantId"),
            "没有员工关系、也没有平台身份 ⇒ 一个工作空间都没有（'账号能进所有租户'是必须避免的错误）",
        )
    }

    @Test
    fun `平台管理员登录后工作空间是全部非 CLOSED 租户且员工字段为空`() {
        val accountId = register(DEFAULT_PHONE)
        // 三个租户三种状态：ACTIVE / ONBOARDING 能进，CLOSED 不能进（也不该被列出来）
        tenantView.put(TestTenants.IDENTITY_A, TenantStatus.ACTIVE)
        tenantView.put(TestTenants.IDENTITY_B, TenantStatus.ONBOARDING)
        tenantView.put(CLOSED_TENANT, TenantStatus.CLOSED)
        grantPlatformOperator(accountId)

        val response = login(DEFAULT_PHONE)
        assertEquals(200, response.status, response.contentAsString)
        assertEquals(true, read<Boolean>(response, "$.data.platformAdmin"))

        assertEquals(
            listOf(TestTenants.IDENTITY_A, TestTenants.IDENTITY_B),
            readLongList(response, "$.data.workspaces[*].tenantId"),
            "平台管理员的工作空间 = 平台上全部非 CLOSED 租户（按 id 升序）：" +
                "ONBOARDING 也算（他要能进去把入驻跑完），CLOSED 不算（租户已终结）",
        )
        listOf(0, 1).forEach { index ->
            val path = "$.data.workspaces[$index]"
            assertEquals(true, read<Boolean>(response, "$path.platformAdmin"))
            assertNull(
                read<String>(response, "$path.employeeId"),
                "平台管理员在这些租户里**没有员工关系**，因此 employeeId 必须是 null——" +
                    "绝不为了界面好看填一个假 id（那会被当成真实员工去查询、授权、发通知）",
            )
            assertNull(read<String>(response, "$path.employeeName"))
            assertNull(read<String>(response, "$path.unitName"))
        }
        assertEquals("ACTIVE", readString(response, "$.data.workspaces[0].tenantStatus"))
        assertEquals(
            "ONBOARDING",
            readString(response, "$.data.workspaces[1].tenantStatus"),
            "状态如实回传：前端要把它标成'入驻中'，而不是让用户点进去才发现打不开",
        )
    }

    @Test
    fun `平台管理员进没有员工关系的租户：拿租户层全集权限，与内置租户管理员一致`() {
        val accountId = register(DEFAULT_PHONE)
        grantPlatformOperator(accountId)
        val token = loginAccessToken(DEFAULT_PHONE)

        val response = getJson("/api/identity/me", token, tenantId = TestTenants.IDENTITY_B)
        assertEquals(
            200,
            response.status,
            "平台管理员进**任何非 CLOSED 租户**都不需要员工关系：这正是'可以操作所有租户'的含义",
        )
        val tenantTierCodes = resourceTree.permissionCodesOfTier(PermissionTier.TENANT)
        assertTrue(
            tenantTierCodes.isNotEmpty(),
            "目录里一个租户层码都没有 ⇒ 下面那条等式退化成'空 == 空'，什么也证明不了",
        )
        assertEquals(
            tenantTierCodes,
            readList(response, "$.data.authorities").toSet(),
            "平台管理员在租户内的权限集必须**恰好等于**目录里 tier = TENANT 的全部码——" +
                "与内置 tenant-admin 角色用的是同一个 `ResourceTree.permissionCodesOfTier`，" +
                "因此目录新增一个租户层码会同时到达两者，不需要改两处",
        )

        // 有租户、但没有员工：两件事都必须如实回传，前端才分得清"平台范围"与"数据缺失"
        assertEquals(true, read<Boolean>(response, "$.data.platformAdmin"))
        assertNull(
            read<String>(response, "$.data.currentTenant.employeeId"),
            "他在这个租户确实没有员工关系——回 null 而不是报错，也不编一个员工",
        )
        assertEquals(true, read<Boolean>(response, "$.data.currentTenant.platformAdmin"))
    }

    @Test
    fun `平台管理员在不带租户头的请求上拿到平台层权限码全集`() {
        val accountId = register(DEFAULT_PHONE)
        grantPlatformOperator(accountId)

        val response = getJson("/api/identity/me", loginAccessToken(DEFAULT_PHONE))
        assertEquals(200, response.status, response.contentAsString)

        val platformTierCodes = resourceTree.permissionCodesOfTier(PermissionTier.PLATFORM)
        assertEquals(
            platformTierCodes,
            readList(response, "$.data.authorities").toSet(),
            "不带 X-Tenant-Id 时，平台管理员拿到的必须是平台层码全集（入驻与租户清单端点靠它放行）",
        )
        assertTrue(
            "platform:onboarding:create" in platformTierCodes,
            "缺少 platform:onboarding:create ⇒ 平台管理员开不了租户（M5 那个缺口会以另一种形式回来）",
        )
        assertEquals(
            listOf(TestTenants.IDENTITY_A, TestTenants.IDENTITY_B),
            readLongList(response, "$.data.workspaces[*].tenantId"),
            "同一份响应里的工作空间仍是全部非 CLOSED 租户（@BeforeEach 把 A/B 置为 ACTIVE）",
        )
    }

    @Test
    fun `不在平台授权表里的账号在不带租户头的请求上没有任何权限码`() {
        seedAccountWithReadPermission(TestTenants.IDENTITY_A, DEFAULT_PHONE)

        val response = getJson("/api/identity/me", loginAccessToken(DEFAULT_PHONE))
        assertEquals(200, response.status, response.contentAsString)

        assertEquals(
            emptyList(),
            readList(response, "$.data.authorities"),
            "普通账号在不带租户头时**没有任何权限码**：他的权限只在具体租户里有意义。" +
                "若这里出现平台层码，说明平台身份判定被放宽了（那是提权）",
        )
        assertEquals(false, read<Boolean>(response, "$.data.platformAdmin"))
    }

    @Test
    fun `撤销平台授权后同一个令牌立刻失去平台能力`() {
        val accountId = register(DEFAULT_PHONE)
        grantPlatformOperator(accountId)
        val token = loginAccessToken(DEFAULT_PHONE)
        assertEquals(true, read<Boolean>(getJson("/api/identity/me", token), "$.data.platformAdmin"))

        revokePlatformOperator(accountId)

        val afterRevoke = getJson("/api/identity/me", token)
        assertEquals(
            false,
            read<Boolean>(afterRevoke, "$.data.platformAdmin"),
            "撤销必须**立刻**生效且不需要重新登录：平台身份每请求现读 p_platform_operator，不进令牌",
        )
        assertEquals(
            emptyList(),
            readList(afterRevoke, "$.data.authorities"),
            "失去平台身份后，不带租户头的请求也不再有任何权限码",
        )
        assertEquals(
            emptyList(),
            readLongList(afterRevoke, "$.data.workspaces[*].tenantId"),
            "工作空间也回到'只有员工关系'——撤销必须把'能进所有租户'一起收回",
        )
        assertEquals(
            0L,
            countRows("p_platform_operator", "account_id = $accountId AND enabled = b'1'"),
            "撤销是置 enabled = 0（不再有生效行）",
        )
        assertEquals(
            1L,
            countRows("p_platform_operator", "account_id = $accountId"),
            "…但**保留行**：审计要能回答'他曾经是平台管理员吗、什么时候不是的'",
        )
    }

    @Test
    fun `已撤销的平台授权行不算平台管理员`() {
        val accountId = register(DEFAULT_PHONE)
        grantPlatformOperator(accountId)
        revokePlatformOperator(accountId)

        assertEquals(false, read<Boolean>(login(DEFAULT_PHONE), "$.data.platformAdmin"))
        assertEquals(
            400,
            getJson("/api/identity/me", loginAccessToken(DEFAULT_PHONE), tenantId = TestTenants.IDENTITY_B).status,
            "已撤销 ⇒ 进租户回到'必须有员工关系'的常规判定（这里没有 ⇒ 400 + 10005）",
        )
    }

    @Test
    fun `未知的平台角色码不构成平台管理员`() {
        val accountId = register(DEFAULT_PHONE)
        // 表里可以有任意 role_code（它是数据），但代码只认 PlatformRoleCodes 里声明过的值。
        // 造这一条的理由："平台授权表里有一行" 不等于 "他是平台管理员"——
        // 若判定写成"查得到行就算"，那么一次误插（比如把别的系统的一行导进来）就是一次提权。
        grantPlatformOperator(accountId, roleCode = "platform-superuser")

        val response = login(DEFAULT_PHONE)
        assertEquals(
            false,
            read<Boolean>(response, "$.data.platformAdmin"),
            "未知 role_code 必须 fail-closed（PlatformRoleCodes 是唯一的真值来源）",
        )
        assertEquals(
            emptyList(),
            readLongList(response, "$.data.workspaces[*].tenantId"),
            "不是平台管理员 ⇒ 工作空间回到员工关系口径（这里为空）",
        )
    }

    @Test
    fun `平台角色码集合变了必须重新审视伞语义与运维文档`() {
        assertEquals(
            setOf("platform-admin"),
            PlatformRoleCodes.ALL,
            "新增/改动平台角色码会影响 `hasPlatformRole` 的伞语义（platform-admin 视为持有全部平台能力）" +
                "与 docs/RUNBOOK.md 的登记 SQL，必须一起改；这条断言就是那个提醒",
        )
    }

    private companion object {
        /**
         * 一个**只用来验证"CLOSED 不能进"**的租户（identity 保留号段 `9000601~9000699` 内）。
         *
         * 它只存在于 [com.kmpc.identityaccess.testsupport.TestTenantViewPort] 里，不落任何表：
         * 本用例要证明的是"列工作空间与放行时的状态过滤对不对"，而不是"数据库里有没有这个租户"。
         */
        const val CLOSED_TENANT = 9000699L
    }
}
