package com.kmpc.accesslog.infrastructure.resource

import com.kmpc.accesslog.domain.AccessLogPermissions
import com.kmpc.contracts.port.ResourceCatalogPort
import com.kmpc.contracts.vo.PermissionTier
import com.kmpc.contracts.vo.ResourceNode
import com.kmpc.contracts.vo.ResourceType

/**
 * 访问日志权限资源目录（平台层 + 租户层两支）。
 *
 * - 平台层挂在 `platform` 目录下，供运营平台全量查看；
 * - 租户层提供入口菜单 `access-log.records` 与两项范围资格（总部全租户 / 校区本校区），
 *   与考勤/组织模块保持一致的显式范围授权模型。
 */
class AccessLogResourceCatalog : ResourceCatalogPort {
    override fun allResources(): List<ResourceNode> = ALL

    companion object {
        val PLATFORM_ACCESS_LOGS = ResourceNode(
            code = "platform.access-logs",
            type = ResourceType.MENU,
            parentCode = "platform",
            name = "访问日志分析",
            icon = "activity",
            route = "/platform/access-logs",
            component = "platform/AccessLogList",
            visible = false,
            sort = 40,
            permissionCode = AccessLogPermissions.PLATFORM_READ,
            tier = PermissionTier.PLATFORM,
        )

        val PLATFORM_ACCESS_LOGS_ISSUE_CREATE = ResourceNode(
            code = "platform.access-logs.issue-create",
            type = ResourceType.BUTTON,
            parentCode = "platform.access-logs",
            name = "提交 GitHub Issue",
            sort = 10,
            permissionCode = AccessLogPermissions.PLATFORM_ISSUE_CREATE,
            tier = PermissionTier.PLATFORM,
        )

        val ACCESS_LOG_ROOT = ResourceNode(
            code = "access-log",
            type = ResourceType.DIRECTORY,
            name = "访问日志",
            icon = "file-text",
            sort = 80,
            tier = PermissionTier.TENANT,
        )

        val ACCESS_LOG_RECORDS = ResourceNode(
            code = "access-log.records",
            type = ResourceType.MENU,
            parentCode = "access-log",
            name = "访问日志查询",
            icon = "list",
            route = "/access-log/records",
            component = "access-log/RecordList",
            visible = false,
            sort = 10,
            permissionCode = AccessLogPermissions.TENANT_RECORD_READ,
            tier = PermissionTier.TENANT,
        )

        val ACCESS_LOG_SCOPE_TENANT = ResourceNode(
            code = "access-log.records.scope-tenant",
            type = ResourceType.BUTTON,
            parentCode = "access-log.records",
            name = "总部全租户日志范围",
            sort = 10,
            permissionCode = AccessLogPermissions.SCOPE_TENANT,
            tier = PermissionTier.TENANT,
        )

        val ACCESS_LOG_SCOPE_CAMPUS = ResourceNode(
            code = "access-log.records.scope-campus",
            type = ResourceType.BUTTON,
            parentCode = "access-log.records",
            name = "本校区日志范围",
            sort = 20,
            permissionCode = AccessLogPermissions.SCOPE_CAMPUS,
            tier = PermissionTier.TENANT,
        )

        val ALL: List<ResourceNode> = listOf(
            PLATFORM_ACCESS_LOGS,
            PLATFORM_ACCESS_LOGS_ISSUE_CREATE,
            ACCESS_LOG_ROOT,
            ACCESS_LOG_RECORDS,
            ACCESS_LOG_SCOPE_TENANT,
            ACCESS_LOG_SCOPE_CAMPUS,
        )

        /** 范围资格由 `AccessLogQueryService` 消费，入口端点另由 `TENANT_RECORD_READ` 守卫。 */
        val SCOPE_QUALIFICATIONS: Set<String> = setOf(
            AccessLogPermissions.SCOPE_TENANT,
            AccessLogPermissions.SCOPE_CAMPUS,
        )
    }
}
