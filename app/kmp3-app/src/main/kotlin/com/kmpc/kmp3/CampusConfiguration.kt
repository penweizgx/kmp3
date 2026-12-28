package com.kmpc.kmp3

import com.kmpc.contracts.port.ClazzQueryPort
import com.kmpc.contracts.port.StaffDirectoryPort
import com.kmpc.contracts.response.ApiResponse
import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.security.AccessLogAttributes
import com.kmpc.contracts.security.AccountPrincipal
import com.kmpc.contracts.security.CampusContext
import com.kmpc.identityaccess.infrastructure.catalog.TenantAdminRoleProvisioner
import com.kmpc.orgstructure.application.clazz.AcademicTermQueryPort
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarLifecycle
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarOrganization
import com.kmpc.orgstructure.domain.orgnode.CampusListReader
import com.kmpc.platform.persistence.tenant.TenantContext
import com.kmpc.staffing.application.query.EmployeeQueryService
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.context.annotation.Configuration
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.servlet.AsyncHandlerInterceptor
import org.springframework.web.servlet.HandlerMapping
import org.springframework.web.servlet.config.annotation.InterceptorRegistry
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer

private fun denied(): Nothing = throw BizException(ErrorCode.ACCESS_DENIED)

@Service
@Transactional("tenantTransactionManager", readOnly = true)
class CampusAccess(
    private val staff: StaffDirectoryPort,
    private val organization: CampusCalendarOrganization,
    private val campuses: CampusListReader,
    @Qualifier("tenantJdbcTemplate") private val jdbc: JdbcTemplate,
    private val employees: EmployeeQueryService,
    private val clazzes: ClazzQueryPort,
    private val terms: AcademicTermQueryPort,
) {
    private fun allowed(): (Long) -> Boolean {
        val principal = SecurityContextHolder.getContext().authentication?.principal as? AccountPrincipal ?: denied()
        val tenant = TenantContext.current() ?: denied()
        if (principal.tenantId != tenant) denied()
        if (principal.platformAdmin) return { true }
        val employee = staff.recheckEmployee(principal.accountId, tenant, principal.employeeId ?: denied()) ?: denied()
        if (TenantAdminRoleProvisioner.TENANT_ADMIN_CODE in employee.roleCodes) return { true }
        val ids = jdbc.queryForList(
            "select campus_id from t_employee_campus_grant where tenant_id = ? and employee_id = ?",
            Long::class.javaObjectType, tenant, employee.employeeId,
        ).toSet() + employee.unitId
        return ids::contains
    }

    fun list(): List<Choice> {
        val allowed = allowed()
        val active = organization.campuses().filter { it.lifecycle == CampusCalendarLifecycle.ACTIVE }.map { it.campusId }.toSet()
        return campuses.list(null, null).filter { it.campusId in active && allowed(it.campusId) }
            .map { Choice(it.campusId.toString(), it.name, it.stage?.name) }
    }

    data class Choice(val campusId: String, val name: String, val stage: String?)

    fun verify(id: Long, path: Map<*, *>, request: HttpServletRequest) {
        if (!allowed()(id) || organization.campus(id)?.lifecycle != CampusCalendarLifecycle.ACTIVE) denied()
        fun matches(value: Any?) { if (value != null && value.toString() != id.toString()) denied() }
        matches(path["campusId"])
        request.getParameterValues("campusId")?.forEach(::matches)
        path["clazzId"]?.let { if (clazzes.campusOf(it.toString().toLongOrNull() ?: denied()) != id) denied() }
        path["employeeId"]?.let { matches(employees.get(it.toString().toLongOrNull() ?: denied()).unitId) }
        path["termId"]?.let {
            val term = terms.findTerm(it.toString().toLongOrNull() ?: denied()) ?: denied()
            if (request.method == "POST" && term.campusId == null) denied()
            matches(term.campusId)
        }
    }
}

@RestController
class CampusChoices(private val access: CampusAccess) {
    @GetMapping("/api/identity/campuses")
    fun list() = ApiResponse.ok(access.list())
}

@Configuration
class CampusConfiguration(private val access: CampusAccess) : WebMvcConfigurer {
    override fun addInterceptors(registry: InterceptorRegistry) {
        registry.addInterceptor(object : AsyncHandlerInterceptor {
            override fun preHandle(request: HttpServletRequest, response: HttpServletResponse, handler: Any): Boolean {
                val header = request.getHeader("X-Campus-Id") ?: return true
                val id = header.toLongOrNull()?.takeIf { it > 0 && it.toString() == header }
                    ?: throw BizException(ErrorCode.PARAM_INVALID)
                val path = request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE) as? Map<*, *>
                access.verify(id, path.orEmpty(), request)
                request.setAttribute(AccessLogAttributes.CAMPUS_ID, id)
                CampusContext.bind(id)
                return true
            }

            override fun afterCompletion(request: HttpServletRequest, response: HttpServletResponse, handler: Any, ex: Exception?) =
                CampusContext.clear()

            override fun afterConcurrentHandlingStarted(request: HttpServletRequest, response: HttpServletResponse, handler: Any) =
                CampusContext.clear()
        }).addPathPatterns("/api/**")
    }
}
