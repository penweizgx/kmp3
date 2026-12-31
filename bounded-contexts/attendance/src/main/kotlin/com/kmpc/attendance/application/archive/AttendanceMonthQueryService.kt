package com.kmpc.attendance.application.archive

import com.kmpc.attendance.application.port.AttendanceMonthLock
import com.kmpc.attendance.application.port.AttendanceStorage
import com.kmpc.attendance.application.query.*
import com.kmpc.attendance.domain.archive.ClassMonthStatus
import com.kmpc.attendance.domain.archive.UnlockRequestStatus
import com.kmpc.attendance.domain.archive.deriveClassMonthStatus
import com.kmpc.contracts.port.AttendanceEnrollmentEvent
import com.kmpc.contracts.port.AttendanceEnrollmentQueryPort
import com.kmpc.contracts.port.CalendarQueryPort
import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.security.AccountPrincipal
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import org.springframework.transaction.annotation.Transactional

data class MatrixStudentCellView(
    val date: LocalDate,
    val status: AttendanceDayStatus,
    val inClazz: Boolean,
    val attendanceDay: Boolean,
    val leaveType: String?,
    val events: List<String>,
)

data class MatrixEnrollmentEventView(
    val date: LocalDate,
    val type: String,
    val attendanceDay: Boolean,
)

data class MatrixPendingUnlockView(
    val requestId: Long,
    val targetArchiveVersion: Long,
    val reason: String,
    val requestedByName: String?,
    val requestedAt: Instant,
    val version: Long,
)

data class MatrixStudentRowView(
    val studentId: Long,
    val studentName: String?,
    val expectedDays: Int,
    val presentDays: Int,
    val leaveDays: Int,
    val pendingDays: Int,
    val unprocessedAbsenceDays: Int,
    val lock: AttendanceMonthLock,
    val pendingUnlock: MatrixPendingUnlockView?,
    val enrollmentEvents: List<MatrixEnrollmentEventView>,
    val cells: List<MatrixStudentCellView>,
    val actions: List<AttendanceActionView>,
)

data class ClassMonthMatrixView(
    val campusId: Long,
    val clazzId: Long,
    val clazzName: String,
    val month: YearMonth,
    val today: LocalDate,
    val status: ClassMonthStatus,
    val archivedCount: Int,
    val totalStudents: Int,
    val pendingUnlockCount: Int,
    val attendanceDates: List<LocalDate>,
    val calendarDays: List<AttendanceCalendarDayView>,
    val students: List<MatrixStudentRowView>,
)

data class UnlockRequestView(
    val requestId: Long,
    val campusId: Long,
    val studentId: Long,
    val studentName: String?,
    val month: YearMonth,
    val targetArchiveVersion: Long,
    val currentArchiveVersion: Long?,
    val currentLocked: Boolean,
    val status: UnlockRequestStatus,
    val reason: String,
    val requestedBy: Long,
    val requestedByName: String?,
    val requestedAt: Instant,
    val decidedBy: Long?,
    val decidedByName: String?,
    val decidedAt: Instant?,
    val decisionReason: String?,
    val version: Long,
    val actions: List<AttendanceActionView>,
)

data class UnlockRequestPageView(
    val items: List<UnlockRequestView>,
    val page: Int,
    val size: Int,
    val total: Long,
    val totalPages: Int,
)

@Transactional("tenantTransactionManager", readOnly = true)
open class AttendanceMonthQueryService(
    private val access: AttendanceAccessGuard,
    private val enrollment: AttendanceEnrollmentQueryPort,
    private val calendars: CalendarQueryPort,
    private val storage: AttendanceStorage,
    private val archives: AttendanceArchivePort,
) {
    open fun classMonthMatrix(
        principal: AccountPrincipal,
        campusId: Long,
        clazzId: Long,
        month: YearMonth,
    ): ClassMonthMatrixView {
        val scope = access.requireClass(principal, campusId, clazzId, AttendancePermissions.MONTH_READ)
        val monthStart = month.atDay(1)
        val monthEnd = month.atEndOfMonth()
        val calDays = calendars.monthView(campusId, month).sortedBy { it.date }
        if (calDays.size != month.lengthOfMonth()) throw BizException(ErrorCode.ATTENDANCE_SOURCE_UNAVAILABLE)
        val calViews = calDays.map { AttendanceCalendarDayView(it.date, it.type, it.remark, it.type.isAttendanceDay()) }
        val calByDate = calViews.associateBy { it.date }
        val attendanceDates = calViews.filter { it.attendanceDay }.map { it.date }
        val status = deriveClassMonthStatus(month, scope.today, attendanceDates)

        val memberships = enrollment.primaryMembershipsForClazz(clazzId, monthStart, monthEnd)
            .filter { it.campusId == campusId }
        val studentIds = memberships.map { it.studentId }.distinct().sorted()
        val byStudent = memberships.groupBy { it.studentId }
        val eventsByStudent = enrollment.enrollmentEventsForClazz(clazzId, monthStart, monthEnd)
            .groupBy { it.studentId }

        val storedFacts = storage.days(campusId, studentIds, monthStart, monthEnd)
            .associateBy { it.attendance.key.studentId to it.attendance.key.date }
        val leaveRecordIds = storedFacts.values.mapNotNull { it.attendance.current?.leave?.recordId }.distinct()
        val leaveTypes = archives.findLeaveTypesByRecordIds(leaveRecordIds)
        val locks = storage.monthLocks(campusId, studentIds, month)
        val pendingUnlocks = archives.findPendingUnlockRequests(campusId, studentIds, month)

        val granted = access.operationCapabilities(
            principal,
            campusId,
            AttendancePermissions.MONTH_READ,
            listOf(
                AttendancePermissions.MONTH_ARCHIVE,
                AttendancePermissions.MONTH_REQUEST_UNLOCK,
                AttendancePermissions.MONTH_DECIDE_UNLOCK,
                "attendance:student:read",
            ),
        )
        val isFuture = month > YearMonth.from(scope.today)
        val clazzName = scope.clazzes.single { it.clazzId == clazzId }.displayName

        val rows = studentIds.map { studentId ->
            val ranges = byStudent[studentId].orEmpty()
            val lock = locks[studentId] ?: AttendanceMonthLock(false, null)
            val pending = pendingUnlocks[studentId]
            val studentEvents = eventsByStudent[studentId].orEmpty()
                .map { MatrixEnrollmentEventView(it.date, it.type.name, calByDate[it.date]?.attendanceDay == true) }
            val eventsByDate = eventsByStudent[studentId].orEmpty().groupBy { it.date }

            var expectedDays = 0
            var presentDays = 0
            var leaveDays = 0
            var pendingDays = 0
            var absenceDays = 0

            val cells = attendanceDates.map { date ->
                val inClazz = ranges.any { date in it.effectiveFrom..it.effectiveTo }
                val events = eventsByDate[date].orEmpty().map { it.type.name }
                if (!inClazz) {
                    MatrixStudentCellView(date, AttendanceDayStatus.OUTSIDE_MEMBERSHIP, false, true, null, events)
                } else {
                    expectedDays++
                    val fact = storedFacts[studentId to date]?.attendance?.current
                    val dayStatus = when {
                        fact?.result != null -> AttendanceDayStatus.valueOf(fact.result.name)
                        date > scope.today -> AttendanceDayStatus.NOT_STARTED
                        date == scope.today -> AttendanceDayStatus.PENDING_SIGN_IN
                        else -> AttendanceDayStatus.UNHANDLED_ABSENCE
                    }
                    when (dayStatus) {
                        AttendanceDayStatus.PRESENT -> presentDays++
                        AttendanceDayStatus.ON_LEAVE -> leaveDays++
                        AttendanceDayStatus.PENDING_SIGN_IN -> pendingDays++
                        AttendanceDayStatus.UNHANDLED_ABSENCE -> absenceDays++
                        else -> Unit
                    }
                    MatrixStudentCellView(
                        date = date,
                        status = dayStatus,
                        inClazz = true,
                        attendanceDay = true,
                        leaveType = fact?.leave?.recordId?.let { leaveTypes[it] },
                        events = events,
                    )
                }
            }
            val actions = listOf(
                action(
                    "ARCHIVE",
                    when {
                        AttendancePermissions.MONTH_ARCHIVE !in granted -> "NO_PERMISSION"
                        isFuture -> "FUTURE_MONTH"
                        lock.locked -> "MONTH_LOCKED"
                        else -> null
                    },
                ),
                action(
                    "REQUEST_UNLOCK",
                    when {
                        AttendancePermissions.MONTH_REQUEST_UNLOCK !in granted -> "NO_PERMISSION"
                        !lock.locked -> "NOT_LOCKED"
                        pending != null -> "UNLOCK_PENDING"
                        else -> null
                    },
                ),
                action(
                    "VIEW_SNAPSHOT",
                    when {
                        "attendance:student:read" !in granted -> "NO_PERMISSION"
                        lock.archiveVersion == null -> "NO_SNAPSHOT"
                        else -> null
                    },
                ),
            )
            MatrixStudentRowView(
                studentId = studentId,
                studentName = ranges.firstOrNull()?.studentName,
                expectedDays = expectedDays,
                presentDays = presentDays,
                leaveDays = leaveDays,
                pendingDays = pendingDays,
                unprocessedAbsenceDays = absenceDays,
                lock = lock,
                pendingUnlock = pending?.let {
                    MatrixPendingUnlockView(it.requestId, it.targetArchiveVersion, it.reason, it.requestedByName, it.requestedAt, it.version)
                },
                enrollmentEvents = studentEvents,
                cells = cells,
                actions = actions,
            )
        }
        return ClassMonthMatrixView(
            campusId = campusId,
            clazzId = clazzId,
            clazzName = clazzName,
            month = month,
            today = scope.today,
            status = status,
            archivedCount = rows.count { it.lock.locked },
            totalStudents = rows.size,
            pendingUnlockCount = rows.count { it.pendingUnlock != null },
            attendanceDates = attendanceDates,
            calendarDays = calViews,
            students = rows,
        )
    }

    open fun listUnlockRequests(
        principal: AccountPrincipal,
        campusId: Long,
        clazzId: Long?,
        month: YearMonth?,
        studentId: Long?,
        status: UnlockRequestStatus?,
        page: Int,
        size: Int,
    ): UnlockRequestPageView {
        if (page < 1 || size !in 1..200) throw BizException(ErrorCode.PARAM_INVALID)
        val scope = access.requireOperation(principal, campusId, AttendancePermissions.MONTH_READ)
        val studentFilter: Set<Long>?
        val names = mutableMapOf<Long, String?>()
        if (clazzId != null) {
            if (scope.clazzes.none { it.clazzId == clazzId }) throw BizException(ErrorCode.ACCESS_DENIED)
            val from = month?.atDay(1) ?: LocalDate.of(1970, 1, 1)
            val to = month?.atEndOfMonth() ?: LocalDate.of(9999, 12, 31)
            val members = enrollment.primaryMembershipsForClazz(clazzId, from, to).filter { it.campusId == campusId }
            members.forEach { names.putIfAbsent(it.studentId, it.studentName) }
            val ids = members.map { it.studentId }.toSet()
            studentFilter = if (studentId != null) ids.intersect(setOf(studentId)) else ids
        } else if (scope.scope == AttendanceAccessScopeType.CLAZZ) {
            val from = month?.atDay(1) ?: LocalDate.of(1970, 1, 1)
            val to = month?.atEndOfMonth() ?: LocalDate.of(9999, 12, 31)
            val allowedIds = scope.clazzes.flatMap { clazz ->
                enrollment.primaryMembershipsForClazz(clazz.clazzId, from, to).filter { it.campusId == campusId }
            }
            allowedIds.forEach { names.putIfAbsent(it.studentId, it.studentName) }
            val set = allowedIds.map { it.studentId }.toSet()
            studentFilter = if (studentId != null) set.intersect(setOf(studentId)) else set
        } else {
            studentFilter = studentId?.let { setOf(it) }
        }
        val offset = ((page.toLong() - 1) * size).toInt()
        val (records, total) = archives.listUnlockRequests(campusId, studentFilter, month, status, offset, size)
        val canDecide = scope.scope == AttendanceAccessScopeType.CAMPUS &&
            AttendancePermissions.MONTH_DECIDE_UNLOCK in access.operationCapabilities(
                principal, campusId, AttendancePermissions.MONTH_READ, listOf(AttendancePermissions.MONTH_DECIDE_UNLOCK),
            )
        val items = records.map { rec ->
            val lock = storage.monthLocks(campusId, listOf(rec.studentId), rec.month)[rec.studentId] ?: AttendanceMonthLock(false, null)
            val name = names[rec.studentId] ?: enrollment.primaryMembershipsForStudent(
                rec.studentId, rec.month.atDay(1), rec.month.atEndOfMonth(),
            ).firstOrNull()?.studentName
            rec.toView(name, lock, canDecide)
        }
        return UnlockRequestPageView(items, page, size, total, ((total + size - 1) / size).toInt())
    }

    open fun getUnlockRequest(principal: AccountPrincipal, campusId: Long, requestId: Long): UnlockRequestView {
        val scope = access.requireOperation(principal, campusId, AttendancePermissions.MONTH_READ)
        val rec = archives.findUnlockRequest(campusId, requestId) ?: throw BizException(ErrorCode.ATTENDANCE_OBJECT_NOT_FOUND)
        access.requireStudentObject(principal, campusId, rec.studentId, AttendancePermissions.MONTH_READ, rec.month)
        val lock = storage.monthLocks(campusId, listOf(rec.studentId), rec.month)[rec.studentId] ?: AttendanceMonthLock(false, null)
        val name = enrollment.primaryMembershipsForStudent(rec.studentId, rec.month.atDay(1), rec.month.atEndOfMonth())
            .firstOrNull()?.studentName
        val canDecide = scope.scope == AttendanceAccessScopeType.CAMPUS &&
            AttendancePermissions.MONTH_DECIDE_UNLOCK in access.operationCapabilities(
                principal, campusId, AttendancePermissions.MONTH_READ, listOf(AttendancePermissions.MONTH_DECIDE_UNLOCK),
            )
        return rec.toView(name, lock, canDecide)
    }

    private fun UnlockRequestRecord.toView(name: String?, lock: AttendanceMonthLock, canDecide: Boolean): UnlockRequestView {
        val approveReason = when {
            !canDecide -> "NO_PERMISSION"
            status != UnlockRequestStatus.PENDING_REVIEW -> "ALREADY_DECIDED"
            !lock.locked || lock.archiveVersion != targetArchiveVersion -> "ARCHIVE_VERSION_CHANGED"
            else -> null
        }
        val rejectReason = when {
            !canDecide -> "NO_PERMISSION"
            status != UnlockRequestStatus.PENDING_REVIEW -> "ALREADY_DECIDED"
            else -> null
        }
        return UnlockRequestView(
            requestId = requestId,
            campusId = campusId,
            studentId = studentId,
            studentName = name,
            month = month,
            targetArchiveVersion = targetArchiveVersion,
            currentArchiveVersion = lock.archiveVersion,
            currentLocked = lock.locked,
            status = status,
            reason = reason,
            requestedBy = requestedBy,
            requestedByName = requestedByName,
            requestedAt = requestedAt,
            decidedBy = decidedBy,
            decidedByName = decidedByName,
            decidedAt = decidedAt,
            decisionReason = decisionReason,
            version = version,
            actions = listOf(action("APPROVE", approveReason), action("REJECT", rejectReason)),
        )
    }

    private fun action(name: String, reason: String?) = AttendanceActionView(name, reason == null, reason)
}
