package com.kmpc.attendance.application.report

import com.kmpc.attendance.application.archive.AttendanceSnapshotCalendarDay
import com.kmpc.attendance.application.archive.CalendarDigest
import com.kmpc.attendance.application.archive.StoredStudentSnapshot
import com.kmpc.attendance.application.query.AttendanceActionView
import com.kmpc.attendance.domain.report.ClassReportStatus
import com.kmpc.attendance.domain.report.ClassReportTriggerType
import com.kmpc.contracts.port.AttendancePrimaryMembership
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.util.UUID

/** 冻结进报表版本的逐日格子（同时服务页内详情与 A4 打印/PNG 导出）。 */
data class ClassReportStudentDay(
    val date: LocalDate,
    val attendanceDay: Boolean,
    val inClazz: Boolean,
    val status: String, // PRESENT | ON_LEAVE | OUTSIDE_MEMBERSHIP | NON_ATTENDANCE_DAY
    val leaveType: String? = null,
)

data class ClassReportStudentRow(
    val studentId: Long,
    val studentName: String,
    val archiveVersion: Long,
    val requiredDays: Int,
    val presentDays: Int,
    val leaveDays: Int,
    val attendanceRate: BigDecimal?,
    val days: List<ClassReportStudentDay>,
)

data class ClassReportTotals(
    val requiredDays: Int,
    val presentDays: Int,
    val leaveDays: Int,
)

data class ClassReportPayload(
    val calendarDays: List<AttendanceSnapshotCalendarDay>,
    val attendanceDates: List<LocalDate>,
    val studentCount: Int,
    val totals: ClassReportTotals,
    val attendanceRate: BigDecimal?,
    val students: List<ClassReportStudentRow>,
)

data class StoredClassReportRoot(
    val reportId: Long,
    val campusId: Long,
    val clazzId: Long,
    val month: YearMonth,
    val latestVersion: Long,
    val staleFlagged: Boolean,
    val lastTermId: Long?,
    val lastGradeLevel: String?,
    val lastPublishedAt: Instant?,
    val lastSourceDigest: String?,
    val version: Long,
)

data class StoredClassReportVersion(
    val versionId: Long,
    val reportId: Long,
    val campusId: Long,
    val clazzId: Long,
    val month: YearMonth,
    val reportVersion: Long,
    val triggerType: ClassReportTriggerType,
    val generatedBy: Long,
    val generatedByName: String?,
    val generatedAt: Instant,
    val campusName: String,
    val clazzDisplayName: String,
    val termId: Long?,
    val termName: String?,
    val gradeLevel: String?,
    val calendarDigest: String,
    val sourceDigest: String,
    val payload: ClassReportPayload,
)

data class ClassReportSummaryItemView(
    val campusId: Long,
    val clazzId: Long,
    val clazzDisplayName: String,
    val month: YearMonth,
    val termId: Long?,
    val termName: String?,
    val gradeLevel: String?,
    val status: ClassReportStatus,
    val printable: Boolean,
    val latestVersion: Long?,
    val generatedAt: Instant?,
    val generatedByName: String?,
    val studentCount: Int?,
    val requiredDays: Int?,
    val presentDays: Int?,
    val leaveDays: Int?,
    val attendanceRate: BigDecimal?,
)

data class ClassReportPageView(
    val items: List<ClassReportSummaryItemView>,
    val page: Int,
    val size: Int,
    val total: Long,
    val totalPages: Int,
)

data class ClassReportDetailView(
    val campusId: Long,
    val campusName: String,
    val clazzId: Long,
    val clazzDisplayName: String,
    val month: YearMonth,
    val termId: Long?,
    val termName: String?,
    val gradeLevel: String?,
    val status: ClassReportStatus,
    val printable: Boolean,
    val reportVersion: Long?,
    val triggerType: ClassReportTriggerType?,
    val generatedAt: Instant?,
    val generatedBy: Long?,
    val generatedByName: String?,
    val calendarDigest: String?,
    val sourceDigest: String?,
    val payload: ClassReportPayload?,
    val actions: List<AttendanceActionView>,
)

data class ReportMissingStudent(
    val studentId: Long,
    val studentName: String?,
    val reasonCode: String, // NOT_ARCHIVED | MISSING_FACTS
    val dates: List<LocalDate>,
)

data class ReportPrerequisiteDetail(
    val campusId: Long,
    val clazzId: Long,
    val month: String,
    val reasonCode: String, // NO_PRIMARY_MEMBERSHIPS | MISSING_ARCHIVES_OR_FACTS
    val missingStudents: List<ReportMissingStudent>,
)

data class GenerateClassReportRequest(
    val campusId: Long,
    val commandId: UUID,
    val expectedReportVersion: Long? = null,
)

interface ClassReportStoragePort {
    fun findRoot(campusId: Long, clazzId: Long, month: YearMonth): StoredClassReportRoot?
    fun lockOrCreateRoot(tenantId: Long, campusId: Long, clazzId: Long, month: YearMonth): StoredClassReportRoot
    fun findLatestVersion(reportId: Long, version: Long): StoredClassReportVersion?
    fun findPublishedRootsByClazz(campusId: Long, clazzId: Long, month: YearMonth): StoredClassReportRoot?
    fun listPublishedRoots(
        campusId: Long,
        allowedClazzIds: Set<Long>?,
        clazzId: Long?,
        month: YearMonth?,
        gradeLevel: String?,
        termId: Long?,
    ): List<StoredClassReportRoot>

    fun publishVersion(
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
    ): StoredClassReportVersion

    fun replayGenerate(commandId: UUID, tenantId: Long, fingerprint: String): StoredClassReportVersion?
    fun markStaleIfPublished(
        campusId: Long,
        clazzId: Long,
        month: YearMonth,
        publishedDigest: String,
        currentDigest: String,
        triggerEventId: UUID,
        occurredAt: Instant,
    ): Boolean

    fun tryClaimScheduleRun(tenantId: Long, campusId: Long, clazzId: Long, month: YearMonth, at: Instant): Long?
    fun finishScheduleRun(runId: Long, status: String, reportVersion: Long?, detail: String?, at: Instant)
}

/** 规范化计算班月报表的来源摘要（用于发布并发校验与读时同步核对）。 */
object ClassReportSourceCalculator {
    fun digest(
        calendarDays: List<AttendanceSnapshotCalendarDay>,
        participatingMemberships: Map<Long, List<AttendancePrimaryMembership>>,
        snapshotsByStudent: Map<Long, StoredStudentSnapshot>,
    ): String {
        val calPart = calendarDays.sortedBy { it.date }
            .joinToString(",") { "${it.date}:${it.dayType}:${if (it.attendanceDay) "1" else "0"}" }
        val attendanceDates = calendarDays.filter { it.attendanceDay }.map { it.date }.toSet()
        val stuPart = participatingMemberships.keys.sorted().joinToString(";") { studentId ->
            val ranges = participatingMemberships[studentId].orEmpty().sortedBy { it.effectiveFrom }
            val requiredDates = attendanceDates.filter { d -> ranges.any { d in it.effectiveFrom..it.effectiveTo } }.sorted()
            val snap = snapshotsByStudent[studentId]
            val factsByDate = snap?.payload?.days?.associateBy { it.date }.orEmpty()
            val factPart = requiredDates.joinToString(",") { d ->
                val f = factsByDate[d]
                "${d}=${f?.result ?: "MISSING"}:${f?.leaveType ?: ""}:${f?.leaveRecordId ?: ""}"
            }
            "$studentId@${snap?.archiveVersion ?: "NONE"}[$factPart]"
        }
        return CalendarDigest.sha256("rpt-src-v1|cal=$calPart|stu=$stuPart")
    }
}
