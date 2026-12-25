package com.kmpc.identityaccess.infrastructure.catalog

import com.kmpc.contracts.vo.PermissionTier
import com.kmpc.contracts.vo.ResourceNode
import com.kmpc.contracts.vo.ResourceType
import com.kmpc.identityaccess.domain.role.ResourceCatalog
import com.kmpc.identityaccess.domain.role.ResourceTree
import com.kmpc.identityaccess.testsupport.IdentityAccessTestBase
import com.kmpc.platform.testing.MySqlTestSupport
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 资源树登记的集成测试（真实 MySQL）。
 *
 * `p_resource` 是**平台表**（不加租户后缀）：资源树是代码定义的事实，所有租户共用一份。
 *
 * 用例覆盖三条契约：① 全量写入；② 结构字段覆盖、展示字段不覆盖；
 * ③ 从声明里消失的节点标 `retired_at` 而**不删行**。
 *
 * ## 断言一律**限定在本用例声明的节点上**
 *
 * 本模块的类路径上没有 org / staffing 的声明，而 `p_resource` 是**共享平台表**——
 * 一个跑过的实例（或别的模块的测试）会在表里留下它们的行。用 `countRows("p_resource")`
 * 这种全表断言，会让本用例在"库里有别人的行"时无端变红，而那条断言想验证的
 * 其实只是"我这一支写进去了"。因此下面所有计数都按 [catalogNodes] 的 code 收窄。
 */
class PermissionResourceRegistrarIT : IdentityAccessTestBase() {

    /** 用例用的资源目录：identity 自己那一支 + 一个**平台层**节点（校验 tier 落库）。 */
    private val catalogNodes: List<ResourceNode> = ResourceCatalog.ALL + PLATFORM_NODE

    private fun registrar(nodes: List<ResourceNode> = catalogNodes) =
        PermissionResourceRegistrar(dataSource, ResourceTree(nodes))

    /** 本用例声明的节点在表里的行数。 */
    private fun ownRows(extraCondition: String? = null): Long {
        val codes = catalogNodes.joinToString(", ") { "'${it.code}'" }
        val condition = "code IN ($codes)" + (extraCondition?.let { " AND $it" } ?: "")
        return countRows("p_resource", condition)
    }

    @Test
    fun `启动登记把代码里的资源树写进 p_resource`() {
        val report = registrar().register()

        assertFalse(report.skipped)
        assertEquals(catalogNodes.size, report.upserted)
        assertEquals(catalogNodes.size.toLong(), ownRows(), "声明的节点必须全部写入")

        // 结构字段落库：类型、父子、路由、权限码、层级（一行一个 `|` 分隔串）
        val menu = ResourceCatalog.IDENTITY_ACCOUNT
        assertEquals(
            "MENU|${menu.parentCode}|${menu.route}|${menu.component}|${menu.permissionCode}|TENANT",
            MySqlTestSupport.queryStrings(
                dataSource,
                "SELECT CONCAT_WS('|', type, parent_code, route, component, permission_code, tier) " +
                    "FROM p_resource WHERE code = '${menu.code}'",
            ).single(),
        )

        // 平台层节点的 tier 独立落库（剪枝时靠它分流）
        assertEquals(
            "PLATFORM",
            MySqlTestSupport.queryStrings(
                dataSource,
                "SELECT tier FROM p_resource WHERE code = '${PLATFORM_NODE.code}'",
            ).single(),
        )
    }

    @Test
    fun `重复登记是幂等的，且结构字段被覆盖、展示字段不被覆盖`() {
        registrar().register()
        assertEquals(catalogNodes.size.toLong(), ownRows())

        val target = ResourceCatalog.IDENTITY_ACCOUNT
        // 模拟运营改了展示字段 + 有人改坏了结构字段
        MySqlTestSupport.execute(
            dataSource,
            "UPDATE p_resource SET name = '运营改过的名字', icon = '运营改过的图标', " +
                "route = '/被改坏的路由' WHERE code = ?",
            target.code,
        )

        val report = registrar().register()
        assertFalse(report.skipped)
        assertEquals(catalogNodes.size.toLong(), ownRows(), "重复登记不得产生重复行")

        // 结构字段归代码：被改坏的 route 必须回到代码里的值
        assertEquals(
            target.route,
            MySqlTestSupport.queryStrings(dataSource, "SELECT route FROM p_resource WHERE code = '${target.code}'").single(),
        )
        // 展示字段归运营：重启**不得**把改动冲掉
        assertEquals(
            "运营改过的名字",
            MySqlTestSupport.queryStrings(dataSource, "SELECT name FROM p_resource WHERE code = '${target.code}'").single(),
            "name 是运营可改的展示字段，登记器只在 insert 时写初值",
        )
        assertEquals(
            "运营改过的图标",
            MySqlTestSupport.queryStrings(dataSource, "SELECT icon FROM p_resource WHERE code = '${target.code}'").single(),
        )
    }

    /**
     * 从代码声明里消失的节点：标 `retired_at`，**不删行**。
     *
     * 删行会让"历史角色的 `t_role_resource` 为什么指向一个不认识的码"无从查起；
     * 标退役则两者都能满足：后台界面按 `retired_at IS NULL` 过滤（看不见），
     * 运维 `SELECT` 仍能读到历史。
     */
    @Test
    fun `从声明中移除的节点被标记退役而不是删除`() {
        registrar().register()

        // 摘掉**整棵子树**（菜单连同它的按钮）：只摘菜单会留下"父节点不存在"的悬空按钮，
        // 而登记器在写库前就会因资源树校验失败而整体跳过（那是刻意的——声明有缺陷时
        // 无论表在不在都该立刻报出来）。
        val dropped = ResourceCatalog.IDENTITY_ROLE
        val droppedCodes = setOf(dropped.code, ResourceCatalog.IDENTITY_ROLE_MANAGE.code)
        val smaller = catalogNodes.filterNot { it.code in droppedCodes }
        val report = registrar(smaller).register()

        assertFalse(report.skipped)
        assertEquals(catalogNodes.size.toLong(), ownRows(), "退役的行仍在表里（不删行）")
        assertTrue(
            report.retired >= 2,
            "菜单与它的按钮都要退役（实际 ${report.retired}）；用 >= 是因为共享表里可能还有别人的行同时被标退役",
        )
        assertTrue(
            MySqlTestSupport.queryStrings(
                dataSource,
                "SELECT IFNULL(DATE_FORMAT(retired_at, '%Y-%m-%d'), 'ACTIVE') " +
                    "FROM p_resource WHERE code = '${dropped.code}'",
            ).single() != "ACTIVE",
            "退役行的 retired_at 必须非空",
        )
    }

    /** 消失的节点又被加回来（改名回滚、分支合并）时，必须重新可见。 */
    @Test
    fun `重新声明一个已退役的节点会把它恢复为生效`() {
        registrar().register()
        val dropped = ResourceCatalog.IDENTITY_ROLE
        val droppedCodes = setOf(dropped.code, ResourceCatalog.IDENTITY_ROLE_MANAGE.code)
        registrar(catalogNodes.filterNot { it.code in droppedCodes }).register()

        registrar().register()

        // 用 IFNULL 包一层：`retired_at` 归 NULL 时 `queryStrings` 会因为读到 null 而抛 NPE，
        // 那样这条用例的失败信息会是"getString must not be null"——一句看不出问题在哪的话。
        assertEquals(
            "ACTIVE",
            MySqlTestSupport.queryStrings(
                dataSource,
                "SELECT IFNULL(DATE_FORMAT(retired_at, '%Y-%m-%d'), 'ACTIVE') " +
                    "FROM p_resource WHERE code = '${dropped.code}'",
            ).single(),
            "重新声明的节点 retired_at 必须回到 NULL，否则菜单树里会永久少一支",
        )
    }

    /**
     * 库里多出来的行（不在声明里）会被标记退役。
     *
     * 这是 `retired_at` 机制的直接用途：旧模型的权限码行（`identity:account:read` 这类）
     * 在新模型下不再是节点，但它们仍被历史角色的 `t_role_resource` 引用着——
     * 删行会让"这个角色为什么挂着一个不认识的码"无从查起，标退役则两者都能满足。
     */
    @Test
    fun `声明之外的旧行会被标记退役`() {
        MySqlTestSupport.execute(
            dataSource,
            "INSERT INTO p_resource (code, type, parent_code, name, visible, sort, tier, registered_at) " +
                "VALUES ('legacy:code:left', 'BUTTON', NULL, '历史遗留', b'1', 0, 'TENANT', NOW(6))",
        )

        val report = registrar().register()

        assertTrue(report.retired >= 1, "不在声明里的行应被标退役（实际 ${report.retired}）")
        assertEquals(
            1L,
            countRows("p_resource", "code = 'legacy:code:left' AND retired_at IS NOT NULL"),
            "旧模型的权限码行（含冒号）不再是节点，但必须留下且标退役",
        )
    }

    private companion object {

        /**
         * 一个**平台层**节点。
         *
         * 生产里它属 Phase 4.4 的运营账号体系（`tenant:onboarding:manage` 等），
         * 今天还不存在——这里造一个是为了验证 tier 真的落库、且剪枝能按它分流，
         * 而不是等做运营体系时才发现"tier 列写不进去"。
         */
        val PLATFORM_NODE = ResourceNode(
            code = "tenant.onboarding",
            type = ResourceType.MENU,
            name = "租户入驻",
            route = "/platform/onboarding",
            component = "platform/Onboarding",
            permissionCode = "tenant:onboarding:manage",
            tier = PermissionTier.PLATFORM,
        )
    }
}
