package com.kmpc.staffing.application.command

import com.kmpc.platform.outbox.OutboxRecorder
import com.kmpc.staffing.domain.port.EmployeeRepository
import java.time.Clock
import java.time.LocalDate

/**
 * 班级结班时截断该班全部开放任教段（staffing 唯一的反应式业务，无 REST 端点）。
 * 在单事务内逐员工调用聚合方法以发出 E9 事件并守住不变量；无开放段时为空操作。
 * 幂等与租户边界说明见 `docs/backend/design-notes/staffing.md`。
 */
open class ClazzClosedTeachingTruncator(
    private val employees: EmployeeRepository,
    private val clock: Clock,
    outbox: OutboxRecorder,
) : OutboxAwareHandler(outbox) {

    /**
     * 截断某班级的全部开放任教段。
     *
     * @param closedDate 结班的**业务日期**（只进事件，不写班级字段）；截断到它的前一天
     * @return 本次实际影响的范围，供监听器记日志（`affectedEmployees = 0` 是正常答案）
     */
    open fun truncateOnClazzClosed(clazzId: Long, closedDate: LocalDate): ClazzClosedTeachingOutcome {
        val affected = employees.findByOpenTeaching(clazzId)
        var affectedEmployees = 0
        var truncatedSegments = 0

        affected.forEach { employee ->
            val truncated = employee.truncateTeachingsOnClazzClosed(
                clazzId = clazzId,
                closedDate = closedDate,
                changedAt = clock.instant(),
            )
            // 0 = 该员工此刻已无开放段（并发下另一个事务刚截断过、或仓储返回了陈旧快照）：
            // 不保存、不发事件——"没有变化"不是错误
            if (truncated == 0) return@forEach

            employees.save(employee)
            record(employee)
            affectedEmployees++
            truncatedSegments += truncated
        }

        return ClazzClosedTeachingOutcome(
            clazzId = clazzId,
            affectedEmployees = affectedEmployees,
            truncatedSegments = truncatedSegments,
        )
    }
}

/**
 * 一次结班截断的影响范围（写进监听器的 INFO 日志）。
 *
 * 返回计数而不是"被截断的员工列表"：调用方（监听器）只需要回答"这次事件到底改了什么"，
 * 而具体改了哪些人可以从发件箱的 E9 事件流里读出来——那是**唯一的事实来源**，
 * 在这里再复制一份只会制造第二个会漂移的答案。
 */
data class ClazzClosedTeachingOutcome(
    /** 结班的班级。 */
    val clazzId: Long,
    /** 本次实际被截断任教的员工数。 */
    val affectedEmployees: Int,
    /** 本次实际截断的任教段数（一个员工在同班可以有多段——三类教师各自成段）。 */
    val truncatedSegments: Int,
)
