package com.kmpc.staffing.infrastructure.event

import com.kmpc.contracts.event.OnboardingStep
import com.kmpc.contracts.event.TenantRegisteredEvt
import com.kmpc.contracts.port.OnboardingStepReportingPort
import com.kmpc.platform.outbox.IdempotentConsumerFactory
import com.kmpc.platform.outbox.TransactionBoundary
import com.kmpc.platform.persistence.tenant.TenantContext
import com.kmpc.staffing.application.onboarding.AdminEmployeeProvisioner
import com.kmpc.staffing.domain.employee.EmployeeNumbering
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.context.event.EventListener

/**
 * `TenantRegisteredEvt` 订阅方：幂等预置租户管理员员工并关联创建者账号，同事务回报 `ADMIN_STAFF` 与 `IDENTITY_LINK`。
 * 缺总部时抛异常交发件箱重试；先 `runWith` 后 `inTransaction`，`consumerName` 须稳定。详见 `docs/backend/design-notes/staffing.md`。
 */
class StaffingTenantEventListener(
    private val provisioner: AdminEmployeeProvisioner,
    private val stepReporting: OnboardingStepReportingPort,
    private val idempotentConsumers: IdempotentConsumerFactory,
    private val transactions: TransactionBoundary,
    private val isolatedDatabase: Boolean = false,
) {

    private val logger: Logger = LoggerFactory.getLogger(StaffingTenantEventListener::class.java)

    @EventListener
    fun on(event: TenantRegisteredEvt) {
        if (isolatedDatabase) {
            initializeAcrossDatabases(event)
            return
        }
        TenantContext.runWith(event.tenantId) {
            val consumer = idempotentConsumers.wrap(CONSUMER_NAME) { decoded ->
                val registered = decoded as TenantRegisteredEvt
                val outcome = provisioner.provisionAdminEmployee(
                    tenantId = registered.tenantId,
                    creatorAccountId = registered.creatorAccountId,
                    registeredAt = registered.registeredAt,
                )
                // 记一行 INFO 而不是只在异常时说话：入驻是**跨上下文的编排**，
                // "这一步到底做了没有、做的结果是什么"必须能从日志里读出来
                // （失败时发件箱会重试，日志是唯一能看出"重试到第几次、每次为什么"的地方）。
                logger.info(
                    "staffing 入驻订阅完成：租户={} 管理员员工={} 关联={} 本次新建={}",
                    registered.tenantId, outcome.employeeId, outcome.linkId, outcome.created,
                )
                // 成功回报在**同一事务**里：员工、关联、内置角色与"步骤已完成"必须同生共死
                val detail = "管理员员工 ${outcome.employeeId}，关联 ${outcome.linkId}（本次新建=${outcome.created}）"
                stepReporting.reportSuccess(registered.tenantId, OnboardingStep.ADMIN_STAFF, detail)
                stepReporting.reportSuccess(registered.tenantId, OnboardingStep.IDENTITY_LINK, detail)
                outcome
            }
            try {
                transactions.inTransaction { consumer.consume(event) }
            } catch (failure: Throwable) {
                // 失败回报必须独立事务（否则会被订阅方自己的回滚一起带走 ⇒ 失败永远不可见）
                val reason = "${failure.javaClass.simpleName}: ${failure.message.orEmpty()}"
                stepReporting.reportFailure(event.tenantId, OnboardingStep.ADMIN_STAFF, reason)
                stepReporting.reportFailure(event.tenantId, OnboardingStep.IDENTITY_LINK, reason)
                throw failure
            }
        }
    }

    private fun initializeAcrossDatabases(event: TenantRegisteredEvt) {
        val tenantId = event.tenantId
        val employeeId = EmployeeNumbering.employeeId(tenantId, 1)
        try {
            TenantContext.runWith(tenantId) {
                val inputs = provisioner.prepareAdmin(tenantId, event.creatorAccountId)
                idempotentConsumers.wrapTenant(CONSUMER_NAME) {
                    check(provisioner.createAdmin(tenantId, event.registeredAt, inputs) == employeeId) {
                        "租户 $tenantId 的管理员应取得首个员工编号"
                    }
                }.consume(event)

                idempotentConsumers.wrapPlatform("staffing:admin-link") {
                    val outcome = provisioner.establishAdminLink(tenantId, event.creatorAccountId, employeeId, platform = true)
                    val detail = "管理员员工 ${outcome.employeeId}，关联 ${outcome.linkId}"
                    stepReporting.reportSuccess(tenantId, OnboardingStep.ADMIN_STAFF, detail)
                    stepReporting.reportSuccess(tenantId, OnboardingStep.IDENTITY_LINK, detail)
                }.consume(event)
            }
        } catch (failure: Exception) {
            val reason = "${failure.javaClass.simpleName}: ${failure.message.orEmpty()}"
            try {
                stepReporting.reportFailure(tenantId, OnboardingStep.ADMIN_STAFF, reason)
                stepReporting.reportFailure(tenantId, OnboardingStep.IDENTITY_LINK, reason)
            } catch (reportFailure: Exception) {
                failure.addSuppressed(reportFailure)
            }
            throw failure
        }
    }

    companion object {
        /** 去重键（`(eventId, consumer)` 的一半）：`<上下文>:<用途>`。 */
        const val CONSUMER_NAME: String = "staffing:admin-employee"
    }
}
