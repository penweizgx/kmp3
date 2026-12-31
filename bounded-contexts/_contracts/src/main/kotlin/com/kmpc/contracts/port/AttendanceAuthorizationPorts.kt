package com.kmpc.contracts.port

import com.kmpc.contracts.vo.ClazzBrief
import java.time.LocalDate

/** staffing 供应开放任教事实，考勤按校区今日判断是否已生效。 */
fun interface AttendanceStaffingQueryPort {
    fun openTeachings(employeeId: Long): List<AttendanceTeaching>
}

data class AttendanceTeaching(val clazzId: Long, val fromDate: LocalDate)

/** identity 按当前员工真实角色解析权限，排除平台身份自动附带的全量权限。 */
fun interface AttendanceRolePermissionsPort {
    fun permissionsOf(roleCodes: Set<String>): Set<String>

    fun permissionsOf(roleCodes: Set<String>, templatePermissions: Map<String, Set<String>>): Set<String> =
        permissionsOf(roleCodes)
}

/** org 供应真实选项，考勤先鉴权再调用，不借用通用班级 HTTP 权限。 */
interface AttendanceClazzQueryPort {
    fun campusExists(campusId: Long): Boolean
    fun clazzesInCampus(campusId: Long): List<ClazzBrief>
    fun campusName(campusId: Long): String? = null
    fun termNames(termIds: Collection<Long>): Map<Long, String> = emptyMap()
    fun campusIdsInTenant(): List<Long> = emptyList()
}

/** enrollment 供应永久调班来源，未留真实来源的旧数据不推断关系。 */
fun interface AttendanceTransferQueryPort {
    fun transfersForStudent(studentId: Long, from: LocalDate, to: LocalDate): List<AttendanceTransfer>
}

data class AttendanceTransfer(
    val studentId: Long,
    val campusId: Long,
    val fromMembershipId: Long,
    val toMembershipId: Long,
    val fromClazzId: Long,
    val toClazzId: Long,
    val effectiveFrom: LocalDate,
)
