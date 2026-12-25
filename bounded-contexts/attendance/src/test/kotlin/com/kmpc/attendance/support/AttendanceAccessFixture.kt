package com.kmpc.attendance.support

import com.kmpc.attendance.application.query.*
import com.kmpc.contracts.port.*
import com.kmpc.contracts.security.AccountPrincipal
import com.kmpc.contracts.vo.*
import java.lang.reflect.Proxy
import java.time.LocalDate

class AttendanceAccessFixture {
    val tenant = 9000901L
    val campus = 201L
    val student = 301L
    val today = LocalDate.of(2026, 11, 25)
    val action = "attendance:day:manage"
    var employee: EmployeeRef? = EmployeeRef(101, "老师", campus, setOf("attendance-user"))
    var permissions = setOf(AttendancePermissions.SCOPE_READ, AttendancePermissions.CLAZZ_MAINTAIN, action)
    var teachingRows = listOf(AttendanceTeaching(403, today.minusDays(1)))
    var memberships = listOf(member(501, 401, 1, 9), member(502, 402, 10, 19), member(503, 403, 20, null))
    var links = listOf(
        AttendanceTransfer(student, campus, 501, 502, 401, 402, today.withDayOfMonth(10)),
        AttendanceTransfer(student, campus, 502, 503, 402, 403, today.withDayOfMonth(20)),
    )
    var allClasses = (401L..403L).map { clazz(it) }
    var failure: RuntimeException? = null
    var campusAvailable = true

    val principal get() = AccountPrincipal(11, tenant, 101, "老师", permissions, "token")
    private val clazzes = Proxy.newProxyInstance(
        ClazzQueryPort::class.java.classLoader, arrayOf(ClazzQueryPort::class.java),
    ) { _, method, arguments ->
        if (method.name == "clazzBriefs") {
            val ids = arguments[0] as Collection<*>
            allClasses.filter { it.clazzId in ids }
        } else error("未预期的班级查询：${method.name}")
    } as ClazzQueryPort

    val guard = AttendanceAccessGuard(
        AttendanceTenantIdProvider { tenant },
        object : StaffDirectoryPort {
            override fun employeeOf(accountId: Long, tenantId: Long) = employee
            override fun findWorkspaces(accountId: Long) = emptyList<WorkspaceBrief>()
            override fun hasActiveGrants(roleCodes: Collection<String>) = false
            override fun countActiveGrants(roleCode: String) = 0L
        },
        AttendanceRolePermissionsPort { permissions },
        AttendanceStaffingQueryPort { teachingRows },
        object : AttendanceClazzQueryPort {
            override fun campusExists(campusId: Long) = campusAvailable
            override fun clazzesInCampus(campusId: Long): List<ClazzBrief> {
                failure?.let { throw it }
                return allClasses
            }
        },
        clazzes,
        object : AttendanceEnrollmentQueryPort {
            override fun primaryMembershipsForClazz(clazzId: Long, from: LocalDate, to: LocalDate) = window(from, to).filter { it.clazzId == clazzId }
            override fun primaryMembershipsForStudent(studentId: Long, from: LocalDate, to: LocalDate) = window(from, to).filter { it.studentId == studentId }
            override fun studentExists(studentId: Long) = memberships.any { it.studentId == studentId }
        },
        AttendanceTransferQueryPort { _, from, to -> links.filter { it.effectiveFrom in from..to } },
        AttendanceBusinessDate { today },
    )

    fun member(id: Long, clazz: Long, from: Int, to: Int?): AttendancePrimaryMembership = AttendancePrimaryMembership(
        id, student, "小明", clazz, campus, today.withDayOfMonth(from), to?.let(today::withDayOfMonth),
        today.withDayOfMonth(from), to?.let(today::withDayOfMonth) ?: today.withDayOfMonth(30),
    )

    fun clazz(id: Long) = ClazzBrief(
        id, campus, name = "班$id", displayName = "班$id", clazzType = ClazzType.NON_PROMOTION,
        status = ClazzStatus.ACTIVE, startTermId = 1, effectiveFromDate = today.withDayOfMonth(1),
    )

    private fun window(from: LocalDate, to: LocalDate) = memberships.filter {
        it.membershipFrom <= to && (it.membershipTo == null || it.membershipTo!! >= from)
    }.map { it.copy(effectiveFrom = maxOf(it.membershipFrom, from), effectiveTo = minOf(it.membershipTo ?: to, to)) }
}
