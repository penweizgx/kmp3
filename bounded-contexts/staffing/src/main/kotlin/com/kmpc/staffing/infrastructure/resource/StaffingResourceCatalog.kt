package com.kmpc.staffing.infrastructure.resource

import com.kmpc.contracts.port.ResourceCatalogPort
import com.kmpc.contracts.vo.PermissionTier
import com.kmpc.contracts.vo.ResourceNode
import com.kmpc.contracts.vo.ResourceType

/**
 * staffing UI 资源树（`staff.*`）：按“一个行为一个权限码”声明 15 个节点（含 `staff:teaching:read`）。
 * 由 identity 登记器收集写入 `p_resource`，并受 `ResourceWiringRulesTest` 双向校验。
 * 完整节点与端点对应表见 `docs/backend/design-notes/staffing.md`。
 */
class StaffingResourceCatalog : ResourceCatalogPort {

    override fun allResources(): List<ResourceNode> = ALL

    companion object {

        private const val ROOT = "staff"
        private const val EMPLOYEE = "staff.employee"

        /** 根目录。 */
        val STAFF_ROOT = ResourceNode(
            code = ROOT,
            type = ResourceType.DIRECTORY,
            name = "员工",
            icon = "users",
            sort = 20,
            tier = PermissionTier.TENANT,
        )

        /** 员工列表页（菜单本身要 `list` 权限：看得到名单才能进入这个页面）。 */
        val EMPLOYEE_LIST = ResourceNode(
            code = EMPLOYEE,
            type = ResourceType.MENU,
            parentCode = ROOT,
            name = "员工管理",
            icon = "user-list",
            route = "/staffing/employees",
            component = "staffing/EmployeeList",
            sort = 10,
            permissionCode = "staff:employee:list",
        )

        /** 页面上每个需要授权的动作一个按钮。 */
        private fun button(code: String, name: String, permission: String, sort: Int) = ResourceNode(
            code = "$EMPLOYEE.$code",
            type = ResourceType.BUTTON,
            parentCode = EMPLOYEE,
            name = name,
            sort = sort,
            permissionCode = permission,
        )

        val EMPLOYEE_DETAIL = button("detail", "查看详情", "staff:employee:detail", 10)
        val EMPLOYEE_CREATE = button("create", "新建员工", "staff:employee:create", 20)
        val EMPLOYEE_UPDATE = button("update", "编辑档案", "staff:employee:update", 30)
        val EMPLOYEE_TRANSFER = button("transfer", "调岗", "staff:employee:transfer", 40)
        val EMPLOYEE_ASSIGN_ORG = button("assign-org", "设置下属部门/班级", "staff:employee:assign-org", 50)
        val EMPLOYEE_GRANT_ROLE = button("grant-role", "授予角色", "staff:employee:grant-role", 60)
        val EMPLOYEE_REVOKE_ROLE = button("revoke-role", "撤销角色", "staff:employee:revoke-role", 70)
        val EMPLOYEE_ASSIGN_TEACHING = button("assign-teaching", "分配任教", "staff:employee:assign-teaching", 80)
        val EMPLOYEE_RELEASE_TEACHING = button("release-teaching", "解除任教", "staff:employee:release-teaching", 90)
        val EMPLOYEE_RESIGN = button("resign", "离职", "staff:employee:resign", 100)
        val EMPLOYEE_DELETE = button("delete", "彻底删除", "staff:employee:delete", 110)
        val EMPLOYEE_LINK_ACCOUNT = button("link-account", "关联账号", "staff:employee:link-account", 120)
        val EMPLOYEE_UNLINK_ACCOUNT = button("unlink-account", "解除关联", "staff:employee:unlink-account", 130)

        /**
         * **班级任教名单**（`UC-Q5` / F4-A，2026-10-05 新增）。
         *
         * ## 为什么是"挂在员工菜单下的按钮"，而不是一个独立的菜单节点
         *
         * 资源树的层次约束（`ResourceCatalog` 的校验，`ResourceCatalog.kt:113-135`）是硬的：
         * `MENU` **必须同时有 `route` 与 `component`**（菜单的定义就是"打开一个页面"）、
         * `BUTTON` 必须挂在 `MENU` 下且必须有权限码、`DIRECTORY` 不得有权限码。
         * 而本码守的端点（`GET /api/staffing/clazzes/{clazzId}/teachings`）**不是本上下文的一个页面**：
         * 它服务的是 **org 的班级详情页**（T8）里的一个区块。若硬造一个 `MENU` 节点，就得编一个
         * **前端并不存在**的路由/组件——那会让租户侧边栏多出一个点进去 404 的菜单项
         * （比"配置界面里的归属略不精确"严重得多）。⇒ 选 `BUTTON`：
         * 它只在**角色配置界面**作为一条可勾选的权限出现，不进侧边栏。
         *
         * ⚠️ **代价（如实登记）**：它在角色配置树里挂在「员工管理」节点下，
         * 而它控制的实际是班级详情页的区块。这处不精确是**资源树模型**的限制
         * （只有 MENU 能承载页面级节点、BUTTON 必须挂在 MENU 下），不是本端点的口径问题。
         *
         * ## 为什么权限码新增而不是复用 `staff:employee:list`
         *
         * 后者放行的是**整个租户的员工名单**（含脱敏手机号/身份证/角色），
         * 用它守"只看本班老师"会让租户配不出更窄的角色
         * （同一个方向见下方 [TEACHER_ROLE_CODES] 的 ⚠️）。维护者 2026-10-05 裁定新增。
         */
        val EMPLOYEE_TEACHING_ROSTER =
            button("teaching-roster", "查看班级任教名单", "staff:teaching:read", 140)

        /** 本上下文声明的全量节点。 */
        val ALL: List<ResourceNode> = listOf(
            STAFF_ROOT,
            EMPLOYEE_LIST,
            EMPLOYEE_DETAIL,
            EMPLOYEE_CREATE,
            EMPLOYEE_UPDATE,
            EMPLOYEE_TRANSFER,
            EMPLOYEE_ASSIGN_ORG,
            EMPLOYEE_GRANT_ROLE,
            EMPLOYEE_REVOKE_ROLE,
            EMPLOYEE_ASSIGN_TEACHING,
            EMPLOYEE_RELEASE_TEACHING,
            EMPLOYEE_RESIGN,
            EMPLOYEE_DELETE,
            EMPLOYEE_LINK_ACCOUNT,
            EMPLOYEE_UNLINK_ACCOUNT,
            EMPLOYEE_TEACHING_ROSTER,
        )

        /**
         * 教师角色绑定的权限码（**最小集**）。
         *
         * 三类教师角色（班主任/普通老师/生活老师）的能力来自**任教派生**，
         * 不是来自这个角色的资源码——但 `Role.define` 要求清单非空，
         * 因此给它们"看员工名单"这一条只读权限（点名、任教名单都要先看得到人）。
         *
         * ⚠️ **待重定**：老师真正需要的是"看得到自己班的学生"（enrollment 的
         * `enroll:student:read`），而 `staff:employee:list` 会让他们看到全校员工。
         * enrollment 落地时改掉，方向是"最小集 + 数据收敛"。
         */
        val TEACHER_ROLE_CODES: Set<String> = setOf(EMPLOYEE_LIST.permissionCode!!)

        /**
         * **已声明、但后端还没有消费点**的权限码（2026-09-23）。
         *
         * 本上下文**为空**：15 个码全部有 `@PreAuthorize` 消费点
         * （前 14 个是 2026-09-23 的接线改造；第 15 个 `staff:teaching:read` 是 2026-10-05
         * 随 F4-A 班级任教名单读侧同批接线）。这份清单存在是为了让守卫的
         * 例外在代码里可读——空集本身就是"这里没有欠账"的断言。
         */
        val PENDING_WIRING: Set<String> = emptySet()
    }
}
