package com.kmpc.attendance.infrastructure.persistence

import com.kmpc.attendance.application.command.DayAttendanceWriteReceipt
import com.kmpc.attendance.application.report.*
import com.kmpc.attendance.domain.report.ClassAttendanceReportPublishedEvt
import com.kmpc.attendance.domain.report.ClassAttendanceReportStaleEvt
import com.kmpc.attendance.domain.report.ClassReportTriggerType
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

class JpaClassReportStorage(
    private val entityManager: EntityManager,
    private val ids: IdGenerator,
    private val outbox: OutboxRecorder,
) : ClassReportStoragePort {

    override fun findRoot(campusId: Long, clazzId: Long, month: YearMonth): StoredClassReportRoot? =
        entityManager.createQuery(
            "select r from ClassAttendanceReportEntity r where r.campusId=:campus and r.clazzId=:clazz and r.month=:month",
            ClassAttendanceReportEntity::class.java,
        ).setParameter("campus", campusId).setParameter("clazz", clazzId).setParameter("month", month.toString())
            .resultList.singleOrNull()?.toStored()

    override fun findPublishedRootsByClazz(campusId: Long, clazzId: Long, month: YearMonth): StoredClassReportRoot? =
        findRoot(campusId, clazzId, month)?.takeIf { it.latestVersion > 0 }

    override fun lockOrCreateRoot(tenantId: Long, campusId: Long, clazzId: Long, month: YearMonth): StoredClassReportRoot {
        val monthStr = month.toString()
        fun selectForUpdate(): ClassAttendanceReportEntity? = entityManager.createQuery(
            "select r from ClassAttendanceReportEntity r where r.campusId=:campus and r.clazzId=:clazz and r.month=:month",
            ClassAttendanceReportEntity::class.java,
        ).setParameter("campus", campusId).setParameter("clazz", clazzId).setParameter("month", monthStr)
            .setLockMode(LockModeType.PESSIMISTIC_WRITE).resultList.singleOrNull()

        val locked = selectForUpdate() ?: run {
            val now = System.currentTimeMillis()
            entityManager.createNativeQuery(
                "insert into t_attendance_class_report" +
                    " (id,tenant_id,campus_id,clazz_id,attendance_month,latest_version,stale_flagged,opt_created_at,opt_modified_at,opt_version,opt_deleted)" +
                    " values (:id,:tenant,:campus,:clazz,:month,0,false,:now,:now,0,0) on duplicate key update id=id",
            ).setParameter("id", ids.nextId()).setParameter("tenant", tenantId).setParameter("campus", campusId)
                .setParameter("clazz", clazzId).setParameter("month", monthStr).setParameter("now", now).executeUpdate()
            requireNotNull(selectForUpdate())
        }
        return locked.toStored()
    }

    override fun findLatestVersion(reportId: Long, version: Long): StoredClassReportVersion? =
        entityManager.createQuery(
            "select v from ClassAttendanceReportVersionEntity v where v.reportId=:reportId and v.reportVersion=:ver",
            ClassAttendanceReportVersionEntity::class.java,
        ).setParameter("reportId", reportId).setParameter("ver", version)
            .resultList.singleOrNull()?.toStored()

    override fun listPublishedRoots(
        campusId: Long,
        allowedClazzIds: Set<Long>?,
        clazzId: Long?,
        month: YearMonth?,
        gradeLevel: String?,
        termId: Long?,
    ): List<StoredClassReportRoot> {
        if (allowedClazzIds != null && allowedClazzIds.isEmpty()) return emptyList()
        val clauses = mutableListOf("r.campusId = :campus", "r.latestVersion > 0")
        if (allowedClazzIds != null) clauses += "r.clazzId in :allowed"
        if (clazzId != null) clauses += "r.clazzId = :clazz"
        if (month != null) clauses += "r.month = :month"
        if (gradeLevel != null) clauses += "r.lastGradeLevel = :grade"
        if (termId != null) clauses += "r.lastTermId = :term"
        val jpql = "select r from ClassAttendanceReportEntity r where ${clauses.joinToString(" and ")} order by r.month desc, r.clazzId asc"
        val query = entityManager.createQuery(jpql, ClassAttendanceReportEntity::class.java)
            .setParameter("campus", campusId)
        if (allowedClazzIds != null) query.setParameter("allowed", allowedClazzIds)
        if (clazzId != null) query.setParameter("clazz", clazzId)
        if (month != null) query.setParameter("month", month.toString())
        if (gradeLevel != null) query.setParameter("grade", gradeLevel)
        if (termId != null) query.setParameter("term", termId)
        return query.resultList.map { it.toStored() }
    }

    override fun replayGenerate(commandId: UUID, tenantId: Long, fingerprint: String): StoredClassReportVersion? {
        require(tenantId == TenantContext.require())
        val cmd = entityManager.find(AttendanceCommandEntity::class.java, commandId) ?: return null
        if (cmd.inputFingerprint != fingerprint) throw BizException(ErrorCode.ATTENDANCE_COMMAND_INPUT_CONFLICT)
        val stored = requireNotNull(cmd.receipt)
        return entityManager.find(ClassAttendanceReportVersionEntity::class.java, stored.attendanceId)?.toStored()
            ?: throw BizException(ErrorCode.ATTENDANCE_SOURCE_UNAVAILABLE)
    }

    override fun publishVersion(
        commandId: UUID,
        tenantId: Long,
        fingerprint: String,
        campusId: Long,
        clazzId: Long,
        month: YearMonth,
        expectedReportVersion: Long?,
        triggerType: ClassReportTriggerType,
        actorId: Long,
        actorName: String?,
        occurredAt: Instant,
        campusName: String,
        clazzDisplayName: String,
        termId: Long?,
        termName: String?,
        gradeLevel: String?,
        calendarDigest: String,
        sourceDigest: String,
        payload: ClassReportPayload,
    ): StoredClassReportVersion {
        val rootState = lockOrCreateRoot(tenantId, campusId, clazzId, month)
        val root = entityManager.find(ClassAttendanceReportEntity::class.java, rootState.reportId, LockModeType.PESSIMISTIC_WRITE)
        if (expectedReportVersion != null && root.latestVersion != expectedReportVersion) {
            throw BizException(ErrorCode.OPTIMISTIC_LOCK_CONFLICT)
        }
        val nextVersion = root.latestVersion + 1
        val versionId = ids.nextId()
        val versionEntity = ClassAttendanceReportVersionEntity().also {
            it.create(
                id = versionId, tenantId = tenantId, reportId = root.id, campusId = campusId, clazzId = clazzId,
                month = month, reportVersion = nextVersion, triggerType = triggerType, generatedBy = actorId,
                generatedByName = actorName, generatedAt = occurredAt, campusName = campusName,
                clazzDisplayName = clazzDisplayName, termId = termId, termName = termName, gradeLevel = gradeLevel,
                calendarDigest = calendarDigest, sourceDigest = sourceDigest, payload = payload,
            )
        }
        entityManager.persist(versionEntity)
        root.recordPublished(nextVersion, termId, gradeLevel, occurredAt, sourceDigest)
        val event = ClassAttendanceReportPublishedEvt(
            reportId = root.id, campusId = campusId, clazzId = clazzId, month = month.toString(),
            reportVersion = nextVersion, sourceDigest = sourceDigest, triggerType = triggerType,
            actorId = actorId, commandId = commandId, occurredAt = occurredAt,
        )
        outbox.record(listOf(event))
        entityManager.persist(AttendanceCommandEntity().also {
            it.create(commandId, tenantId, fingerprint, DayAttendanceWriteReceipt(versionId, nextVersion, event.eventId))
        })
        entityManager.flush()
        return versionEntity.toStored()
    }

    override fun markStaleIfPublished(
        campusId: Long,
        clazzId: Long,
        month: YearMonth,
        publishedDigest: String,
        currentDigest: String,
        triggerEventId: UUID,
        occurredAt: Instant,
    ): Boolean {
        val root = entityManager.createQuery(
            "select r from ClassAttendanceReportEntity r where r.campusId=:campus and r.clazzId=:clazz and r.month=:month",
            ClassAttendanceReportEntity::class.java,
        ).setParameter("campus", campusId).setParameter("clazz", clazzId).setParameter("month", month.toString())
            .setLockMode(LockModeType.PESSIMISTIC_WRITE).resultList.singleOrNull() ?: return false
        entityManager.refresh(root, LockModeType.PESSIMISTIC_WRITE)
        if (root.latestVersion <= 0 || root.lastSourceDigest != publishedDigest || publishedDigest == currentDigest) {
            return false
        }
        if (root.staleFlagged) return false
        root.markStale()
        outbox.record(
            listOf(
                ClassAttendanceReportStaleEvt(
                    reportId = root.id, campusId = campusId, clazzId = clazzId, month = month.toString(),
                    latestVersion = root.latestVersion, publishedSourceDigest = publishedDigest,
                    currentSourceDigest = currentDigest, triggerEventId = triggerEventId, occurredAt = occurredAt,
                ),
            ),
        )
        entityManager.flush()
        return true
    }

    override fun tryClaimScheduleRun(tenantId: Long, campusId: Long, clazzId: Long, month: YearMonth, at: Instant): Long? {
        val existing = entityManager.createQuery(
            "select s from ClassReportScheduleRunEntity s where s.campusId=:campus and s.clazzId=:clazz and s.month=:month",
            ClassReportScheduleRunEntity::class.java,
        ).setParameter("campus", campusId).setParameter("clazz", clazzId).setParameter("month", month.toString())
            .resultList.singleOrNull()
        if (existing != null) return null
        val runId = ids.nextId()
        entityManager.persist(ClassReportScheduleRunEntity().also {
            it.create(runId, tenantId, campusId, clazzId, month, at)
        })
        entityManager.flush()
        return runId
    }

    override fun finishScheduleRun(runId: Long, status: String, reportVersion: Long?, detail: String?, at: Instant) {
        val run = entityManager.find(ClassReportScheduleRunEntity::class.java, runId) ?: return
        run.finish(status, reportVersion, detail, at)
        entityManager.flush()
    }

    private fun ClassAttendanceReportEntity.toStored() = StoredClassReportRoot(
        reportId = id, campusId = campusId, clazzId = clazzId, month = YearMonth.parse(month),
        latestVersion = latestVersion, staleFlagged = staleFlagged, lastTermId = lastTermId,
        lastGradeLevel = lastGradeLevel, lastPublishedAt = lastPublishedAt, lastSourceDigest = lastSourceDigest,
        version = optVersion.toLong(),
    )

    private fun ClassAttendanceReportVersionEntity.toStored() = StoredClassReportVersion(
        versionId = id, reportId = reportId, campusId = campusId, clazzId = clazzId, month = YearMonth.parse(month),
        reportVersion = reportVersion, triggerType = triggerType, generatedBy = generatedBy,
        generatedByName = generatedByName, generatedAt = generatedAt, campusName = campusName,
        clazzDisplayName = clazzDisplayName, termId = termId, termName = termName, gradeLevel = gradeLevel,
        calendarDigest = calendarDigest, sourceDigest = sourceDigest, payload = requireNotNull(payload),
    )
}
