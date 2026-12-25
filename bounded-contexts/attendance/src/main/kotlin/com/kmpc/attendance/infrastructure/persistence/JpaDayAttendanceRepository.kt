package com.kmpc.attendance.infrastructure.persistence

import com.kmpc.attendance.application.command.AttendancePersistenceConflict
import com.kmpc.attendance.domain.recognition.DayAttendance
import com.kmpc.attendance.domain.recognition.DayAttendanceChangedEvt
import com.kmpc.attendance.domain.recognition.DayAttendanceKey
import com.kmpc.platform.persistence.tenant.TenantContext
import jakarta.persistence.EntityManager
import jakarta.persistence.LockModeType

/** 只负责快照存储；调用方仍须持有校历及学生范围守卫。 */
class JpaDayAttendanceRepository(private val entityManager: EntityManager) {
    fun find(key: DayAttendanceKey): DayAttendance? = query(key).singleOrNull()?.toAggregate()

    fun findCurrentForUpdate(key: DayAttendanceKey): DayAttendance? {
        val entity = query(key, true).singleOrNull() ?: return null
        entityManager.refresh(entity, LockModeType.PESSIMISTIC_WRITE)
        return entity.toAggregate()
    }

    internal fun save(day: DayAttendance, event: DayAttendanceChangedEvt): Long {
        require(day.tenantId == TenantContext.require()) { "日认定租户与当前上下文不一致" }
        val existing = query(day.key, true).singleOrNull()
        val managed = if (existing == null) {
            if (event.baseVersion != null) throw AttendancePersistenceConflict()
            DayAttendanceEntity().also { it.create(day, event.eventId); entityManager.persist(it) }
        } else {
            entityManager.refresh(existing, LockModeType.PESSIMISTIC_WRITE)
            if (existing.id != day.id || event.baseVersion != existing.optVersion.toLong()) {
                throw AttendancePersistenceConflict()
            }
            existing.also { it.refresh(day, event.eventId) }
        }
        entityManager.flush()
        return managed.optVersion.toLong().also(day::markStored)
    }

    private fun query(key: DayAttendanceKey, lock: Boolean = false): List<DayAttendanceEntity> = entityManager.createQuery(
        "select d from DayAttendanceEntity d where d.campusId = :campus and d.studentId = :student and d.attendanceDate = :date",
        DayAttendanceEntity::class.java,
    ).setParameter("campus", key.campusId).setParameter("student", key.studentId).setParameter("date", key.date)
        .apply { if (lock) lockMode = LockModeType.PESSIMISTIC_WRITE }.resultList
}
