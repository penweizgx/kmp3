package com.kmpc.identityaccess.testsupport

import com.kmpc.contracts.port.ResourceCatalogPort
import com.kmpc.contracts.vo.PermissionTier
import com.kmpc.contracts.vo.ResourceNode
import com.kmpc.contracts.vo.ResourceType

/**
 * staffing 资源声明的测试替身（仅声明教师模板与启动校验引用的两个节点，字段逐字对齐 `StaffingResourceCatalog`）。
 * 跨上下文全量一致性由 `ResourceWiringRulesTest` 守护；详见 `docs/backend/design-notes/identity-access.md`。
 */
class StaffingResourceStandIn : ResourceCatalogPort {

    override fun allResources(): List<ResourceNode> = ALL

    companion object {

        /** 员工根目录（`StaffingResourceCatalog.STAFF_ROOT` 的等价声明）。 */
        val STAFF_ROOT = ResourceNode(
            code = "staff",
            type = ResourceType.DIRECTORY,
            name = "员工",
            icon = "users",
            sort = 20,
            tier = PermissionTier.TENANT,
        )

        /** 员工列表页（`StaffingResourceCatalog.EMPLOYEE_LIST` 的等价声明）。 */
        val EMPLOYEE_LIST = ResourceNode(
            code = "staff.employee",
            type = ResourceType.MENU,
            parentCode = "staff",
            name = "员工管理",
            icon = "user-list",
            route = "/staffing/employees",
            component = "staffing/EmployeeList",
            sort = 10,
            permissionCode = "staff:employee:list",
        )

        /** 学生考勤目录（逐字取自 `AttendanceResourceCatalog`，供教师模板模块级测试使用）。 */
        val ATTENDANCE_ROOT = ResourceNode(
            code = "attendance",
            type = ResourceType.DIRECTORY,
            name = "学生考勤",
            sort = 30,
        )

        val ATTENDANCE_SCOPE = ResourceNode(
            code = "attendance.scope",
            type = ResourceType.MENU,
            parentCode = "attendance",
            name = "考勤上下文",
            route = "/attendance/daily",
            component = "attendance/Daily",
            visible = false,
            permissionCode = "attendance:scope:read",
        )

        val ATTENDANCE_DAILY = ResourceNode(
            code = "attendance.scope.daily",
            type = ResourceType.BUTTON,
            parentCode = "attendance.scope",
            name = "日考勤查询",
            permissionCode = "attendance:day:read",
        )

        /** 本替身声明的全部节点。 */
        val ALL: List<ResourceNode> = listOf(
            STAFF_ROOT,
            EMPLOYEE_LIST,
            ATTENDANCE_ROOT,
            ATTENDANCE_SCOPE,
            ATTENDANCE_DAILY,
        )
    }
}
