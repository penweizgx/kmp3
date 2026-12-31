package com.kmpc.attendance.infrastructure.report

import com.kmpc.attendance.application.report.ClassAttendanceReportService
import com.kmpc.attendance.domain.archive.StudentMonthUnlockApprovedEvt
import com.kmpc.contracts.port.AttendanceEnrollmentQueryPort
import com.kmpc.platform.outbox.OutboxTenantRegistry
import com.kmpc.platform.persistence.tenant.TenantContext
import java.time.Clock
import java.time.YearMonth
import org.slf4j.LoggerFactory
import org.springframework.context.event.EventListener
import org.springframework.scheduling.annotation.Scheduled

/** 租户内撤销审批通过后异步复核受影响班级报表（读时始终同步核对，本监听用于落库标脏及发出 Stale 事件）。 */
class ClassReportReconciliationListener(
    private val reports: ClassAttendanceReportService,
    private val enrollment: AttendanceEnrollmentQueryPort,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @EventListener
    fun onUnlockApproved(event: StudentMonthUnlockApprovedEvt) {
        val month = YearMonth.parse(event.month)
        val memberships = enrollment.primaryMembershipsForStudent(event.studentId, month.atDay(1), month.atEndOfMonth())
            .filter { it.campusId == event.campusId }
        memberships.map { it.clazzId }.distinct().forEach { clazzId ->
            try {
                reports.reconcilePublishedReport(event.campusId, clazzId, month, event.eventId)
            } catch (failure: Exception) {
                log.warn("撤销审批后复核班级报表失败: clazzId={}, month={}", clazzId, month, failure)
            }
        }
    }
}

/** 班级月度考勤报表定时首跑触发器（默认关闭，需显式开启 `kmp.attendance.report-scheduler.enabled=true`）。 */
class ClassAttendanceReportScheduler(
    private val registry: OutboxTenantRegistry,
    private val reports: ClassAttendanceReportService,
    private val clock: Clock,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(cron = "\${kmp.attendance.report-scheduler.cron:0 0 2 1 * *}")
    fun triggerMonthlyFirstRun() {
        val now = clock.instant()
        var after = 0L
        while (true) {
            val batch = registry.findReadyAfter(after, 100)
            if (batch.isEmpty()) break
            for (tenantId in batch) {
                try {
                    TenantContext.runWith(tenantId) {
                        reports.runDueFirstGenerationsForCurrentTenant(now)
                    }
                } catch (failure: Exception) {
                    log.warn("定时首跑班级考勤报表失败: tenantId={}", tenantId, failure)
                }
            }
            after = batch.last()
        }
    }
}
