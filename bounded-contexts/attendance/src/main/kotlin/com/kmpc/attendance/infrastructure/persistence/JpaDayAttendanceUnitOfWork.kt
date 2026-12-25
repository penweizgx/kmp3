package com.kmpc.attendance.infrastructure.persistence

import com.kmpc.attendance.application.command.*
import com.kmpc.attendance.domain.recognition.DayAttendance
import com.kmpc.attendance.domain.recognition.DayAttendanceChangedEvt
import com.kmpc.platform.outbox.OutboxRecorder
import com.kmpc.platform.persistence.tenant.TenantContext
import jakarta.persistence.EntityManager
import java.sql.SQLIntegrityConstraintViolationException
import java.sql.SQLTransactionRollbackException
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate

/** 未自动装配。未来入站调用者须在本事务内先鉴权、持业务锁，再使用此提交器。 */
class JpaDayAttendanceUnitOfWork(
    private val entityManager: EntityManager,
    private val outbox: OutboxRecorder,
    transactionManager: PlatformTransactionManager,
) : DayAttendanceTransactionPort {
    private val transactions = TransactionTemplate(transactionManager)
    private val days = JpaDayAttendanceRepository(entityManager)

    override fun replay(input: DayAttendanceWriteInput): DayAttendanceWriteReceipt? {
        require(input.tenantId == TenantContext.require())
        val command = entityManager.find(AttendanceCommandEntity::class.java, input.commandId) ?: return null
        require(command.tenantId == input.tenantId)
        if (command.inputFingerprint != input.fingerprint()) throw AttendanceCommandInputConflict()
        return requireNotNull(command.receipt)
    }

    /** 授权检查须在调用前完成；首次变化回调须校验校历、主班、月锁及有效请假。 */
    override fun commit(input: DayAttendanceWriteInput, change: () -> DayAttendance): DayAttendanceWriteReceipt {
        require(input.tenantId == TenantContext.require()) { "命令租户与当前上下文不一致" }
        try {
            return requireNotNull(transactions.execute {
                replay(input)?.let { return@execute it }
                val fingerprint = input.fingerprint()
                val day = change()
                val event = day.pendingEvents.single() as DayAttendanceChangedEvt
                validate(input, day, event)
                val version = days.save(day, event)
                entityManager.persist(DayAttendanceAuditEntity().also { it.create(event, version) })
                val receipt = DayAttendanceWriteReceipt(day.id, version, event.eventId)
                entityManager.persist(AttendanceCommandEntity().also {
                    it.create(input.commandId, input.tenantId, fingerprint, receipt)
                })
                outbox.record(listOf(event))
                entityManager.flush()
                day.pullPendingEvents()
                receipt
            })
        } catch (failure: RuntimeException) {
            if (generateSequence<Throwable>(failure) { it.cause }.take(10)
                    .any { it is SQLIntegrityConstraintViolationException || it is SQLTransactionRollbackException }) {
                throw AttendancePersistenceConflict(failure)
            }
            throw failure
        }
    }

    private fun validate(input: DayAttendanceWriteInput, day: DayAttendance, event: DayAttendanceChangedEvt) {
        require(day.tenantId == input.tenantId && event.tenantId == input.tenantId)
        require(day.key == input.key && event.key == input.key && event.attendanceId == day.id)
        require(event.commandId == input.commandId && event.actorId == input.actorId && event.action == input.action)
        require(event.attribution.clazzId == input.clazzId)
        require(event.baseVersion == input.expectedVersion && event.reason == input.reason)
        require(event.relatedLeaveApplicationId == input.relatedLeaveApplicationId)
        require(event.after?.remark == input.remark)
        require(day.attribution == event.attribution && day.current == event.after)
    }
}
