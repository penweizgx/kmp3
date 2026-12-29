package com.kmpc.kmp3

import com.kmpc.contracts.port.AttendanceStaffingQueryPort
import com.kmpc.contracts.port.ClazzQueryPort
import com.kmpc.contracts.port.StaffDirectoryPort
import com.kmpc.contracts.response.ApiResponse
import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.security.AccountPrincipal
import com.kmpc.contracts.security.CampusContext
import com.kmpc.enrollment.application.query.ClazzRosterQueryService
import com.kmpc.enrollment.application.query.GuardianContactItem
import com.kmpc.enrollment.application.query.GuardianQueryService
import com.kmpc.enrollment.domain.port.BusinessClock
import com.kmpc.identityaccess.infrastructure.catalog.TenantAdminRoleProvisioner
import com.kmpc.platform.persistence.tenant.TenantContext
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

data class RosterStudentGuardiansResponse(
    val clazzId: Long,
    val studentId: Long,
    val items: List<GuardianContactItem>,
)

/**
 * M7：班级花名册内学生家长联系方式（员工端，复用 `enroll:roster:read` 并按班级与在班归属做对象授权）。
 */
@RestController
@RequestMapping("/api/enrollment/clazzes")
open class MobileStaffRosterController(
    private val staffDirectory: StaffDirectoryPort,
    private val staffing: AttendanceStaffingQueryPort,
    private val clazzes: ClazzQueryPort,
    private val rosterQueries: ClazzRosterQueryService,
    private val guardianQueries: GuardianQueryService,
    private val businessClock: BusinessClock,
    @Qualifier("tenantJdbcTemplate") private val tenantJdbc: JdbcTemplate,
) {

    @GetMapping("/{clazzId}/students/{studentId}/guardians")
    @PreAuthorize("hasAuthority('enroll:roster:read')")
    open fun studentGuardians(
        @AuthenticationPrincipal principal: AccountPrincipal,
        @PathVariable clazzId: Long,
        @PathVariable studentId: Long,
    ): ApiResponse<RosterStudentGuardiansResponse> {
        val tenantId = TenantContext.current() ?: throw BizException(ErrorCode.TENANT_CONTEXT_MISSING)
        if (principal.tenantId != tenantId) throw BizException(ErrorCode.ACCESS_DENIED)

        val clazz = clazzes.clazzBriefs(listOf(clazzId)).firstOrNull()
            ?: throw BizException(ErrorCode.ACCESS_DENIED)
        CampusContext.currentId()?.let { if (clazz.campusId != it) throw BizException(ErrorCode.ACCESS_DENIED) }

        val today = businessClock.today()
        if (!principal.platformAdmin) {
            val employeeId = principal.employeeId ?: throw BizException(ErrorCode.ACCESS_DENIED)
            val employee = staffDirectory.recheckEmployee(principal.accountId, tenantId, employeeId)
                ?: throw BizException(ErrorCode.ACCESS_DENIED)
            val campusWide = TenantAdminRoleProvisioner.TENANT_ADMIN_CODE in employee.roleCodes ||
                "enroll:student:read" in principal.authorities ||
                "attendance:campus:manage" in principal.authorities
            if (campusWide) {
                val allowedCampuses = tenantJdbc.queryForList(
                    "SELECT campus_id FROM t_employee_campus_grant WHERE tenant_id = ? AND employee_id = ?",
                    Long::class.javaObjectType,
                    tenantId,
                    employee.employeeId,
                ).toSet() + employee.unitId
                if (clazz.campusId !in allowedCampuses && TenantAdminRoleProvisioner.TENANT_ADMIN_CODE !in employee.roleCodes) {
                    throw BizException(ErrorCode.ACCESS_DENIED)
                }
            } else {
                val teachesClazz = staffing.openTeachings(employee.employeeId)
                    .any { it.clazzId == clazzId && !it.fromDate.isAfter(today) }
                if (!teachesClazz) throw BizException(ErrorCode.ACCESS_DENIED)
            }
        }

        val roster = rosterQueries.roster(clazzId = clazzId, termId = null, asOfDate = today)
        if (roster.items.none { it.studentId == studentId }) {
            throw BizException(ErrorCode.ACCESS_DENIED)
        }

        val guardians = guardianQueries.listByStudent(studentId)
        return ApiResponse.ok(
            RosterStudentGuardiansResponse(
                clazzId = clazzId,
                studentId = studentId,
                items = guardians.items,
            ),
        )
    }
}
