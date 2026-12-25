package com.kmpc.attendance.infrastructure.resource

import com.kmpc.attendance.application.query.AttendancePermissions
import com.kmpc.contracts.port.ResourceCatalogPort
import com.kmpc.contracts.vo.ResourceNode
import com.kmpc.contracts.vo.ResourceType

/** 范围资格供现有角色界面显式授予，页面未接通前菜单保持隐藏。 */
class AttendanceResourceCatalog : ResourceCatalogPort {
    override fun allResources(): List<ResourceNode> = ALL

    companion object {
        val ALL = listOf(
            ResourceNode(code = "attendance", type = ResourceType.DIRECTORY, name = "学生考勤", sort = 30),
            ResourceNode(
                code = "attendance.scope", type = ResourceType.MENU, parentCode = "attendance", name = "考勤上下文",
                route = "/attendance/daily", component = "attendance/Daily", visible = false,
                permissionCode = AttendancePermissions.SCOPE_READ,
            ),
            ResourceNode(
                code = "attendance.scope.campus", type = ResourceType.BUTTON, parentCode = "attendance.scope",
                name = "校区考勤管理范围", permissionCode = AttendancePermissions.CAMPUS_MANAGE,
            ),
            ResourceNode(
                code = "attendance.scope.clazz", type = ResourceType.BUTTON, parentCode = "attendance.scope",
                name = "班级考勤维护范围", permissionCode = AttendancePermissions.CLAZZ_MAINTAIN,
            ),
            action("daily", "日考勤查询", "attendance:day:read"),
            action("student", "学生月考勤查询", "attendance:student:read"),
            action("audit", "考勤操作日志查询", "attendance:audit:read"),
            action("change", "单学生考勤维护", "attendance:day:manage"),
            action("batch", "批量考勤维护", "attendance:day:batch-manage"),
            action("leave-read", "请假查询", "attendance:leave:read"),
            action("leave-decide", "请假审批", "attendance:leave:decide"),
            action("leave-manage", "请假登记与维护", "attendance:leave:manage"),
        )

        private fun action(code: String, name: String, permission: String) = ResourceNode(
            code = "attendance.scope.$code", type = ResourceType.BUTTON, parentCode = "attendance.scope",
            name = name, permissionCode = permission,
        )

        /** 范围资格由对象 guard 消费，始终还需独立的端点动作码。 */
        val SCOPE_QUALIFICATIONS = setOf(AttendancePermissions.CAMPUS_MANAGE, AttendancePermissions.CLAZZ_MAINTAIN)
    }
}
