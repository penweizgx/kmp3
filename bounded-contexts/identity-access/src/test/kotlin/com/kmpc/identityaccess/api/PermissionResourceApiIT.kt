package com.kmpc.identityaccess.api

import com.kmpc.identityaccess.application.role.DefineRoleCmd
import com.kmpc.identityaccess.infrastructure.catalog.PermissionResourceRegistrar
import com.kmpc.identityaccess.testsupport.IdentityAccessTestBase
import com.kmpc.platform.persistence.tenant.TenantContext
import com.kmpc.platform.testing.TestTenants
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import kotlin.test.assertEquals

/**
 * 权限资源 CRUD 的 HTTP 集成用例。
 *
 * 这里走真实过滤器链、真实 `p_resource` 与真实 MySQL；测试数据用
 * `identity.role.test-` 前缀隔离，避免整表清空平台共享目录。
 */
class PermissionResourceApiIT : IdentityAccessTestBase() {

    @Autowired
    private lateinit var registrar: PermissionResourceRegistrar

    /** CRUD 接口现阶段只要求登录；测试用只读角色造一个可登录账号。 */
    private fun loginWithReadRole(): String {
        seedAccountWithReadPermission(TestTenants.IDENTITY_A, PHONE)
        return loginAccessToken(PHONE)
    }

    @Test
    fun `未登录访问权限资源接口返回 401`() {
        val response = getJson("/api/permission-resources")
        assertEquals(401, response.status)
    }

    @Test
    fun `权限资源 CRUD 全链路可维护树并支持动态角色绑定`() {
        val token = loginWithReadRole()
        assertEquals(200, getJson("/api/permission-resources", token).status)

        // 一级目录
        val directory = postJson(
            "/api/permission-resources",
            """
            {
              "code": "$DIRECTORY_CODE", "type": "DIRECTORY", "name": "测试目录",
              "sort": 900, "tier": "TENANT"
            }
            """.trimIndent(),
            token,
        )
        assertEquals(200, directory.status, directory.contentAsString)
        assertEquals("MANUAL", readString(directory, "$.data.source"))
        assertEquals("测试目录", readString(directory, "$.data.resource.name"))

        // 菜单挂在目录下，按钮携带可绑定权限码
        val menu = postJson(
            "/api/permission-resources",
            """
            {
              "code": "$MENU_CODE", "type": "MENU", "parentCode": "$DIRECTORY_CODE",
              "name": "测试页面", "route": "/identity/test-resource",
              "component": "identity/TestResource", "sort": 10, "tier": "TENANT"
            }
            """.trimIndent(),
            token,
        )
        assertEquals(200, menu.status, menu.contentAsString)

        val button = postJson(
            "/api/permission-resources",
            """
            {
              "code": "$BUTTON_CODE", "type": "BUTTON", "parentCode": "$MENU_CODE",
              "name": "保存测试资源", "sort": 10,
              "permissionCode": "$PERMISSION_CODE", "tier": "TENANT"
            }
            """.trimIndent(),
            token,
        )
        assertEquals(200, button.status, button.contentAsString)

        // 更新是全量替换；路径已标识资源，请求体不再传 code
        val updated = postJson(
            "/api/permission-resources/$DIRECTORY_CODE/update",
            """{"type":"DIRECTORY","name":"测试目录（已更新）","sort":901,"tier":"TENANT"}""",
            token,
        )
        assertEquals(200, updated.status, updated.contentAsString)
        assertEquals("测试目录（已更新）", readString(updated, "$.data.resource.name"))

        // 新建的手工节点立即可被角色绑定：角色校验读的是 DB 活动树，不是启动静态树
        TenantContext.runWith(TestTenants.IDENTITY_A) {
            defineRoleHandler.handle(
                DefineRoleCmd(
                    name = "资源测试角色",
                    code = ROLE_CODE,
                    localResourceCodes = setOf(PERMISSION_CODE),
                ),
            )
        }

        // 删除按层级逐个执行；标退役保留同键，便于解释历史角色绑定
        assertEquals(200, postJson("/api/permission-resources/$BUTTON_CODE/delete", "{}", token).status)
        assertEquals(200, postJson("/api/permission-resources/$MENU_CODE/delete", "{}", token).status)
        val deleted = postJson("/api/permission-resources/$DIRECTORY_CODE/delete", "{}", token)
        assertEquals(200, deleted.status, deleted.contentAsString)
        assertEquals("MANUAL", readString(deleted, "$.data.source"))
        assertEquals(0, countRows("p_resource", "code = '$DIRECTORY_CODE' AND retired_at IS NULL"))
    }

    @Test
    fun `根菜单与菜单下子菜单可维护`() {
        val token = loginWithReadRole()

        val rootMenu = postJson(
            "/api/permission-resources",
            """
            {
              "code": "$ROOT_MENU_CODE", "type": "MENU", "name": "根菜单",
              "route": "/identity/test-root-menu", "component": "identity/TestRootMenu",
              "sort": 900, "tier": "TENANT"
            }
            """.trimIndent(),
            token,
        )
        assertEquals(200, rootMenu.status, rootMenu.contentAsString)

        val childMenu = postJson(
            "/api/permission-resources",
            """
            {
              "code": "$CHILD_MENU_CODE", "type": "MENU", "parentCode": "$ROOT_MENU_CODE",
              "name": "子菜单", "route": "/identity/test-child-menu",
              "component": "identity/TestChildMenu", "sort": 10, "tier": "TENANT"
            }
            """.trimIndent(),
            token,
        )
        assertEquals(200, childMenu.status, childMenu.contentAsString)

        assertEquals(200, postJson("/api/permission-resources/$CHILD_MENU_CODE/delete", "{}", token).status)
        assertEquals(200, postJson("/api/permission-resources/$ROOT_MENU_CODE/delete", "{}", token).status)
    }

    @Test
    fun `代码目录节点不允许后台修改或删除`() {
        val token = loginWithReadRole()

        val update = postJson(
            "/api/permission-resources/identity.role/update",
            """{"type":"MENU","name":"后台改名","route":"/identity/roles","component":"identity/RoleList","tier":"TENANT"}""",
            token,
        )
        assertEquals(400, update.status, update.contentAsString)
        assertEquals(10018, read<Number>(update, "$.code").toInt())

        val delete = postJson("/api/permission-resources/identity.role/delete", "{}", token)
        assertEquals(400, delete.status, delete.contentAsString)
        assertEquals(10018, read<Number>(delete, "$.code").toInt())
    }

    @Test
    fun `存在子节点的权限资源不能直接删除`() {
        val token = loginWithReadRole()
        assertEquals(
            200,
            postJson(
                "/api/permission-resources",
                """
                { "code": "$DIRECTORY_CODE", "type": "DIRECTORY", "name": "父节点", "sort": 900 }
                """.trimIndent(),
                token,
            ).status,
        )
        assertEquals(
            200,
            postJson(
                "/api/permission-resources",
                """
                {
                  "code": "$MENU_CODE", "type": "MENU", "parentCode": "$DIRECTORY_CODE",
                  "name": "子页面", "route": "/identity/test-resource",
                  "component": "identity/TestResource", "sort": 10
                }
                """.trimIndent(),
                token,
            ).status,
        )

        val blocked = postJson("/api/permission-resources/$DIRECTORY_CODE/delete", "{}", token)
        assertEquals(400, blocked.status, blocked.contentAsString)
        assertEquals(10019, read<Number>(blocked, "$.code").toInt())

        assertEquals(200, postJson("/api/permission-resources/$MENU_CODE/delete", "{}", token).status)
        assertEquals(200, postJson("/api/permission-resources/$DIRECTORY_CODE/delete", "{}", token).status)
    }

    @Test
    fun `重复节点标识被拒绝`() {
        val token = loginWithReadRole()
        val response = postJson(
            "/api/permission-resources",
            """
            {
              "code": "identity.role", "type": "MENU", "parentCode": "identity",
              "name": "重复节点", "route": "/identity/roles", "component": "identity/RoleList",
              "tier": "TENANT"
            }
            """.trimIndent(),
            token,
        )
        assertEquals(400, response.status, response.contentAsString)
        assertEquals(10017, read<Number>(response, "$.code").toInt())
    }

    @Test
    fun `启动登记器不会退役后台维护资源`() {
        val token = loginWithReadRole()
        val created = postJson(
            "/api/permission-resources",
            """
            {
              "code": "$REGISTRAR_CODE", "type": "DIRECTORY", "name": "登记器保护节点",
              "sort": 950, "tier": "TENANT"
            }
            """.trimIndent(),
            token,
        )
        assertEquals(200, created.status, created.contentAsString)

        registrar.register()

        assertEquals(
            1,
            countRows("p_resource", "code = '$REGISTRAR_CODE' AND source = 'MANUAL' AND retired_at IS NULL"),
        )
    }

    private companion object {
        const val PHONE = "13999990123"
        const val ROLE_CODE = "RESOURCE_TEST_READER"
        const val DIRECTORY_CODE = "identity.role.test-resource"
        const val MENU_CODE = "identity.role.test-resource.page"
        const val BUTTON_CODE = "identity.role.test-resource.save"
        const val REGISTRAR_CODE = "identity.role.test-registrar"
        const val ROOT_MENU_CODE = "identity.role.test-root-menu"
        const val CHILD_MENU_CODE = "identity.role.test-root-menu.child"
        const val PERMISSION_CODE = "identity:role:test-create"
    }
}
