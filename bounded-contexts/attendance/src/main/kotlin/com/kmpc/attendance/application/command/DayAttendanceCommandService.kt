package com.kmpc.attendance.application.command

import com.kmpc.attendance.application.port.AttendanceStorage
import com.kmpc.attendance.application.port.AttendanceTransactions
import com.kmpc.attendance.application.query.AttendanceAccessGuard
import com.kmpc.attendance.domain.recognition.*
import com.kmpc.contracts.port.AttendanceCalendarWritePort
import com.kmpc.contracts.port.AttendanceEnrollmentWritePort
import com.kmpc.contracts.port.CampusTimeZoneQueryPort
import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.security.AccountPrincipal
import com.kmpc.platform.domain.id.IdGenerator
import java.time.Clock
import java.time.LocalDate
import java.time.YearMonth
import java.util.UUID

data class ChangeAttendanceRequest(
    val studentId: Long, val action: DayAttendanceAction, val expectedVersion: Long?,
    val remark: String?, val reason: String?, val commandId: UUID,
)
data class ChangeAttendanceReceipt(
    val studentId: Long, val campusId: Long, val clazzId: Long, val date: LocalDate,
    val attendanceId: Long, val version: Long, val eventId: UUID,
)
data class AttendanceBatchItem(val studentId: Long, val code: Int, val msg: String, val retryable: Boolean, val data: Any?)
data class AttendanceBatchResult(val succeededCount: Int, val failedCount: Int, val items: List<AttendanceBatchItem>)

class DayAttendanceCommandService(
    private val access: AttendanceAccessGuard,
    private val calendars: AttendanceCalendarWritePort,
    private val enrollment: AttendanceEnrollmentWritePort,
    private val storage: AttendanceStorage,
    private val commits: DayAttendanceTransactionPort,
    private val transactions: AttendanceTransactions,
    private val ids: IdGenerator,
    private val clock: Clock,
    private val zones: CampusTimeZoneQueryPort,
) {
    fun change(principal: AccountPrincipal, campusId: Long, clazzId: Long, date: LocalDate, request: ChangeAttendanceRequest): ChangeAttendanceReceipt =
        execute(principal, campusId, clazzId, date, request, "attendance:day:manage")

    fun batch(principal: AccountPrincipal, campusId: Long, clazzId: Long, date: LocalDate, requests: List<ChangeAttendanceRequest>): AttendanceBatchResult {
        if (requests.size !in 1..100 || requests.map { it.studentId }.distinct().size != requests.size ||
            requests.map { it.commandId }.distinct().size != requests.size) throw BizException(ErrorCode.PARAM_INVALID)
        requests.forEach(::validate)
        access.requireOperation(principal, campusId, "attendance:day:batch-manage")
        val results = requests.map { request ->
            try {
                AttendanceBatchItem(request.studentId, 0, "ok", false, execute(principal, campusId, clazzId, date, request, "attendance:day:batch-manage"))
            } catch (failure: BizException) {
                AttendanceBatchItem(request.studentId, failure.errorCode.code, failure.message,
                    failure.errorCode == ErrorCode.ATTENDANCE_SOURCE_UNAVAILABLE,
                    if (failure.errorCode == ErrorCode.ACCESS_DENIED) null else failure.data)
            }
        }
        val succeeded = results.count { it.code == 0 }
        return AttendanceBatchResult(succeeded, results.size - succeeded, results)
    }

    private fun execute(
        principal: AccountPrincipal, campusId: Long, clazzId: Long, date: LocalDate,
        request: ChangeAttendanceRequest, permission: String,
    ): ChangeAttendanceReceipt {
        validate(request)
        val tenant = principal.tenantId ?: throw BizException(ErrorCode.ACCESS_DENIED)
        val input = DayAttendanceWriteInput(request.commandId, tenant, principal.accountId,
            DayAttendanceKey(campusId, request.studentId, date), clazzId, request.action, request.expectedVersion, request.remark, request.reason)
        try {
            access.requireStudentObject(principal, campusId, request.studentId, permission, YearMonth.from(date))
            calendars.prepareYears(listOf(date.year))
            val receipt = transactions.independent {
                access.requireStudentObject(principal, campusId, request.studentId, permission, YearMonth.from(date))
                commits.replay(input)?.let { return@independent it }
                calendars.lockYears(listOf(date.year))
                if (!enrollment.lockStudent(request.studentId)) fail(ErrorCode.ATTENDANCE_OBJECT_NOT_FOUND, input, "STUDENT_NOT_FOUND")
                val currentMembership = enrollment.currentPrimaryMemberships(request.studentId, date, date)
                    .singleOrNull { it.campusId == campusId && it.clazzId == clazzId }
                    ?: fail(ErrorCode.ATTENDANCE_DAY_NOT_ELIGIBLE, input, "OUTSIDE_MEMBERSHIP")
                // 先重验对象权限，再允许命令存储返回历史成功回执。
                access.requireStudentDay(principal, campusId, request.studentId, clazzId, date, permission)
                val monthLock = storage.lockMonth(campusId, request.studentId, YearMonth.from(date))
                val instant = clock.instant()
                val today = LocalDate.ofInstant(instant, zones.zoneIdOf(campusId))
                commits.commit(input) {
                    if (monthLock.locked) fail(ErrorCode.ATTENDANCE_MONTH_LOCKED, input, "MONTH_LOCKED", months = listOf(YearMonth.from(date).toString()))
                    val day = calendars.currentMonth(campusId, YearMonth.from(date)).singleOrNull { it.date == date }
                        ?: fail(ErrorCode.ATTENDANCE_SOURCE_UNAVAILABLE, input, "CALENDAR_INCOMPLETE")
                    if (!day.type.isAttendanceDay()) fail(ErrorCode.ATTENDANCE_DAY_NOT_ELIGIBLE, input, "NON_ATTENDANCE_DAY")
                    if (date > today || request.action == DayAttendanceAction.SIGN_IN && date != today ||
                        request.action == DayAttendanceAction.SUPPLEMENT && date >= today) {
                        fail(ErrorCode.ATTENDANCE_DAY_NOT_ELIGIBLE, input, "ACTION_DATE_MISMATCH")
                    }
                    val existing = storage.currentDay(input.key)
                    if (existing?.version != request.expectedVersion) fail(ErrorCode.OPTIMISTIC_LOCK_CONFLICT, input, "VERSION_CHANGED", existing?.version)
                    if (existing?.current?.result == DayAttendanceResult.ON_LEAVE) fail(ErrorCode.ATTENDANCE_FACT_CONFLICT, input, "ON_LEAVE", existing.version)
                    val aggregate = existing ?: DayAttendance.start(ids.nextId(), input.tenantId, input.key,
                        DayAttendanceAttribution(clazzId, currentMembership.membershipId))
                    val context = DayAttendanceChangeContext(DayAttendanceAttribution(clazzId, currentMembership.membershipId),
                        principal.accountId, request.commandId, instant, actorName = principal.employeeName)
                    when (request.action) {
                        DayAttendanceAction.SIGN_IN -> aggregate.signIn(context, request.remark)
                        DayAttendanceAction.SUPPLEMENT -> aggregate.supplement(context, request.remark, request.reason)
                        DayAttendanceAction.CANCEL -> aggregate.cancel(context, request.reason)
                        DayAttendanceAction.CORRECT -> aggregate.correct(context, request.remark, requireNotNull(request.reason))
                        else -> throw BizException(ErrorCode.PARAM_INVALID)
                    }
                    aggregate
                }
            }
            return ChangeAttendanceReceipt(request.studentId, campusId, clazzId, date, receipt.attendanceId, receipt.version, receipt.eventId)
        } catch (failure: AttendanceCommandInputConflict) {
            fail(ErrorCode.ATTENDANCE_COMMAND_INPUT_CONFLICT, input, "COMMAND_INPUT_CHANGED")
        } catch (failure: AttendancePersistenceConflict) {
            fail(ErrorCode.OPTIMISTIC_LOCK_CONFLICT, input, "VERSION_CHANGED")
        } catch (failure: DayAttendanceRuleViolation) {
            fail(ErrorCode.ATTENDANCE_FACT_CONFLICT, input, when (failure.violation) {
                DayAttendanceViolation.PRESENT_ALREADY_RECORDED -> "ALREADY_PRESENT"
                DayAttendanceViolation.PRESENT_NOT_RECORDED -> "NO_PRESENT"
                else -> failure.violation.name
            })
        } catch (failure: org.springframework.dao.ConcurrencyFailureException) {
            fail(ErrorCode.OPTIMISTIC_LOCK_CONFLICT, input, "VERSION_CHANGED")
        } catch (failure: com.kmpc.contracts.port.AttendanceSourceUnavailableException) {
            fail(ErrorCode.ATTENDANCE_SOURCE_UNAVAILABLE, input, failure.reasonCode)
        } catch (failure: org.springframework.dao.DataAccessResourceFailureException) {
            fail(ErrorCode.ATTENDANCE_SOURCE_UNAVAILABLE, input, "DEPENDENCY_UNAVAILABLE")
        }
    }

    private fun validate(request: ChangeAttendanceRequest) {
        if (request.studentId <= 0 || request.action !in setOf(DayAttendanceAction.SIGN_IN, DayAttendanceAction.CANCEL,
                DayAttendanceAction.SUPPLEMENT, DayAttendanceAction.CORRECT) ||
            (request.remark?.length ?: 0) > 1000 || (request.reason?.length ?: 0) > 1000 ||
            request.action != DayAttendanceAction.SIGN_IN && request.reason.isNullOrBlank() ||
            request.action == DayAttendanceAction.CANCEL && request.remark != null ||
            request.action == DayAttendanceAction.SIGN_IN && request.reason != null ||
            request.action in setOf(DayAttendanceAction.CANCEL, DayAttendanceAction.CORRECT) && request.expectedVersion == null ||
            request.expectedVersion != null && request.expectedVersion < 0) throw BizException(ErrorCode.PARAM_INVALID)
    }

    private fun fail(code: ErrorCode, input: DayAttendanceWriteInput, reason: String, version: Long? = null, months: List<String> = emptyList()): Nothing =
        attendanceFailure(code, input.key.campusId, input.key.studentId, input.clazzId, input.key.date, reason, version, months)
}
