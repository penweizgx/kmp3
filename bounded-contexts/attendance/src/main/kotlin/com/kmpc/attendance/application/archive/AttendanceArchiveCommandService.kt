package com.kmpc.attendance.application.archive

import com.kmpc.attendance.application.command.AttendanceDateFailure
import com.kmpc.attendance.application.command.AttendanceFailureDetail
import com.kmpc.attendance.application.port.AttendanceStorage
import com.kmpc.attendance.application.port.AttendanceTransactions
import com.kmpc.attendance.application.query.AttendanceAccessGuard
import com.kmpc.attendance.application.query.AttendanceAccessScopeType
import com.kmpc.attendance.application.query.AttendancePermissions
import com.kmpc.contracts.port.AttendanceCalendarWritePort
import com.kmpc.contracts.port.AttendanceEnrollmentWritePort
import com.kmpc.contracts.port.ClazzQueryPort
import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.security.AccountPrincipal
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Clock
import java.time.YearMonth
import java.util.UUID
import org.springframework.dao.DataIntegrityViolationException

data class ArchiveStudentRequest(val campusId: Long, val commandId: UUID)
data class ArchiveBatchItemRequest(val studentId: Long, val commandId: UUID)
data class ArchiveBatchRequest(val campusId: Long, val items: List<ArchiveBatchItemRequest>)

data class CreateUnlockRequest(val campusId: Long, val archiveVersion: Long, val reason: String, val commandId: UUID)
data class BatchUnlockItemRequest(val studentId: Long, val archiveVersion: Long, val commandId: UUID)
data class BatchCreateUnlockRequest(val campusId: Long, val reason: String, val items: List<BatchUnlockItemRequest>)

data class DecideUnlockRequest(val campusId: Long, val expectedVersion: Long, val reason: String? = null, val commandId: UUID)

open class AttendanceArchiveCommandService(
    private val access: AttendanceAccessGuard,
    private val calendars: AttendanceCalendarWritePort,
    private val enrollment: AttendanceEnrollmentWritePort,
    private val clazzes: ClazzQueryPort,
    private val storage: AttendanceStorage,
    private val archives: AttendanceArchivePort,
    private val transactions: AttendanceTransactions,
    private val clock: Clock,
) {
    open fun archiveStudent(
        principal: AccountPrincipal,
        studentId: Long,
        month: YearMonth,
        request: ArchiveStudentRequest,
    ): ArchiveCommandReceipt {
        val campusId = request.campusId
        val tenantId = principal.tenantId ?: throw BizException(ErrorCode.ACCESS_DENIED)
        val scope = access.requireStudentObject(principal, campusId, studentId, AttendancePermissions.MONTH_ARCHIVE, month)
        if (month > YearMonth.from(scope.today)) {
            throw BizException(ErrorCode.ATTENDANCE_DAY_NOT_ELIGIBLE)
        }
        val fingerprint = CalendarDigest.sha256("archive:$tenantId:${principal.accountId}:$campusId:$studentId:$month")
        calendars.prepareYears(listOf(month.year))
        return transactions.independent {
            archives.replayArchive(request.commandId, tenantId, fingerprint)?.let { return@independent it }
            calendars.lockYears(listOf(month.year))
            if (!enrollment.lockStudent(studentId)) {
                throw BizException(ErrorCode.ATTENDANCE_OBJECT_NOT_FOUND)
            }
            val monthStart = month.atDay(1)
            val monthEnd = month.atEndOfMonth()
            val memberships = enrollment.currentPrimaryMemberships(studentId, monthStart, monthEnd)
                .filter { it.campusId == campusId }
                .sortedBy { it.effectiveFrom }
            if (memberships.isEmpty()) {
                throw BizException(ErrorCode.ATTENDANCE_DAY_NOT_ELIGIBLE)
            }
            // 验证调用者拥有该生当月在全部主班归属段上的归档权限（跨月连续转班/离校场景由校区管理员兜底）。
            memberships.forEach { m ->
                access.requireStudentDay(principal, campusId, studentId, m.clazzId, m.effectiveFrom, AttendancePermissions.MONTH_ARCHIVE)
            }
            val monthState = archives.lockOrCreateMonth(campusId, studentId, month)
            if (monthState.locked) {
                throw BizException(
                    ErrorCode.ATTENDANCE_MONTH_LOCKED,
                    data = AttendanceFailureDetail(studentId, campusId, memberships.first().clazzId, emptyList(), listOf(month.toString())),
                )
            }
            val calendarDays = calendars.currentMonth(campusId, month).sortedBy { it.date }
            if (calendarDays.size != month.lengthOfMonth()) {
                throw BizException(ErrorCode.ATTENDANCE_SOURCE_UNAVAILABLE)
            }
            val calendarByDate = calendarDays.associateBy { it.date }
            val currentFacts = storage.currentDays(campusId, studentId, monthStart, monthEnd).associateBy { it.key.date }
            val storedDays = storage.days(campusId, listOf(studentId), monthStart, monthEnd).associateBy { it.attendance.key.date }
            val clazzNames = clazzes.clazzBriefs(memberships.map { it.clazzId }.distinct()).associate { it.clazzId to it.displayName }

            val missingDates = mutableListOf<AttendanceDateFailure>()
            val leaveRecordIds = currentFacts.values.mapNotNull { it.current?.leave?.recordId }.distinct()
            val leaveTypes = archives.findLeaveTypesByRecordIds(leaveRecordIds)
            val dayItems = mutableListOf<AttendanceSnapshotDayItem>()

            for (m in memberships) {
                val clazzName = clazzNames[m.clazzId] ?: m.clazzId.toString()
                var d = m.effectiveFrom
                while (!d.isAfter(m.effectiveTo)) {
                    val cal = calendarByDate.getValue(d)
                    val isAtt = cal.type.isAttendanceDay()
                    val fact = currentFacts[d]
                    val stored = storedDays[d]
                    val result = fact?.current?.result
                    if (isAtt && result == null) {
                        val reason = when {
                            d > scope.today -> "NOT_STARTED"
                            d == scope.today -> "PENDING_SIGN_IN"
                            else -> "UNHANDLED_ABSENCE"
                        }
                        missingDates += AttendanceDateFailure(d, reason)
                    }
                    val leaveId = fact?.current?.leave?.recordId
                    dayItems += AttendanceSnapshotDayItem(
                        date = d,
                        attendanceDay = isAtt,
                        calendarDayType = cal.type.name,
                        clazzId = m.clazzId,
                        clazzName = clazzName,
                        membershipId = m.membershipId,
                        result = result?.name,
                        leaveRecordId = leaveId,
                        leaveType = leaveId?.let { leaveTypes[it] },
                        leaveApplicationId = fact?.current?.leave?.applicationId,
                        auditEventId = stored?.eventId?.toString(),
                        remark = fact?.current?.remark,
                        recognizedAt = stored?.occurredAt,
                        actorId = stored?.actorId,
                        actorName = stored?.actorName,
                    )
                    d = d.plusDays(1)
                }
            }
            if (missingDates.isNotEmpty()) {
                throw BizException(
                    ErrorCode.ATTENDANCE_ARCHIVE_INCOMPLETE,
                    data = AttendanceFailureDetail(studentId, campusId, memberships.last().clazzId, missingDates, listOf(month.toString())),
                )
            }
            val expectedDays = dayItems.count { it.attendanceDay }
            val presentDays = dayItems.count { it.attendanceDay && it.result == "PRESENT" }
            val leaveDays = dayItems.count { it.attendanceDay && it.result == "ON_LEAVE" }
            val rate = if (expectedDays == 0) null else BigDecimal(presentDays * 100).divide(BigDecimal(expectedDays), 2, RoundingMode.HALF_UP)
            val snapCalDays = calendarDays.map { AttendanceSnapshotCalendarDay(it.date, it.type.name, it.type.isAttendanceDay()) }
            val digest = CalendarDigest.of(snapCalDays)
            val payload = AttendanceSnapshotPayload(snapCalDays, expectedDays, presentDays, leaveDays, rate, dayItems.sortedBy { it.date })
            archives.saveArchive(
                commandId = request.commandId,
                tenantId = tenantId,
                fingerprint = fingerprint,
                campusId = campusId,
                studentId = studentId,
                month = month,
                clazzIds = memberships.map { it.clazzId },
                actorId = principal.accountId,
                actorName = principal.employeeName,
                occurredAt = clock.instant(),
                calendarDigest = digest,
                payload = payload,
            )
        }
    }

    open fun archiveBatch(
        principal: AccountPrincipal,
        clazzId: Long,
        month: YearMonth,
        request: ArchiveBatchRequest,
    ): ArchiveBatchResult {
        if (request.items.isEmpty() || request.items.size > 100) throw BizException(ErrorCode.PARAM_INVALID)
        if (request.items.map { it.studentId }.distinct().size != request.items.size) throw BizException(ErrorCode.PARAM_INVALID)
        if (request.items.map { it.commandId }.distinct().size != request.items.size) throw BizException(ErrorCode.PARAM_INVALID)
        access.requireClass(principal, request.campusId, clazzId, AttendancePermissions.MONTH_ARCHIVE)
        val results = request.items.map { item ->
            runItem(item.studentId) {
                archiveStudent(principal, item.studentId, month, ArchiveStudentRequest(request.campusId, item.commandId))
            }
        }
        val ok = results.count { it.code == 0 }
        return ArchiveBatchResult(ok, results.size - ok, results)
    }

    open fun requestUnlock(
        principal: AccountPrincipal,
        studentId: Long,
        month: YearMonth,
        request: CreateUnlockRequest,
    ): UnlockCommandReceipt {
        val reason = request.reason.trim()
        if (reason.isEmpty() || reason.length > 1000 || request.archiveVersion <= 0) {
            throw BizException(ErrorCode.PARAM_INVALID)
        }
        val tenantId = principal.tenantId ?: throw BizException(ErrorCode.ACCESS_DENIED)
        val campusId = request.campusId
        access.requireStudentObject(principal, campusId, studentId, AttendancePermissions.MONTH_REQUEST_UNLOCK, month)
        val fingerprint = CalendarDigest.sha256("unlock-req:$tenantId:${principal.accountId}:$campusId:$studentId:$month:${request.archiveVersion}:$reason")
        return transactions.independent {
            archives.replayUnlock(request.commandId, tenantId, fingerprint)?.let { return@independent it }
            if (!enrollment.lockStudent(studentId)) throw BizException(ErrorCode.ATTENDANCE_OBJECT_NOT_FOUND)
            val memberships = enrollment.currentPrimaryMemberships(studentId, month.atDay(1), month.atEndOfMonth())
                .filter { it.campusId == campusId }
            memberships.forEach { m ->
                access.requireStudentDay(principal, campusId, studentId, m.clazzId, m.effectiveFrom, AttendancePermissions.MONTH_REQUEST_UNLOCK)
            }
            val state = archives.lockOrCreateMonth(campusId, studentId, month)
            if (!state.locked || state.activeArchiveVersion != request.archiveVersion) {
                throw BizException(ErrorCode.ATTENDANCE_ARCHIVE_VERSION_CONFLICT)
            }
            try {
                archives.createUnlockRequest(
                    commandId = request.commandId,
                    tenantId = tenantId,
                    fingerprint = fingerprint,
                    campusId = campusId,
                    studentId = studentId,
                    month = month,
                    studentMonthId = state.studentMonthId,
                    targetArchiveVersion = request.archiveVersion,
                    reason = reason,
                    actorId = principal.accountId,
                    actorName = principal.employeeName,
                    occurredAt = clock.instant(),
                )
            } catch (_: DataIntegrityViolationException) {
                throw BizException(ErrorCode.ATTENDANCE_ARCHIVE_VERSION_CONFLICT)
            }
        }
    }

    open fun requestUnlockBatch(
        principal: AccountPrincipal,
        clazzId: Long,
        month: YearMonth,
        request: BatchCreateUnlockRequest,
    ): ArchiveBatchResult {
        if (request.reason.isBlank() || request.reason.length > 1000) throw BizException(ErrorCode.PARAM_INVALID)
        if (request.items.isEmpty() || request.items.size > 100) throw BizException(ErrorCode.PARAM_INVALID)
        if (request.items.map { it.studentId }.distinct().size != request.items.size) throw BizException(ErrorCode.PARAM_INVALID)
        if (request.items.map { it.commandId }.distinct().size != request.items.size) throw BizException(ErrorCode.PARAM_INVALID)
        access.requireClass(principal, request.campusId, clazzId, AttendancePermissions.MONTH_REQUEST_UNLOCK)
        val results = request.items.map { item ->
            runItem(item.studentId) {
                requestUnlock(
                    principal,
                    item.studentId,
                    month,
                    CreateUnlockRequest(request.campusId, item.archiveVersion, request.reason, item.commandId),
                )
            }
        }
        val ok = results.count { it.code == 0 }
        return ArchiveBatchResult(ok, results.size - ok, results)
    }

    open fun approveUnlock(principal: AccountPrincipal, requestId: Long, request: DecideUnlockRequest): UnlockCommandReceipt =
        decide(principal, requestId, approve = true, request = request)

    open fun rejectUnlock(principal: AccountPrincipal, requestId: Long, request: DecideUnlockRequest): UnlockCommandReceipt =
        decide(principal, requestId, approve = false, request = request)

    private fun decide(
        principal: AccountPrincipal,
        requestId: Long,
        approve: Boolean,
        request: DecideUnlockRequest,
    ): UnlockCommandReceipt {
        val reason = request.reason?.trim()?.takeIf { it.isNotEmpty() }
        if (!approve && reason == null) throw BizException(ErrorCode.PARAM_INVALID)
        if (reason != null && reason.length > 1000) throw BizException(ErrorCode.PARAM_INVALID)
        val tenantId = principal.tenantId ?: throw BizException(ErrorCode.ACCESS_DENIED)
        val scope = access.requireOperation(principal, request.campusId, AttendancePermissions.MONTH_DECIDE_UNLOCK)
        if (scope.scope != AttendanceAccessScopeType.CAMPUS) throw BizException(ErrorCode.ACCESS_DENIED)
        val fingerprint = CalendarDigest.sha256(
            "unlock-decide:$tenantId:${principal.accountId}:${request.campusId}:$requestId:$approve:${request.expectedVersion}:${reason.orEmpty()}",
        )
        return transactions.independent {
            archives.replayUnlock(request.commandId, tenantId, fingerprint)?.let { return@independent it }
            val existing = archives.findUnlockRequest(request.campusId, requestId)
                ?: throw BizException(ErrorCode.ATTENDANCE_OBJECT_NOT_FOUND)
            if (!enrollment.lockStudent(existing.studentId)) {
                throw BizException(ErrorCode.ATTENDANCE_OBJECT_NOT_FOUND)
            }
            archives.decideUnlockRequest(
                commandId = request.commandId,
                tenantId = tenantId,
                fingerprint = fingerprint,
                campusId = request.campusId,
                requestId = requestId,
                expectedVersion = request.expectedVersion,
                approve = approve,
                reason = reason,
                actorId = principal.accountId,
                actorName = principal.employeeName,
                occurredAt = clock.instant(),
            )
        }
    }

    private fun runItem(studentId: Long, block: () -> Any): ArchiveBatchItemResult = try {
        ArchiveBatchItemResult(studentId, 0, "ok", false, block())
    } catch (failure: BizException) {
        val data = if (failure.errorCode == ErrorCode.ACCESS_DENIED) null else failure.data
        ArchiveBatchItemResult(studentId, failure.errorCode.code, failure.message ?: failure.errorCode.msg, failure.errorCode == ErrorCode.ATTENDANCE_SOURCE_UNAVAILABLE, data)
    }
}
