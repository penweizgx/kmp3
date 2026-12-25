package com.kmpc.attendance.infrastructure.persistence

import com.kmpc.attendance.application.port.*
import com.kmpc.attendance.domain.recognition.*
import com.kmpc.platform.domain.id.IdGenerator
import jakarta.persistence.EntityManager
import jakarta.persistence.LockModeType
import java.time.LocalDate
import java.time.YearMonth
import org.springframework.stereotype.Repository

@Repository
class JpaAttendanceStorage(private val entityManager: EntityManager, private val ids: IdGenerator) : AttendanceStorage {
    private val repository = JpaDayAttendanceRepository(entityManager)
    override fun currentDay(key: DayAttendanceKey): DayAttendance? = repository.findCurrentForUpdate(key)

    override fun currentDays(campusId: Long, studentId: Long, from: LocalDate, to: LocalDate): List<DayAttendance> = entityManager.createQuery(
        "select d from DayAttendanceEntity d where d.campusId=:campus and d.studentId=:student and d.attendanceDate between :from and :to",
        DayAttendanceEntity::class.java,
    ).setParameter("campus", campusId).setParameter("student", studentId).setParameter("from", from).setParameter("to", to)
        .setLockMode(LockModeType.PESSIMISTIC_READ).resultList.map { row ->
            entityManager.refresh(row, LockModeType.PESSIMISTIC_READ)
            row.toAggregate()
        }

    override fun days(campusId: Long, studentIds: Collection<Long>, from: LocalDate, to: LocalDate): List<AttendanceStoredDay> {
        if (studentIds.isEmpty()) return emptyList()
        return entityManager.createQuery(
            "select d, a from DayAttendanceEntity d join DayAttendanceAuditEntity a on a.id = d.lastEventId" +
                " where d.campusId = :campus and d.studentId in :students and d.attendanceDate between :from and :to",
            Array<Any>::class.java,
        ).setParameter("campus", campusId).setParameter("students", studentIds.distinct())
            .setParameter("from", from).setParameter("to", to).resultList.map { row ->
                val audit = row[1] as DayAttendanceAuditEntity
                AttendanceStoredDay((row[0] as DayAttendanceEntity).toAggregate(), audit.occurredAt, audit.eventPayload?.actorId, audit.eventPayload?.actorName)
            }
    }

    override fun lockMonth(campusId: Long, studentId: Long, month: YearMonth): AttendanceMonthLock {
        val probe = entityManager.createQuery(
            "select m from StudentAttendanceMonthEntity m where m.campusId=:campus and m.studentId=:student and m.month=:month",
            StudentAttendanceMonthEntity::class.java,
        ).setParameter("campus", campusId).setParameter("student", studentId).setParameter("month", month.toString())
            .resultList.singleOrNull()
        if (probe == null) {
            // 缺行时先无 gap 锁建锚点；冲突路径保留既有 ID、锁状态和版本。
            entityManager.createNativeQuery(
                "insert into t_attendance_student_month" +
                    " (id,campus_id,student_id,attendance_month,locked,archive_version,opt_created_at,opt_modified_at,opt_version,opt_deleted)" +
                    " values (:id,:campus,:student,:month,false,null,:now,:now,0,0) on duplicate key update id=id",
            ).setParameter("id", ids.nextId()).setParameter("campus", campusId).setParameter("student", studentId)
                .setParameter("month", month.toString()).setParameter("now", System.currentTimeMillis()).executeUpdate()
        }
        val current = entityManager.createQuery(
            "select m from StudentAttendanceMonthEntity m where m.campusId=:campus and m.studentId=:student and m.month=:month",
            StudentAttendanceMonthEntity::class.java,
        ).setParameter("campus", campusId).setParameter("student", studentId).setParameter("month", month.toString())
            .setLockMode(LockModeType.PESSIMISTIC_WRITE).singleResult
        entityManager.refresh(current, LockModeType.PESSIMISTIC_WRITE)
        return AttendanceMonthLock(current.locked, current.archiveVersion)
    }

    override fun monthLocks(campusId: Long, studentIds: Collection<Long>, month: YearMonth): Map<Long, AttendanceMonthLock> {
        if (studentIds.isEmpty()) return emptyMap()
        return entityManager.createQuery(
            "select m from StudentAttendanceMonthEntity m where m.campusId=:campus and m.studentId in :students and m.month=:month",
            StudentAttendanceMonthEntity::class.java,
        ).setParameter("campus", campusId).setParameter("students", studentIds.distinct()).setParameter("month", month.toString())
            .resultList.associate { it.studentId to AttendanceMonthLock(it.locked, it.archiveVersion) }
    }

    override fun auditPage(campusId: Long, studentId: Long, dates: Set<LocalDate>, offset: Int, size: Int, clazzId: Long?): AttendanceAuditPage {
        if (dates.isEmpty()) return AttendanceAuditPage(emptyList(), 0)
        val where = " where a.campus_id=:campus and a.student_id=:student and a.attendance_date in (:dates)" +
            if (clazzId == null) "" else " and json_unquote(json_extract(a.event_payload,'$.attribution.clazzId'))=:clazz"
        fun bind(query: jakarta.persistence.Query): jakarta.persistence.Query = query
            .setParameter("campus", campusId).setParameter("student", studentId).setParameter("dates", dates)
            .also { if (clazzId != null) it.setParameter("clazz", clazzId.toString()) }
        // 两条原生 SQL 均保留逻辑租户表名，由平台 SQL 路由；筛选先于 count 与分页。
        val total = (bind(entityManager.createNativeQuery("select count(*) from t_attendance_day_audit a$where")).singleResult as Number).toLong()
        val rows = bind(entityManager.createNativeQuery(
            "select a.* from t_attendance_day_audit a$where order by a.occurred_at desc, a.id desc", DayAttendanceAuditEntity::class.java,
        )).setFirstResult(offset).setMaxResults(size).resultList
        val items = rows.map { row -> (row as DayAttendanceAuditEntity).let { AttendanceAuditEntry(requireNotNull(it.eventPayload), it.savedVersion) } }
        return AttendanceAuditPage(items, total)
    }
}
