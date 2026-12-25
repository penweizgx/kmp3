package com.kmpc.staffing.infrastructure.event

import com.kmpc.contracts.event.ClazzClosedEvt
import com.kmpc.platform.outbox.IdempotentConsumerFactory
import com.kmpc.platform.persistence.tenant.TenantContext
import com.kmpc.staffing.application.command.ClazzClosedTeachingTruncator
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.context.event.EventListener

/**
 * `ClazzClosedEvt` 订阅方：截断该班全部开放任教段（刻意不订阅 `ClazzReopenedEvt`）。
 * 遵循显式 `TenantContext.runWith`、先 `runWith` 后 `inTransaction`、两层幂等与失败重试语义。
 * 详见 `docs/backend/design-notes/staffing.md`。
 */
class StaffingClazzClosedListener(
    private val truncator: ClazzClosedTeachingTruncator,
    private val idempotentConsumers: IdempotentConsumerFactory,
) {

    private val logger: Logger = LoggerFactory.getLogger(StaffingClazzClosedListener::class.java)

    @EventListener
    fun on(event: ClazzClosedEvt) {
        TenantContext.runWith(event.tenantId) {
            val consumer = idempotentConsumers.wrapTenant(CONSUMER_NAME) { decoded ->
                val closed = decoded as ClazzClosedEvt
                val outcome = truncator.truncateOnClazzClosed(
                    clazzId = closed.clazzId,
                    closedDate = closed.closedDate,
                )
                // 记一行 INFO 而不是只在异常时说话：`affectedEmployees = 0` 是**有意义的答案**
                // （重复投递、或管理员已手工解除过任教），运维要靠这一行把它与
                // "监听器根本没被调用、事件死在死信里"区分开。
                logger.info(
                    "staffing 结班订阅完成：租户={} 班级={} 结班日={} 截断员工={} 截断段={}",
                    closed.tenantId, closed.clazzId, closed.closedDate,
                    outcome.affectedEmployees, outcome.truncatedSegments,
                )
                outcome
            }
            consumer.consume(event)
        }
    }

    companion object {
        /** 去重键（`(eventId, consumer)` 的一半）：`<上下文>:<用途>`。**改名即等于放弃历史去重记录**。 */
        const val CONSUMER_NAME: String = "staffing:clazz-closed"
    }
}
