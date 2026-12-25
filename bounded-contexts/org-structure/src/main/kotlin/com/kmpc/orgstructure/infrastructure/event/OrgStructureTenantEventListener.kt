package com.kmpc.orgstructure.infrastructure.event

import com.kmpc.contracts.event.OnboardingStep
import com.kmpc.contracts.event.TenantRegisteredEvt
import com.kmpc.contracts.port.OnboardingStepReportingPort
import com.kmpc.orgstructure.application.onboarding.HeadquartersProvisioner
import com.kmpc.platform.outbox.IdempotentConsumerFactory
import com.kmpc.platform.outbox.TransactionBoundary
import com.kmpc.platform.persistence.tenant.TenantContext
import org.springframework.context.event.EventListener

/**
 * `TenantRegisteredEvt` 订阅方：在 `TenantContext.runWith(event.tenantId)` 内幂等创建总部并回报 `DEFAULT_DIVISION`。
 * 去重行、总部写入与成功回报同事务，失败回报走独立事务；`consumerName` 固定为 `org-structure:headquarters`。
 * 详见 `docs/backend/design-notes/org-structure.md#orgstructuretenanteventlistenerkt`。
 */
class OrgStructureTenantEventListener(
    private val provisioner: HeadquartersProvisioner,
    private val stepReporting: OnboardingStepReportingPort,
    private val idempotentConsumers: IdempotentConsumerFactory,
    private val transactions: TransactionBoundary,
    private val databaseIsolation: Boolean = false,
    private val prepareCalendar: () -> Unit = {},
) {

    /**
     * 处理租户注册事件。
     *
     * 用 `@EventListener`（同步、进程内）而不是消息中间件：单体部署下 AD-1 的立场就是
     * Spring Events 转发 + 预留 Kafka 升级；投递的可靠性由发件箱（写侧）与去重表（读侧）保证，
     * 不依赖事件总线的持久化能力。
     *
     * **租户上下文必须包住整个事务，而不是只包住"业务写那几行"**：Hibernate 的
     * `flush` 发生在事务**提交时**（`TransactionTemplate` 的回调返回之后），
     * 若 `runWith` 在回调内部就退出，`org_node` 的 INSERT 会被推迟到上下文已经清空的时刻执行，
     * 于是 Druid 拦截器抛 `TenantContextMissingException`——而报错位置在"提交事务"，
     * 看起来与租户上下文完全无关（Phase 0.7.3 实际踩到过）。因此这里的顺序是
     * **先 runWith，再 inTransaction**。
     */
    @EventListener
    fun on(event: TenantRegisteredEvt) {
        if (databaseIsolation) {
            handleDatabaseIsolation(event)
            return
        }
        TenantContext.runWith(event.tenantId) {
            val consumer = idempotentConsumers.wrap(CONSUMER_NAME) { decoded ->
                val registered = decoded as TenantRegisteredEvt
                val outcome = provisioner.provisionHeadquarters(
                    tenantId = registered.tenantId,
                    tenantName = registered.name,
                    registeredAt = registered.registeredAt,
                )
                // 成功回报在**同一事务**里（见类 KDoc 第 1 点）
                stepReporting.reportSuccess(
                    tenantId = registered.tenantId,
                    step = OnboardingStep.DEFAULT_DIVISION,
                    message = "总部 ${outcome.nodeId}（本次新建=${outcome.created}）",
                )
            }
            try {
                transactions.inTransaction { consumer.consume(event) }
            } catch (failure: Throwable) {
                // 失败回报必须独立事务（见类 KDoc 第 2 点），且必须**先回报再抛出**：
                // 抛出让发件箱安排重试，回报让运维看得见原因。
                stepReporting.reportFailure(
                    tenantId = event.tenantId,
                    step = OnboardingStep.DEFAULT_DIVISION,
                    reason = "${failure.javaClass.simpleName}: ${failure.message.orEmpty()}",
                )
                throw failure
            }
        }
    }

    private fun handleDatabaseIsolation(event: TenantRegisteredEvt) {
        try {
            TenantContext.runWith(event.tenantId) {
                prepareCalendar()
                idempotentConsumers.wrapTenant(CONSUMER_NAME) {
                    provisioner.provisionHeadquarters(event.tenantId, event.name, event.registeredAt)
                }.consume(event)
            }
            stepReporting.reportSuccess(event.tenantId, OnboardingStep.DEFAULT_DIVISION, "总部已就绪")
        } catch (failure: Throwable) {
            stepReporting.reportFailure(
                event.tenantId, OnboardingStep.DEFAULT_DIVISION, failure.message.orEmpty(),
            )
            throw failure
        }
    }

    companion object {
        /**
         * 去重键（`(eventId, consumer)` 的一半）。
         *
         * 命名规则：`<上下文>:<用途>`。**改名即等于放弃历史去重记录**，因此它是一次性的。
         */
        const val CONSUMER_NAME: String = "org-structure:headquarters"
    }
}
