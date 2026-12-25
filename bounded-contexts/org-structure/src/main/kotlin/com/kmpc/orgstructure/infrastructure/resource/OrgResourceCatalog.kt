package com.kmpc.orgstructure.infrastructure.resource

import com.kmpc.contracts.port.ResourceCatalogPort
import com.kmpc.contracts.vo.PermissionTier
import com.kmpc.contracts.vo.ResourceNode
import com.kmpc.contracts.vo.ResourceType

/**
 * org-structure 声明的 UI 资源树与权限码目录（`org.*` 16 个租户码 + `platform.calendar.*` 3 个平台码）。
 * 一个行为一个权限码，[PENDING_WIRING] 已清空；国家日历发布入口默认门控。
 * 完整权限矩阵与裁决记录见 `docs/backend/design-notes/org-structure.md#orgresourcecatalogkt`。
 */
class OrgResourceCatalog : ResourceCatalogPort {

    override fun allResources(): List<ResourceNode> = ALL

    companion object {

        private const val ROOT = "org"
        private const val NODE = "org.node"
        private const val CLAZZ = "org.clazz"
        private const val CALENDAR = "org.calendar"
        private const val TERM = "org.term"

        /** 根目录。 */
        val ORG_ROOT = ResourceNode(
            code = ROOT,
            type = ResourceType.DIRECTORY,
            name = "组织机构",
            icon = "building",
            sort = 30,
            tier = PermissionTier.TENANT,
        )

        private fun menu(
            code: String,
            name: String,
            icon: String,
            route: String,
            component: String,
            permission: String,
            sort: Int,
        ) = ResourceNode(
            code = code,
            type = ResourceType.MENU,
            parentCode = ROOT,
            name = name,
            icon = icon,
            route = route,
            component = component,
            sort = sort,
            permissionCode = permission,
        )

        private fun button(parent: String, code: String, name: String, permission: String, sort: Int) =
            ResourceNode(
                code = "$parent.$code",
                type = ResourceType.BUTTON,
                parentCode = parent,
                name = name,
                sort = sort,
                permissionCode = permission,
            )

        // ── 校区与部门 ──────────────────────────────────────────────────────

        val NODE_MENU = menu(
            code = NODE,
            name = "校区与部门",
            icon = "sitemap",
            route = "/org/nodes",
            component = "org/NodeTree",
            permission = "org:node:read",
            sort = 10,
        )

        val NODE_CREATE_CAMPUS = button(NODE, "create-campus", "新建校区", "org:node:create-campus", 10)
        val NODE_CREATE_DEPARTMENT = button(NODE, "create-department", "新建部门", "org:node:create-department", 20)
        val NODE_UPDATE = button(NODE, "update", "修改名称与地址", "org:node:update", 30)
        val NODE_CONFIG_READ = button(NODE, "config-read", "查看校区配置", "org:node:config-read", 40)
        val NODE_CONFIG_UPDATE = button(NODE, "config-update", "修改校区配置", "org:node:config-update", 50)

        val CAMPUS_LIFECYCLE = button(NODE, "campus-lifecycle", "校区启停", "org:campus:lifecycle", 60)

        // ── 班级 ────────────────────────────────────────────────────────────

        val CLAZZ_MENU = menu(
            code = CLAZZ,
            name = "班级管理",
            icon = "chalkboard",
            route = "/org/clazzes",
            component = "org/ClazzList",
            permission = "org:clazz:read",
            sort = 20,
        )

        val CLAZZ_OPEN = button(CLAZZ, "open", "开班", "org:clazz:open", 10)
        val CLAZZ_UPDATE = button(CLAZZ, "update", "改班", "org:clazz:update", 20)
        val CLAZZ_CLOSE = button(CLAZZ, "close", "关班", "org:clazz:close", 30)

        // ── 学期（班级的时间容器）────────────────────────────────────────────

        val TERM_MENU = menu(
            code = TERM,
            name = "学期设置",
            icon = "calendar",
            route = "/org/terms",
            component = "org/TermList",
            permission = "org:term:read",
            sort = 25,
        )

        val TERM_MANAGE = button(TERM, "manage", "定义与修订学期", "org:term:manage", 10)

        // ── 工作日历 ────────────────────────────────────────────────────────

        val CALENDAR_MENU = menu(
            code = CALENDAR,
            name = "工作日历",
            icon = "calendar",
            route = "/org/calendar",
            component = "calendar/index",
            permission = "org:calendar:read",
            sort = 30,
        )

        val CALENDAR_IMPORT = button(CALENDAR, "import", "导入全局节假日", "org:calendar:import", 10)
        val CALENDAR_OVERRIDE = button(CALENDAR, "override", "校区覆盖", "org:calendar:override", 20)
        val CALENDAR_RESTORE = button(CALENDAR, "restore", "撤销覆盖", "org:calendar:restore", 30)

        val CALENDAR_LOGS = button(CALENDAR, "logs", "查询校区日历日志", "org:calendar:logs", 40)
        val CALENDAR_TENANT_SCOPE = button(CALENDAR, "tenant-scope", "租户内全部校区日历", "org:calendar:tenant-scope", 50)

        val NATIONAL_CALENDAR_MENU = ResourceNode(
            code = "platform.calendar",
            type = ResourceType.MENU,
            parentCode = "platform",
            name = "国家日历",
            icon = "calendar",
            route = "/platform/calendar",
            component = "platform/calendar/index",
            sort = 20,
            permissionCode = "platform:calendar:read",
            tier = PermissionTier.PLATFORM,
        )

        val NATIONAL_CALENDAR_IMPORT = ResourceNode(
            code = "platform.calendar.import",
            type = ResourceType.BUTTON,
            parentCode = "platform.calendar",
            name = "导入国家日历草稿",
            sort = 10,
            permissionCode = "platform:calendar:import",
            tier = PermissionTier.PLATFORM,
        )

        val NATIONAL_CALENDAR_PUBLISH = ResourceNode(
            code = "platform.calendar.publish",
            type = ResourceType.BUTTON,
            parentCode = "platform.calendar",
            name = "预览并发布国家年度日历",
            sort = 20,
            permissionCode = "platform:calendar:publish",
            tier = PermissionTier.PLATFORM,
        )

        /** 本上下文声明的全量节点。 */
        val ALL: List<ResourceNode> = listOf(
            ORG_ROOT,
            NODE_MENU,
            NODE_CREATE_CAMPUS,
            NODE_CREATE_DEPARTMENT,
            NODE_UPDATE,
            NODE_CONFIG_READ,
            NODE_CONFIG_UPDATE,
            CAMPUS_LIFECYCLE,
            CLAZZ_MENU,
            CLAZZ_OPEN,
            CLAZZ_UPDATE,
            CLAZZ_CLOSE,
            TERM_MENU,
            TERM_MANAGE,
            CALENDAR_MENU,
            CALENDAR_IMPORT,
            CALENDAR_OVERRIDE,
            CALENDAR_RESTORE,
            CALENDAR_LOGS,
            CALENDAR_TENANT_SCOPE,
            NATIONAL_CALENDAR_MENU,
            NATIONAL_CALENDAR_IMPORT,
            NATIONAL_CALENDAR_PUBLISH,
        )

        /**
         * **已声明、但后端还没有消费点**的权限码（2026-09-23 引入，2026-10-04 清空）。
         *
         * 本上下文**为空**：16 个码全部有 `@PreAuthorize` 消费点——6 个 `@RestController` 类的
         * **29 个端点**在 Phase 4.1-A / S4 一次性接线（当时 28 个；2026-10-04 S-a 新增的
         * T17 `GET /api/org/nodes` **复用** `org:node:read`，因此没有新增码、这份清单仍然为空）
         * （`CalendarController` 的两个"没有专属码"的读端点复用 `org:calendar:read`，见类 KDoc）。
         *
         * 这份清单存在是为了让守卫（`ResourceWiringRulesTest`）的例外在代码里可读——
         * **空集本身就是"这里没有欠账"的断言**：给本上下文新加一个码却忘了接线的，
         * 守卫的"每个声明的码都必须有消费点"方向会直接报红。
         */
        val PENDING_WIRING: Set<String> = emptySet()

        val SCOPE_QUALIFICATIONS = setOf("org:calendar:tenant-scope")
    }
}
