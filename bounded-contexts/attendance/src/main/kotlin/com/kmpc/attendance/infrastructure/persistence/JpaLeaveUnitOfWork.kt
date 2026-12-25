package com.kmpc.attendance.infrastructure.persistence

import com.kmpc.attendance.application.command.DayAttendanceWriteReceipt
import com.kmpc.attendance.application.leave.*
import com.kmpc.attendance.domain.leave.EffectiveLeave
import com.kmpc.attendance.domain.leave.EffectiveLeaveCoverage
import com.kmpc.attendance.domain.leave.LeaveApplication
import com.kmpc.attendance.domain.recognition.DayAttendanceChangedEvt
import com.kmpc.platform.domain.DomainEvent
import com.kmpc.platform.domain.id.IdGenerator
import com.kmpc.platform.outbox.OutboxRecorder
import com.kmpc.platform.persistence.tenant.TenantContext
import jakarta.persistence.EntityManager
import java.time.LocalDate
import java.util.UUID
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate

/**
 * 请假写入提交器：申请、有效记录、覆盖日、日认定、审计、回执与 Outbox 同事务。
 * 调用方须先完成对象授权，并在同一事务内持校历、学籍与学生月锁；本类不重复业务判断。
 */
class JpaLeaveUnitOfWork(
    private val entityManager: EntityManager,
    private val outbox: OutboxRecorder,
    private val ids: IdGenerator,
    transactionManager: PlatformTransactionManager,
) : LeaveTransactionPort {
    private val transactions = TransactionTemplate(transactionManager)
    private val days = JpaDayAttendanceRepository(entityManager)

    override fun replay(input: LeaveWriteInput): LeaveWriteReceipt? {
        require(input.tenantId == TenantContext.require()) { "请假命令租户与当前上下文不一致" }
        val command = entityManager.find(AttendanceCommandEntity::class.java, input.commandId) ?: return null
        require(command.tenantId == input.tenantId) { "请假回执租户与命令不一致" }
        if (command.inputFingerprint != input.fingerprint()) throw LeaveCommandInputConflict()
        val stored = requireNotNull(command.receipt) { "请假回执缺失" }
        return LeaveWriteReceipt(
            input.applicationId, input.recordId ?: stored.attendanceId, null, statusOf(input.action), stored.version,
            coveredDatesOf(stored.attendanceId), emptyList(),
        )
    }

    override fun commit(input: LeaveWriteInput, change: () -> LeaveCommitOutcome): LeaveWriteReceipt =
        requireNotNull(transactions.execute {
            replay(input)?.let { return@execute it }
            val fingerprint = input.fingerprint()
            val outcome = change()
            val events = mutableListOf<DomainEvent>()
            outcome.application?.let {
                upsertApplication(it)
                events += it.pendingEvents
            }
            outcome.records.forEach { write ->
                upsertRecord(write.record)
                events += write.record.pendingEvents
                replaceCoverages(write.record)
            }
            outcome.days.forEach { day ->
                val event = day.pendingEvents.single() as DayAttendanceChangedEvt
                val version = days.save(day, event)
                entityManager.persist(DayAttendanceAuditEntity().also { it.create(event, version) })
                events += event
                day.pullPendingEvents()
            }
            outbox.record(events)
            val primary = outcome.records.firstOrNull()?.record
            entityManager.persist(AttendanceCommandEntity().also {
                it.create(input.commandId, input.tenantId, fingerprint, DayAttendanceWriteReceipt(
                    primary?.id ?: input.applicationId ?: 0L,
                    primary?.version ?: outcome.application?.version ?: 0L,
                    events.firstOrNull()?.eventId ?: UUID.randomUUID(),
                ))
            })
            entityManager.flush()
            outcome.application?.pullPendingEvents()
            outcome.records.forEach { it.record.pullPendingEvents() }
            val childId = outcome.records.getOrNull(1)?.record?.id
            val kept = primary?.coverages?.map { it.date }?.sorted().orEmpty()
            LeaveWriteReceipt(
                input.applicationId, primary?.id, childId, statusOf(input.action),
                primary?.version ?: outcome.application?.version ?: 0L,
                kept, outcome.clearedDates.sorted(), if (input.action == LeaveWriteAction.END) kept else emptyList(),
            )
        })

    private fun upsertApplication(application: LeaveApplication) {
        val existing = entityManager.find(LeaveApplicationEntity::class.java, application.id)
        if (existing == null) entityManager.persist(LeaveApplicationEntity().also { it.create(application) })
        else existing.refresh(application)
    }

    private fun upsertRecord(record: EffectiveLeave) {
        val existing = entityManager.find(EffectiveLeaveEntity::class.java, record.id)
        if (existing == null) entityManager.persist(EffectiveLeaveEntity().also { it.create(record) })
        else existing.refresh(record)
    }

    /** 覆盖日以聚合状态为准：先清旧行再按当前覆盖重建，避免残留已解除的日期。 */
    private fun replaceCoverages(record: EffectiveLeave) {
        entityManager.createQuery("delete from EffectiveLeaveCoverageEntity c where c.recordId = :id")
            .setParameter("id", record.id)
            .executeUpdate()
        record.coverages.sortedBy { it.date }.forEach { coverage ->
            entityManager.persist(EffectiveLeaveCoverageEntity().also {
                it.create(ids.nextId(), record, EffectiveLeaveCoverage(coverage.date))
            })
        }
    }

    private fun statusOf(action: LeaveWriteAction) = when (action) {
        LeaveWriteAction.APPROVE -> "APPROVED"
        LeaveWriteAction.REJECT -> "REJECTED"
        LeaveWriteAction.REGISTER -> "ACTIVE"
        LeaveWriteAction.ADJUST -> "ACTIVE"
        LeaveWriteAction.END -> "ENDED"
        LeaveWriteAction.SPLIT -> "SPLIT"
        LeaveWriteAction.VOID -> "VOIDED"
    }

    private fun coveredDatesOf(recordId: Long): List<LocalDate> = entityManager.createQuery(
        "select c.coverageDate from EffectiveLeaveCoverageEntity c where c.recordId = :id order by c.coverageDate",
        LocalDate::class.java,
    ).setParameter("id", recordId).resultList
}
