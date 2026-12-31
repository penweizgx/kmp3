package com.kmpc.attendance.infrastructure.persistence

import com.kmpc.attendance.application.archive.*
import com.kmpc.attendance.application.command.DayAttendanceWriteReceipt
import com.kmpc.attendance.domain.archive.*
import com.kmpc.contracts.port.StudentAttendanceArchiveQueryPort
import com.kmpc.contracts.port.StudentAttendanceArchiveSnapshot
import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.platform.domain.id.IdGenerator
import com.kmpc.platform.outbox.OutboxRecorder
import com.kmpc.platform.persistence.tenant.TenantContext
import jakarta.persistence.EntityManager
import jakarta.persistence.LockModeType
import java.time.Instant
import java.time.YearMonth
import java.util.UUID

class JpaAttendanceArchiveStorage(
    private val entityManager: EntityManager,
    private val ids: IdGenerator,
    private val outbox: OutboxRecorder,
) : AttendanceArchivePort, StudentAttendanceArchiveQueryPort {

    override fun lockOrCreateMonth(campusId: Long, studentId: Long, month: YearMonth): LockedStudentMonthState {
        val monthStr = month.toString()
        fun selectForUpdate(): StudentAttendanceMonthEntity? = entityManager.createQuery(
            "select m from StudentAttendanceMonthEntity m where m.campusId=:campus and m.studentId=:student and m.month=:month",
            StudentAttendanceMonthEntity::class.java,
        ).setParameter("campus", campusId).setParameter("student", studentId).setParameter("month", monthStr)
            .setLockMode(LockModeType.PESSIMISTIC_WRITE).resultList.singleOrNull()

        val current = selectForUpdate() ?: run {
            entityManager.createNativeQuery(
                "insert into t_attendance_student_month" +
                    " (id,campus_id,student_id,attendance_month,locked,archive_version,last_archive_version,opt_created_at,opt_modified_at,opt_version,opt_deleted)" +
                    " values (:id,:campus,:student,:month,false,null,0,:now,:now,0,0) on duplicate key update id=id",
            ).setParameter("id", ids.nextId()).setParameter("campus", campusId).setParameter("student", studentId)
                .setParameter("month", monthStr).setParameter("now", System.currentTimeMillis()).executeUpdate()
            requireNotNull(selectForUpdate())
        }
        return LockedStudentMonthState(current.id, current.locked, current.archiveVersion, current.lastArchiveVersion)
    }

    override fun replayArchive(commandId: UUID, tenantId: Long, fingerprint: String): ArchiveCommandReceipt? {
        require(tenantId == TenantContext.require()) { "归档命令租户与上下文不一致" }
        val command = entityManager.find(AttendanceCommandEntity::class.java, commandId) ?: return null
        if (command.inputFingerprint != fingerprint) throw BizException(ErrorCode.ATTENDANCE_COMMAND_INPUT_CONFLICT)
        val stored = requireNotNull(command.receipt)
        val snapshot = entityManager.find(StudentMonthSnapshotEntity::class.java, stored.attendanceId)
            ?: throw BizException(ErrorCode.ATTENDANCE_SOURCE_UNAVAILABLE)
        val payload = requireNotNull(snapshot.snapshotPayload)
        return ArchiveCommandReceipt(
            studentId = snapshot.studentId,
            campusId = snapshot.campusId,
            month = snapshot.month,
            studentMonthId = snapshot.studentMonthId,
            snapshotId = snapshot.id,
            archiveVersion = snapshot.archiveVersion,
            expectedDays = payload.expectedDays,
            presentDays = payload.presentDays,
            leaveDays = payload.leaveDays,
            attendanceRatePercent = payload.attendanceRate,
            eventId = stored.eventId,
        )
    }

    override fun replayUnlock(commandId: UUID, tenantId: Long, fingerprint: String): UnlockCommandReceipt? {
        require(tenantId == TenantContext.require()) { "撤销命令租户与上下文不一致" }
        val command = entityManager.find(AttendanceCommandEntity::class.java, commandId) ?: return null
        if (command.inputFingerprint != fingerprint) throw BizException(ErrorCode.ATTENDANCE_COMMAND_INPUT_CONFLICT)
        val stored = requireNotNull(command.receipt)
        val req = entityManager.find(StudentMonthUnlockRequestEntity::class.java, stored.attendanceId)
            ?: throw BizException(ErrorCode.ATTENDANCE_SOURCE_UNAVAILABLE)
        val monthEntity = entityManager.find(StudentAttendanceMonthEntity::class.java, req.studentMonthId)
        return UnlockCommandReceipt(
            requestId = req.id,
            studentId = req.studentId,
            campusId = req.campusId,
            month = req.month,
            targetArchiveVersion = req.targetArchiveVersion,
            status = req.status.name,
            version = stored.version,
            locked = monthEntity?.locked ?: false,
            eventId = stored.eventId,
        )
    }

    override fun saveArchive(
        commandId: UUID,
        tenantId: Long,
        fingerprint: String,
        campusId: Long,
        studentId: Long,
        month: YearMonth,
        clazzIds: List<Long>,
        actorId: Long,
        actorName: String?,
        occurredAt: Instant,
        calendarDigest: String,
        payload: AttendanceSnapshotPayload,
    ): ArchiveCommandReceipt {
        val monthEntity = entityManager.createQuery(
            "select m from StudentAttendanceMonthEntity m where m.campusId=:campus and m.studentId=:student and m.month=:month",
            StudentAttendanceMonthEntity::class.java,
        ).setParameter("campus", campusId).setParameter("student", studentId).setParameter("month", month.toString())
            .setLockMode(LockModeType.PESSIMISTIC_WRITE).singleResult
        val newVersion = monthEntity.lockNextArchive()
        val snapshotId = ids.nextId()
        val snapshot = StudentMonthSnapshotEntity().also {
            it.create(snapshotId, tenantId, campusId, studentId, month, monthEntity.id, newVersion, actorId, actorName, occurredAt, calendarDigest, payload)
        }
        entityManager.persist(snapshot)
        val event = StudentMonthArchivedEvt(
            campusId = campusId,
            studentId = studentId,
            month = month.toString(),
            snapshotId = snapshotId,
            archiveVersion = newVersion,
            clazzIds = clazzIds.distinct().sorted(),
            calendarDigest = calendarDigest,
            actorId = actorId,
            commandId = commandId,
            occurredAt = occurredAt,
        )
        outbox.record(listOf(event))
        entityManager.persist(AttendanceCommandEntity().also {
            it.create(commandId, tenantId, fingerprint, DayAttendanceWriteReceipt(snapshotId, newVersion, event.eventId))
        })
        entityManager.flush()
        return ArchiveCommandReceipt(
            studentId = studentId,
            campusId = campusId,
            month = month.toString(),
            studentMonthId = monthEntity.id,
            snapshotId = snapshotId,
            archiveVersion = newVersion,
            expectedDays = payload.expectedDays,
            presentDays = payload.presentDays,
            leaveDays = payload.leaveDays,
            attendanceRatePercent = payload.attendanceRate,
            eventId = event.eventId,
        )
    }

    override fun findSnapshot(campusId: Long, studentId: Long, month: YearMonth, version: Long): StoredStudentSnapshot? {
        val entity = entityManager.createQuery(
            "select s from StudentMonthSnapshotEntity s where s.campusId=:campus and s.studentId=:student and s.month=:month and s.archiveVersion=:version",
            StudentMonthSnapshotEntity::class.java,
        ).setParameter("campus", campusId).setParameter("student", studentId)
            .setParameter("month", month.toString()).setParameter("version", version)
            .resultList.singleOrNull() ?: return null
        return entity.toStored()
    }

    override fun findActiveSnapshot(campusId: Long, studentId: Long, month: YearMonth): StoredStudentSnapshot? {
        val monthEntity = entityManager.createQuery(
            "select m from StudentAttendanceMonthEntity m where m.campusId=:campus and m.studentId=:student and m.month=:month",
            StudentAttendanceMonthEntity::class.java,
        ).setParameter("campus", campusId).setParameter("student", studentId).setParameter("month", month.toString())
            .resultList.singleOrNull() ?: return null
        val version = monthEntity.archiveVersion ?: return null
        if (!monthEntity.locked) return null
        return findSnapshot(campusId, studentId, month, version)
    }

    override fun findActiveSnapshots(
        campusId: Long,
        studentIds: Collection<Long>,
        month: YearMonth,
    ): Map<Long, StoredStudentSnapshot> {
        if (studentIds.isEmpty()) return emptyMap()
        val activeVersions = entityManager.createQuery(
            "select m from StudentAttendanceMonthEntity m where m.campusId=:campus and m.studentId in :students and m.month=:month and m.locked = true and m.archiveVersion is not null",
            StudentAttendanceMonthEntity::class.java,
        ).setParameter("campus", campusId).setParameter("students", studentIds.distinct())
            .setParameter("month", month.toString())
            .resultList.associate { it.studentId to requireNotNull(it.archiveVersion) }
        if (activeVersions.isEmpty()) return emptyMap()
        val snapshots = entityManager.createQuery(
            "select s from StudentMonthSnapshotEntity s where s.campusId=:campus and s.studentId in :students and s.month=:month",
            StudentMonthSnapshotEntity::class.java,
        ).setParameter("campus", campusId).setParameter("students", activeVersions.keys)
            .setParameter("month", month.toString()).resultList
        return snapshots
            .filter { activeVersions[it.studentId] == it.archiveVersion }
            .associate { it.studentId to it.toStored() }
    }

    override fun listVersionSummaries(
        campusId: Long,
        studentId: Long,
        month: YearMonth,
        activeVersion: Long?,
    ): List<ArchiveVersionSummary> = entityManager.createQuery(
        "select s from StudentMonthSnapshotEntity s where s.campusId=:campus and s.studentId=:student and s.month=:month order by s.archiveVersion desc",
        StudentMonthSnapshotEntity::class.java,
    ).setParameter("campus", campusId).setParameter("student", studentId).setParameter("month", month.toString())
        .resultList.map {
            ArchiveVersionSummary(it.archiveVersion, activeVersion != null && it.archiveVersion == activeVersion, it.archivedBy, it.archivedByName, it.archivedAt, it.calendarDigest)
        }

    override fun findLeaveTypesByRecordIds(recordIds: Collection<Long>): Map<Long, String> {
        if (recordIds.isEmpty()) return emptyMap()
        return entityManager.createQuery(
            "select e.id, e.type from EffectiveLeaveEntity e where e.id in :ids",
            Array<Any>::class.java,
        ).setParameter("ids", recordIds.distinct()).resultList.associate {
            (it[0] as Long) to (it[1] as com.kmpc.attendance.domain.leave.LeaveType).name
        }
    }

    override fun createUnlockRequest(
        commandId: UUID,
        tenantId: Long,
        fingerprint: String,
        campusId: Long,
        studentId: Long,
        month: YearMonth,
        studentMonthId: Long,
        targetArchiveVersion: Long,
        reason: String,
        actorId: Long,
        actorName: String?,
        occurredAt: Instant,
    ): UnlockCommandReceipt {
        val reqId = ids.nextId()
        val entity = StudentMonthUnlockRequestEntity().also {
            it.create(reqId, tenantId, campusId, studentId, month, studentMonthId, targetArchiveVersion, reason, actorId, actorName, occurredAt)
        }
        entityManager.persist(entity)
        val event = StudentMonthUnlockRequestedEvt(
            requestId = reqId,
            campusId = campusId,
            studentId = studentId,
            month = month.toString(),
            targetArchiveVersion = targetArchiveVersion,
            reason = reason,
            actorId = actorId,
            commandId = commandId,
            occurredAt = occurredAt,
        )
        outbox.record(listOf(event))
        entityManager.persist(AttendanceCommandEntity().also {
            it.create(commandId, tenantId, fingerprint, DayAttendanceWriteReceipt(reqId, 0L, event.eventId))
        })
        entityManager.flush()
        return UnlockCommandReceipt(
            requestId = reqId,
            studentId = studentId,
            campusId = campusId,
            month = month.toString(),
            targetArchiveVersion = targetArchiveVersion,
            status = entity.status.name,
            version = entity.optVersion.toLong(),
            locked = true,
            eventId = event.eventId,
        )
    }

    override fun findUnlockRequest(campusId: Long, requestId: Long): UnlockRequestRecord? {
        val entity = entityManager.find(StudentMonthUnlockRequestEntity::class.java, requestId) ?: return null
        val record = entity.takeIf { it.campusId == campusId }?.toRecord()
        entityManager.detach(entity)
        return record
    }

    override fun findPendingUnlockRequests(
        campusId: Long,
        studentIds: Collection<Long>,
        month: YearMonth,
    ): Map<Long, UnlockRequestRecord> {
        if (studentIds.isEmpty()) return emptyMap()
        return entityManager.createQuery(
            "select r from StudentMonthUnlockRequestEntity r where r.campusId=:campus and r.studentId in :students and r.month=:month and r.status=:status",
            StudentMonthUnlockRequestEntity::class.java,
        ).setParameter("campus", campusId).setParameter("students", studentIds.distinct())
            .setParameter("month", month.toString()).setParameter("status", UnlockRequestStatus.PENDING_REVIEW)
            .resultList.associate { it.studentId to it.toRecord() }
    }

    override fun listUnlockRequests(
        campusId: Long,
        studentIds: Set<Long>?,
        month: YearMonth?,
        status: UnlockRequestStatus?,
        offset: Int,
        size: Int,
    ): Pair<List<UnlockRequestRecord>, Long> {
        if (studentIds != null && studentIds.isEmpty()) return emptyList<UnlockRequestRecord>() to 0L
        val clauses = mutableListOf("r.campusId = :campus")
        if (studentIds != null) clauses += "r.studentId in :students"
        if (month != null) clauses += "r.month = :month"
        if (status != null) clauses += "r.status = :status"
        val where = clauses.joinToString(" and ")
        fun bind(q: jakarta.persistence.Query): jakarta.persistence.Query = q.setParameter("campus", campusId).also {
            if (studentIds != null) it.setParameter("students", studentIds)
            if (month != null) it.setParameter("month", month.toString())
            if (status != null) it.setParameter("status", status)
        }
        val total = bind(entityManager.createQuery("select count(r) from StudentMonthUnlockRequestEntity r where $where"))
            .singleResult as Long
        val rows = bind(
            entityManager.createQuery(
                "select r from StudentMonthUnlockRequestEntity r where $where order by r.requestedAt desc, r.id desc",
                StudentMonthUnlockRequestEntity::class.java,
            ),
        ).setFirstResult(offset).setMaxResults(size).resultList
            .map { (it as StudentMonthUnlockRequestEntity).toRecord() }
        return rows to total
    }

    override fun decideUnlockRequest(
        commandId: UUID,
        tenantId: Long,
        fingerprint: String,
        campusId: Long,
        requestId: Long,
        expectedVersion: Long,
        approve: Boolean,
        reason: String?,
        actorId: Long,
        actorName: String?,
        occurredAt: Instant,
    ): UnlockCommandReceipt {
        val req = entityManager.find(StudentMonthUnlockRequestEntity::class.java, requestId, LockModeType.PESSIMISTIC_WRITE)
            ?.takeIf { it.campusId == campusId }
            ?: throw BizException(ErrorCode.ATTENDANCE_OBJECT_NOT_FOUND)
        entityManager.refresh(req, LockModeType.PESSIMISTIC_WRITE)
        if (req.optVersion.toLong() != expectedVersion) throw BizException(ErrorCode.OPTIMISTIC_LOCK_CONFLICT)
        if (req.status != UnlockRequestStatus.PENDING_REVIEW) {
            throw BizException(ErrorCode.ATTENDANCE_ARCHIVE_VERSION_CONFLICT)
        }
        val monthEntity = entityManager.find(StudentAttendanceMonthEntity::class.java, req.studentMonthId, LockModeType.PESSIMISTIC_WRITE)
            ?: throw BizException(ErrorCode.ATTENDANCE_OBJECT_NOT_FOUND)
        entityManager.refresh(monthEntity, LockModeType.PESSIMISTIC_WRITE)
        val event = if (approve) {
            if (!monthEntity.locked || monthEntity.archiveVersion != req.targetArchiveVersion) {
                throw BizException(ErrorCode.ATTENDANCE_ARCHIVE_VERSION_CONFLICT)
            }
            req.approve(actorId, actorName, occurredAt, reason)
            monthEntity.unlock()
            StudentMonthUnlockApprovedEvt(
                requestId = req.id, campusId = campusId, studentId = req.studentId, month = req.month,
                targetArchiveVersion = req.targetArchiveVersion, reason = reason, actorId = actorId,
                commandId = commandId, occurredAt = occurredAt,
            )
        } else {
            val requiredReason = reason?.takeIf { it.isNotBlank() } ?: throw BizException(ErrorCode.PARAM_INVALID)
            req.reject(actorId, actorName, occurredAt, requiredReason)
            StudentMonthUnlockRejectedEvt(
                requestId = req.id, campusId = campusId, studentId = req.studentId, month = req.month,
                targetArchiveVersion = req.targetArchiveVersion, reason = requiredReason, actorId = actorId,
                commandId = commandId, occurredAt = occurredAt,
            )
        }
        outbox.record(listOf(event))
        entityManager.flush()
        entityManager.persist(AttendanceCommandEntity().also {
            it.create(commandId, tenantId, fingerprint, DayAttendanceWriteReceipt(req.id, req.optVersion.toLong(), event.eventId))
        })
        entityManager.flush()
        return UnlockCommandReceipt(
            requestId = req.id,
            studentId = req.studentId,
            campusId = campusId,
            month = req.month,
            targetArchiveVersion = req.targetArchiveVersion,
            status = req.status.name,
            version = req.optVersion.toLong(),
            locked = monthEntity.locked,
            eventId = event.eventId,
        )
    }

    // ── StudentAttendanceArchiveQueryPort（供 billing P4 使用）─────────────────

    override fun activeSnapshot(campusId: Long, studentId: Long, month: YearMonth): StudentAttendanceArchiveSnapshot? =
        findActiveSnapshot(campusId, studentId, month)?.toContract()

    override fun activeSnapshots(
        campusId: Long,
        studentIds: Collection<Long>,
        month: YearMonth,
    ): Map<Long, StudentAttendanceArchiveSnapshot> =
        findActiveSnapshots(campusId, studentIds, month).mapValues { it.value.toContract() }

    override fun snapshot(
        campusId: Long,
        studentId: Long,
        month: YearMonth,
        archiveVersion: Long,
    ): StudentAttendanceArchiveSnapshot? =
        findSnapshot(campusId, studentId, month, archiveVersion)?.toContract()

    private fun StudentMonthSnapshotEntity.toStored() = StoredStudentSnapshot(
        snapshotId = id,
        studentMonthId = studentMonthId,
        campusId = campusId,
        studentId = studentId,
        month = YearMonth.parse(month),
        archiveVersion = archiveVersion,
        archivedBy = archivedBy,
        archivedByName = archivedByName,
        archivedAt = archivedAt,
        calendarDigest = calendarDigest,
        payload = requireNotNull(snapshotPayload),
    )

    private fun StoredStudentSnapshot.toContract(): StudentAttendanceArchiveSnapshot = payload.toContract(
        campusId, studentId, month, archiveVersion, archivedBy, archivedByName, archivedAt, calendarDigest,
    )

    private fun StudentMonthUnlockRequestEntity.toRecord() = UnlockRequestRecord(
        requestId = id, campusId = campusId, studentId = studentId, month = YearMonth.parse(month),
        studentMonthId = studentMonthId, targetArchiveVersion = targetArchiveVersion, status = status,
        reason = reason, requestedBy = requestedBy, requestedByName = requestedByName, requestedAt = requestedAt,
        decidedBy = decidedBy, decidedByName = decidedByName, decidedAt = decidedAt, decisionReason = decisionReason,
        version = optVersion.toLong(),
    )
}
