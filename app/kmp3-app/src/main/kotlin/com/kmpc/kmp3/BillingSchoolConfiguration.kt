package com.kmpc.kmp3

import com.kmpc.contracts.security.CampusContext
import com.kmpc.billing.infrastructure.resource.BillingResourceCatalog
import com.kmpc.contracts.port.AttendanceClazzQueryPort
import com.kmpc.contracts.port.AttendanceRolePermissionsPort
import com.kmpc.contracts.port.BillingCampus
import com.kmpc.contracts.port.BillingClazz
import com.kmpc.contracts.port.BillingEnrollmentQueryPort
import com.kmpc.contracts.port.BillingHeadTeacherQueryPort
import com.kmpc.contracts.port.BillingSchoolPort
import com.kmpc.contracts.port.BillingStudent
import com.kmpc.contracts.port.BillingTerm
import com.kmpc.contracts.port.BillingTermQueryPort
import com.kmpc.contracts.port.CalendarQueryPort
import com.kmpc.contracts.port.CampusTimeZoneQueryPort
import com.kmpc.contracts.port.ClazzQueryPort
import com.kmpc.contracts.port.StaffDirectoryPort
import com.kmpc.contracts.port.StructureQueryPort
import com.kmpc.contracts.security.AccountPrincipal
import com.kmpc.contracts.vo.ClazzTermRef
import com.kmpc.platform.persistence.tenant.TenantContext
import java.time.Clock
import java.time.LocalDate
import java.time.YearMonth
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.transaction.annotation.Transactional

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "kmpc.persistence.database-isolation", name = ["enabled"], havingValue = "true")
class BillingSchoolConfiguration {
    @Bean
    fun billingResourceCatalog() = BillingResourceCatalog()

    @Bean
    fun billingSchoolPort(
        campusClazzes: AttendanceClazzQueryPort,
        clazzes: ClazzQueryPort,
        org: StructureQueryPort,
        zones: CampusTimeZoneQueryPort,
        calendar: CalendarQueryPort,
        enrollment: BillingEnrollmentQueryPort,
        staff: StaffDirectoryPort,
        roles: AttendanceRolePermissionsPort,
        teachers: BillingHeadTeacherQueryPort,
        campusTerms: BillingTermQueryPort,
    ): BillingSchoolPort =
        SchoolBillingAdapter(campusClazzes, clazzes, org, zones, calendar, enrollment, staff, roles, teachers, campusTerms)
}

@Transactional("tenantTransactionManager", readOnly = true)
open class SchoolBillingAdapter(
    private val campusClazzes: AttendanceClazzQueryPort,
    private val clazzQuery: ClazzQueryPort,
    private val org: StructureQueryPort,
    private val zones: CampusTimeZoneQueryPort,
    private val calendar: CalendarQueryPort,
    private val enrollment: BillingEnrollmentQueryPort,
    private val staff: StaffDirectoryPort,
    private val roles: AttendanceRolePermissionsPort,
    private val teachers: BillingHeadTeacherQueryPort,
    private val campusTerms: BillingTermQueryPort,
    private val clock: Clock = Clock.systemUTC(),
) : BillingSchoolPort {
    override fun campuses(principal: AccountPrincipal, permission: String): List<BillingCampus> {
        val scope = resolve(principal, permission) ?: return emptyList()
        if (!scope.campusWide && scope.classIds.isEmpty()) return emptyList()
        val name = org.nodeName(scope.campusId) ?: return emptyList()
        return listOf(BillingCampus(scope.campusId, name, zones.zoneIdOf(scope.campusId)))
    }

    override fun permits(principal: AccountPrincipal, permission: String, campusId: Long, clazzId: Long?): Boolean {
        val scope = resolve(principal, permission) ?: return false
        if (scope.campusId != campusId) return false
        if (clazzId == null) return scope.campusWide
        return if (scope.campusWide) clazzQuery.campusOf(clazzId) == campusId else clazzId in scope.classIds
    }

    override fun students(campusId: Long, clazzId: Long?, keyword: String?, departed: Boolean?): List<BillingStudent> =
        schoolStudents(campusId, null, keyword, departed).filter { clazzId == null || it.clazzId == clazzId }

    override fun student(campusId: Long, studentId: Long): BillingStudent? =
        schoolStudents(campusId, studentId, null, null).singleOrNull()

    override fun clazzes(campusId: Long): List<BillingClazz> =
        campusClazzes.clazzesInCampus(campusId).map { BillingClazz(it.clazzId, it.displayName) }

    override fun terms(campusId: Long): List<BillingTerm> = campusTerms.availableTerms(campusId)

    override fun workingDays(campusId: Long, month: YearMonth): List<LocalDate> = calendar.workingDays(campusId, month)

    override fun term(campusId: Long, clazzId: Long, termId: Long?, asOfDate: LocalDate): ClazzTermRef? =
        if (clazzQuery.campusOf(clazzId) == campusId) clazzQuery.resolveClazzTerm(clazzId, termId, asOfDate) else null

    private fun schoolStudents(campusId: Long, studentId: Long?, keyword: String?, departed: Boolean?): List<BillingStudent> =
        enrollment.students(campusClazzes.clazzesInCampus(campusId), today(campusId), studentId, keyword, departed)

    private fun resolve(principal: AccountPrincipal, permission: String): Scope? {
        val tenantId = TenantContext.current() ?: return null
        if (principal.tenantId != tenantId || permission !in principal.authorities || !permission.startsWith("billing:")) return null
        val employeeId = principal.employeeId ?: return null
        val employee = staff.recheckEmployee(principal.accountId, tenantId, employeeId) ?: return null
        val granted = principal.templatePermissions?.let { roles.permissionsOf(employee.roleCodes, it) }
            ?: roles.permissionsOf(employee.roleCodes)
        val campus = CampusContext.currentId() ?: employee.unitId
        if (permission !in granted || !campusClazzes.campusExists(campus)) return null
        if (permission != STATUS_READ || CAMPUS_READ in granted && CAMPUS_READ in principal.authorities) {
            return Scope(campus, true, emptySet())
        }
        val teaching = teachers.clazzIds(employeeId, today(campus))
        val classIds = clazzQuery.clazzBriefs(teaching)
            .filter { it.campusId == campus && !it.isClosed }
            .mapTo(mutableSetOf()) { it.clazzId }
        return Scope(campus, false, classIds)
    }

    private fun today(campusId: Long): LocalDate = LocalDate.now(clock.withZone(zones.zoneIdOf(campusId)))

    private data class Scope(val campusId: Long, val campusWide: Boolean, val classIds: Set<Long>)

    private companion object {
        const val CAMPUS_READ = "billing:campus:read"
        const val STATUS_READ = "billing:status:read"
    }
}
