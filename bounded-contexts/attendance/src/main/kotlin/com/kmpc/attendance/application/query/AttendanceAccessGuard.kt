package com.kmpc.attendance.application.query

import com.kmpc.contracts.security.CampusContext
import com.kmpc.contracts.port.*
import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.security.AccountPrincipal
import java.time.LocalDate
import java.time.YearMonth
import org.springframework.transaction.annotation.Transactional

object AttendancePermissions {
    const val SCOPE_READ = "attendance:scope:read"
    const val CAMPUS_MANAGE = "attendance:campus:manage"
    const val CLAZZ_MAINTAIN = "attendance:clazz:maintain"
    const val LEAVE_READ = "attendance:leave:read"
    const val LEAVE_DECIDE = "attendance:leave:decide"
    const val LEAVE_MANAGE = "attendance:leave:manage"
    const val MONTH_READ = "attendance:month:read"
    const val MONTH_ARCHIVE = "attendance:month:archive"
    const val MONTH_REQUEST_UNLOCK = "attendance:month:request-unlock"
    const val MONTH_DECIDE_UNLOCK = "attendance:month:decide-unlock"
    const val REPORT_READ = "attendance:report:read"
    const val REPORT_GENERATE = "attendance:report:generate"
}

fun interface AttendanceTenantIdProvider { fun currentTenantId(): Long }

enum class AttendanceAccessScopeType { CAMPUS, CLAZZ }
data class AttendanceClazzOption(val clazzId: Long, val displayName: String, val closed: Boolean)
data class AttendanceAccessScope(
    val campusId: Long,
    val today: LocalDate,
    val scope: AttendanceAccessScopeType,
    val clazzes: List<AttendanceClazzOption>,
)

/** 每次调用均从当前员工及任教事实核验范围，不把旧请求或回执当授权凭据。 */
@Transactional("tenantTransactionManager", readOnly = true)
open class AttendanceAccessGuard(
    private val tenantIds: AttendanceTenantIdProvider,
    private val staff: StaffDirectoryPort,
    private val rolePermissions: AttendanceRolePermissionsPort,
    private val teachings: AttendanceStaffingQueryPort,
    private val campusClazzes: AttendanceClazzQueryPort,
    private val clazzes: ClazzQueryPort,
    private val enrollment: AttendanceEnrollmentQueryPort,
    private val transfers: AttendanceTransferQueryPort,
    private val businessDate: AttendanceBusinessDate,
) {
    open fun accessScope(principal: AccountPrincipal, campusId: Long? = null): AttendanceAccessScope {
        val target = CampusContext.filter(campusId) ?: run {
            val tenant = tenantIds.currentTenantId()
            if (principal.tenantId != tenant || AttendancePermissions.SCOPE_READ !in principal.authorities) denied()
            (currentEmployee(principal, tenant) ?: denied()).unitId
        }
        return requireScope(principal, target, AttendancePermissions.SCOPE_READ)
    }

    open fun requireClass(
        principal: AccountPrincipal, campusId: Long, clazzId: Long, operationPermission: String,
    ): AttendanceAccessScope = requireScope(principal, campusId, operationPermission).also { scope ->
        if (scope.clazzes.none { it.clazzId == clazzId }) denied()
    }

    open fun requireOperation(principal: AccountPrincipal, campusId: Long, permission: String): AttendanceAccessScope =
        requireScope(principal, campusId, permission)

    /** 在已授权范围上计算动作能力：单个动作缺权只体现为不在集合里，不抛异常（避免共享读事务被标记回滚）。 */
    open fun operationCapabilities(
        principal: AccountPrincipal, campusId: Long, basePermission: String, candidates: Collection<String>,
    ): Set<String> = resolveScope(principal, campusId, basePermission).permissions.let { granted ->
        candidates.filterTo(linkedSetOf()) { it in granted }
    }

    /** 对象准入不依赖目标月份恰好有日格；原班历史资格仍按请求月份核对。 */
    open fun requireStudentObject(
        principal: AccountPrincipal, campusId: Long, studentId: Long, permission: String, month: YearMonth,
    ): AttendanceAccessScope {
        val scope = requireScope(principal, campusId, permission)
        if (!enrollment.studentExists(studentId)) {
            if (scope.scope == AttendanceAccessScopeType.CAMPUS) throw BizException(ErrorCode.ATTENDANCE_OBJECT_NOT_FOUND)
            denied()
        }
        val current = enrollment.primaryMembershipsForStudent(studentId, scope.today, scope.today)
            .filter { it.campusId == campusId }
        if (scope.scope == AttendanceAccessScopeType.CAMPUS) {
            if (current.isNotEmpty() || enrollment.primaryMembershipsForStudent(studentId, LocalDate.of(1970, 1, 1), LocalDate.of(9999, 1, 1))
                    .any { it.campusId == campusId }) return scope
        } else {
            val clazzIds = scope.clazzes.map { it.clazzId }.toSet()
            if (current.any { it.clazzId in clazzIds } || authorizedMemberships(principal, campusId, studentId, month, permission).isNotEmpty()) return scope
        }
        denied()
    }

    /** 个人月视图只返回获授权的主班日期段，原班矩阵不调用此扩展入口。 */
    open fun authorizedMemberships(
        principal: AccountPrincipal, campusId: Long, studentId: Long, month: YearMonth, operationPermission: String,
    ): List<AttendancePrimaryMembership> {
        val scope = requireScope(principal, campusId, operationPermission)
        val history = enrollment.primaryMembershipsForStudent(studentId, month.atDay(1), month.atEndOfMonth())
            .filter { it.campusId == campusId }
        if (scope.scope == AttendanceAccessScopeType.CAMPUS) return history
        val allowedClazzes = scope.clazzes.map { it.clazzId }.toSet()
        val allowedMembershipIds = history.filter { it.clazzId in allowedClazzes }.map { it.membershipId }.toMutableSet()
        val current = enrollment.primaryMembershipsForStudent(studentId, scope.today, scope.today)
            .filter { it.campusId == campusId && it.clazzId in allowedClazzes }
        check(current.size <= 1) { "学生当前主班归属不唯一" }
        val target = current.singleOrNull()
        if (target != null) {
            val links = transfers.transfersForStudent(studentId, month.atDay(1), month.atEndOfMonth())
            check(links.map { it.toMembershipId }.distinct().size == links.size) { "转班来源重复" }
            val byTarget = links.associateBy { it.toMembershipId }
            val byMembership = history.associateBy { it.membershipId }
            val visited = mutableSetOf<Long>()
            var cursor = target.membershipId
            while (true) {
                check(visited.add(cursor)) { "转班来源循环" }
                val link = byTarget[cursor] ?: break
                check(link.studentId == studentId && link.campusId == campusId && YearMonth.from(link.effectiveFrom) == month)
                val destination = checkNotNull(byMembership[link.toMembershipId]) { "转班目标不在当月主班历史" }
                check(destination.clazzId == link.toClazzId && destination.membershipFrom == link.effectiveFrom)
                check(link.fromMembershipId != link.toMembershipId && link.fromClazzId != link.toClazzId)
                if (link.effectiveFrom == month.atDay(1)) break
                val source = checkNotNull(byMembership[link.fromMembershipId]) { "转班来源不在当月主班历史" }
                check(source.clazzId == link.fromClazzId && destination.clazzId == link.toClazzId)
                check(source.membershipTo == link.effectiveFrom.minusDays(1) && destination.membershipFrom == link.effectiveFrom)
                allowedMembershipIds += source.membershipId
                allowedMembershipIds += destination.membershipId
                cursor = source.membershipId
            }
        }
        return history.filter { it.membershipId in allowedMembershipIds }
    }

    open fun requireStudentDay(
        principal: AccountPrincipal, campusId: Long, studentId: Long, actualClazzId: Long,
        date: LocalDate, operationPermission: String,
    ) {
        val allowed = authorizedMemberships(principal, campusId, studentId, YearMonth.from(date), operationPermission)
        if (allowed.none { it.clazzId == actualClazzId && date in it.effectiveFrom..it.effectiveTo }) denied()
    }

    private fun requireScope(principal: AccountPrincipal, campusId: Long, operationPermission: String): AttendanceAccessScope =
        resolveScope(principal, campusId, operationPermission).scope

    private fun currentEmployee(principal: AccountPrincipal, tenantId: Long) =
        if (principal.templatePermissions == null) {
            staff.employeeOf(principal.accountId, tenantId)
        } else {
            staff.recheckEmployee(principal.accountId, tenantId, principal.employeeId ?: denied())
        }

    private fun resolveScope(principal: AccountPrincipal, campusId: Long, operationPermission: String): ResolvedScope {
        if (campusId <= 0) throw BizException(ErrorCode.PARAM_INVALID)
        val tenantId = tenantIds.currentTenantId()
        if (principal.tenantId != tenantId || operationPermission !in principal.authorities) denied()
        val employee = currentEmployee(principal, tenantId) ?: denied()
        CampusContext.checkTarget(campusId)
        if (principal.employeeId != employee.employeeId || (CampusContext.currentId() ?: employee.unitId) != campusId) denied()
        val currentPermissions = principal.templatePermissions?.let {
            rolePermissions.permissionsOf(employee.roleCodes, it)
        } ?: rolePermissions.permissionsOf(employee.roleCodes)
        val permissions = currentPermissions intersect principal.authorities
        if (operationPermission !in permissions) denied()
        val campusScope = AttendancePermissions.CAMPUS_MANAGE in permissions
        if (!campusScope && AttendancePermissions.CLAZZ_MAINTAIN !in permissions) denied()
        if (!campusClazzes.campusExists(campusId)) denied()
        val today = businessDate.today(campusId)
        val options = if (campusScope) campusClazzes.clazzesInCampus(campusId) else {
            val ids = teachings.openTeachings(employee.employeeId).filter { it.fromDate <= today }.map { it.clazzId }.distinct()
            if (ids.isEmpty()) denied()
            clazzes.clazzBriefs(ids).also { result ->
                check(result.map { it.clazzId }.toSet() == ids.toSet()) { "任教班级读取不完整" }
            }.filter { it.campusId == campusId }
        }
        check(options.all { it.campusId == campusId }) { "授权班级不属于目标校区" }
        if (!campusScope && options.isEmpty()) denied()
        return ResolvedScope(
            AttendanceAccessScope(
                campusId, today, if (campusScope) AttendanceAccessScopeType.CAMPUS else AttendanceAccessScopeType.CLAZZ,
                options.distinctBy { it.clazzId }.sortedBy { it.clazzId }.map { AttendanceClazzOption(it.clazzId, it.displayName, it.isClosed) },
            ),
            permissions,
        )
    }

    private data class ResolvedScope(val scope: AttendanceAccessScope, val permissions: Set<String>)

    private fun denied(): Nothing = throw BizException(ErrorCode.ACCESS_DENIED)
}
