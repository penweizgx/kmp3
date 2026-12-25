package com.kmpc.staffing.infrastructure.event

import com.kmpc.platform.domain.DomainEvent
import com.kmpc.platform.outbox.IdempotentConsumerFactory
import com.kmpc.platform.persistence.tenant.TenantContext
import com.kmpc.staffing.application.command.EmployeeAccountLinkHandler
import com.kmpc.staffing.domain.employee.EmployeeDeletedEvt
import com.kmpc.staffing.domain.employee.EmployeeNumbering
import com.kmpc.staffing.domain.employee.EmployeeResignedEvt
import com.kmpc.staffing.domain.link.EmployeeAccountLinkedEvt
import com.kmpc.staffing.domain.port.EmployeeRepository
import org.springframework.context.event.EventListener

class EmployeeLinkRevocationListener(
    private val employees: EmployeeRepository,
    private val links: EmployeeAccountLinkHandler,
    private val consumers: IdempotentConsumerFactory,
) {

    @EventListener
    fun on(event: EmployeeResignedEvt) =
        revoke(event, TenantContext.require(), employeeId(event), "员工注销，关联自动作废")

    @EventListener
    fun on(event: EmployeeDeletedEvt) =
        revoke(event, TenantContext.require(), employeeId(event), "员工被彻底删除，关联自动作废")

    @EventListener
    fun on(event: EmployeeAccountLinkedEvt) {
        // 事故窗口是读取在职员工后、平台关联提交前。关联事件重读员工可收敛这个并发次序。
        val active = TenantContext.runWith(event.tenantId) {
            employees.findById(event.employeeId)?.resigned == false
        }
        if (!active) revoke(event, event.tenantId, event.employeeId, "员工已注销或删除，关联自动作废")
    }

    private fun employeeId(event: DomainEvent): Long = checkNotNull(event.aggregateId?.toLongOrNull()) {
        "员工生命周期事件缺少合法的员工编号"
    }

    private fun revoke(event: DomainEvent, tenantId: Long, employeeId: Long, reason: String) {
        check(EmployeeNumbering.isEmployeeIdOf(tenantId, employeeId)) { "员工事件与发件箱租户不一致" }
        consumers.wrapPlatform("staffing:release-account-link") {
            links.revokeInactiveEmployeeLink(tenantId, employeeId, reason)
        }.consume(event)
    }
}
