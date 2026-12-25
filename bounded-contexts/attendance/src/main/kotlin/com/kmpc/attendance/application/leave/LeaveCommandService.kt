package com.kmpc.attendance.application.leave

import com.kmpc.attendance.application.command.AttendanceDateFailure
import com.kmpc.attendance.application.command.AttendanceFailureDetail
import com.kmpc.attendance.application.port.AttendanceStorage
import com.kmpc.attendance.application.port.AttendanceTransactions
import com.kmpc.attendance.application.query.AttendanceAccessGuard
import com.kmpc.attendance.application.query.AttendancePermissions
import com.kmpc.attendance.domain.leave.*
import com.kmpc.attendance.domain.recognition.*
import com.kmpc.contracts.port.AttendanceCalendarWritePort
import com.kmpc.contracts.port.AttendanceEnrollmentWritePort
import com.kmpc.contracts.port.AttendancePrimaryMembership
import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.security.AccountPrincipal
import com.kmpc.platform.domain.id.IdGenerator
import java.time.Clock
import java.time.LocalDate
import java.time.YearMonth
import java.util.UUID

data class DecideLeaveRequest(val campusId: Long, val expectedVersion: Long, val reason: String?, val commandId: UUID)
data class RegisterLeaveRequest(
    val campusId: Long, val studentId: Long, val fromDate: LocalDate, val toDate: LocalDate,
    val type: LeaveType, val reason: String, val commandId: UUID,
)
data class AdjustLeaveRequest(
    val campusId: Long, val expectedVersion: Long, val reason: String,
    val fromDate: LocalDate, val toDate: LocalDate, val commandId: UUID,
)
data class EndLeaveRequest(
    val campusId: Long, val expectedVersion: Long, val reason: String, val returnDate: LocalDate, val commandId: UUID,
)
data class SplitLeaveRequest(
    val campusId: Long, val expectedVersion: Long, val reason: String, val splitDate: LocalDate, val commandId: UUID,
)
data class VoidLeaveRequest(val campusId: Long, val expectedVersion: Long, val reason: String, val commandId: UUID)

/**
 * D3 写入应用服务：对象授权 → 校历锁（年份升序）→ 学籍锁 → 主班复核 → 学生月锁（月份升序）
 * → 命令指纹与版本 → 变化块 → 同事务提交。
 *
 * 覆盖日只取应考勤日与主班归属交集；已到校整单 `60004/ALREADY_PRESENT`，已有他源覆盖
 * `60004/ON_LEAVE`，已归档月 `60003`；维护只作用于生效中的记录，绝不静默覆盖。
 */
open class LeaveCommandService(
    private val access: AttendanceAccessGuard,
    private val calendars: AttendanceCalendarWritePort,
    private val enrollment: AttendanceEnrollmentWritePort,
    private val storage: AttendanceStorage,
    private val transactions: LeaveTransactionPort,
    private val independent: AttendanceTransactions,
    private val applicationQueries: LeaveQueryPort,
    private val ids: IdGenerator,
    private val clock: Clock,
) {

    open fun approve(principal: AccountPrincipal, applicationId: Long, request: DecideLeaveRequest): LeaveWriteReceipt =
        execute(principal, inputFor(principal, applicationId, LeaveWriteAction.APPROVE, request), AttendancePermissions.LEAVE_DECIDE)

    open fun reject(principal: AccountPrincipal, applicationId: Long, request: DecideLeaveRequest): LeaveWriteReceipt =
        execute(principal, inputFor(principal, applicationId, LeaveWriteAction.REJECT, request), AttendancePermissions.LEAVE_DECIDE)

    open fun register(principal: AccountPrincipal, request: RegisterLeaveRequest): LeaveWriteReceipt = execute(
        principal,
        base(principal, request.campusId, request.studentId, LeaveWriteAction.REGISTER, request.fromDate, request.toDate,
            request.type, LeaveSourceType.DIRECT, request.reason, request.commandId, expectedVersion = null),
        AttendancePermissions.LEAVE_MANAGE,
    )

    open fun adjust(principal: AccountPrincipal, recordId: Long, request: AdjustLeaveRequest): LeaveWriteReceipt {
        val row = effective(principal, request.campusId, recordId)
        return execute(principal, maintaining(principal, row, LeaveWriteAction.ADJUST, request.campusId,
            request.expectedVersion, request.reason, request.commandId,
            nextFrom = request.fromDate, nextTo = request.toDate), AttendancePermissions.LEAVE_MANAGE)
    }

    open fun end(principal: AccountPrincipal, recordId: Long, request: EndLeaveRequest): LeaveWriteReceipt {
        val row = effective(principal, request.campusId, recordId)
        return execute(principal, maintaining(principal, row, LeaveWriteAction.END, request.campusId,
            request.expectedVersion, request.reason, request.commandId, returnDate = request.returnDate),
            AttendancePermissions.LEAVE_MANAGE)
    }

    open fun split(principal: AccountPrincipal, recordId: Long, request: SplitLeaveRequest): LeaveWriteReceipt {
        val row = effective(principal, request.campusId, recordId)
        return execute(principal, maintaining(principal, row, LeaveWriteAction.SPLIT, request.campusId,
            request.expectedVersion, request.reason, request.commandId, splitDate = request.splitDate),
            AttendancePermissions.LEAVE_MANAGE)
    }

    open fun void(principal: AccountPrincipal, recordId: Long, request: VoidLeaveRequest): LeaveWriteReceipt {
        val row = effective(principal, request.campusId, recordId)
        return execute(principal, maintaining(principal, row, LeaveWriteAction.VOID, request.campusId,
            request.expectedVersion, request.reason, request.commandId), AttendancePermissions.LEAVE_MANAGE)
    }

    private fun inputFor(
        principal: AccountPrincipal, applicationId: Long, action: LeaveWriteAction, request: DecideLeaveRequest,
    ): LeaveWriteInput {
        access.requireOperation(principal, request.campusId, AttendancePermissions.LEAVE_DECIDE)
        val row = applicationQueries.application(principal.tenantId ?: denied(), request.campusId, applicationId)
            ?: throw BizException(ErrorCode.ATTENDANCE_OBJECT_NOT_FOUND)
        return base(principal, request.campusId, row.studentId, action, row.fromDate, row.toDate, row.type,
            LeaveSourceType.APPLICATION, request.reason, request.commandId, request.expectedVersion,
            applicationId = applicationId)
    }

    private fun base(
        principal: AccountPrincipal, campusId: Long, studentId: Long, action: LeaveWriteAction,
        from: LocalDate, to: LocalDate, type: LeaveType, sourceType: LeaveSourceType,
        reason: String?, commandId: UUID, expectedVersion: Long?, applicationId: Long? = null, recordId: Long? = null,
    ) = LeaveWriteInput(
        commandId = commandId, tenantId = principal.tenantId ?: denied(), actorId = principal.accountId,
        campusId = campusId, studentId = studentId, applicationId = applicationId, recordId = recordId, action = action,
        fromDate = from, toDate = to, type = type, sourceType = sourceType, expectedVersion = expectedVersion,
        reason = reason, actorName = principal.employeeName, occurredAt = clock.instant(),
    )

    /** 维护类输入必须一次性构造完成：`copy` 不会重跑 init 校验，先构造后补字段会被误拒。 */
    private fun maintaining(
        principal: AccountPrincipal, row: EffectiveLeaveRow, action: LeaveWriteAction,
        campusId: Long, expectedVersion: Long, reason: String, commandId: UUID,
        nextFrom: LocalDate? = null, nextTo: LocalDate? = null,
        returnDate: LocalDate? = null, splitDate: LocalDate? = null,
    ) = LeaveWriteInput(
        commandId = commandId, tenantId = principal.tenantId ?: denied(), actorId = principal.accountId,
        campusId = campusId, studentId = row.studentId, applicationId = row.sourceApplicationId, recordId = row.recordId,
        action = action, fromDate = row.fromDate, toDate = row.toDate, type = row.type, sourceType = row.sourceType,
        expectedVersion = expectedVersion, reason = reason, nextFrom = nextFrom, nextTo = nextTo,
        returnDate = returnDate, splitDate = splitDate, actorName = principal.employeeName, occurredAt = clock.instant(),
    )

    private fun effective(principal: AccountPrincipal, campusId: Long, recordId: Long): EffectiveLeaveRow {
        access.requireOperation(principal, campusId, AttendancePermissions.LEAVE_MANAGE)
        return applicationQueries.effectiveLeave(principal.tenantId ?: denied(), campusId, recordId)
            ?: throw BizException(ErrorCode.ATTENDANCE_OBJECT_NOT_FOUND)
    }

    private fun execute(principal: AccountPrincipal, input: LeaveWriteInput, permission: String): LeaveWriteReceipt {
        access.requireStudentObject(principal, input.campusId, input.studentId, permission, YearMonth.from(input.fromDate))
        calendars.prepareYears(monthsBetween(input.fromDate, input.toDate).map { it.year }.distinct())
        return independent.independent {
            try {
                transactions.commit(input) { applyChange(principal, input, permission) }
            } catch (failure: LeaveCommandInputConflict) {
                throw BizException(ErrorCode.ATTENDANCE_COMMAND_INPUT_CONFLICT)
            } catch (failure: LeaveRuleViolation) {
                throw BizException(ErrorCode.PARAM_INVALID, failure.message ?: ErrorCode.PARAM_INVALID.msg)
            } catch (failure: com.kmpc.attendance.application.command.AttendancePersistenceConflict) {
                throw BizException(ErrorCode.OPTIMISTIC_LOCK_CONFLICT)
            }
        }
    }

    /** 变化块：在提交器事务内执行，任何业务拒绝都抛出并整单回滚。 */
    private fun applyChange(principal: AccountPrincipal, input: LeaveWriteInput, permission: String): LeaveCommitOutcome {
        access.requireStudentObject(principal, input.campusId, input.studentId, permission, YearMonth.from(input.fromDate))
        val months = monthsBetween(input.fromDate, input.toDate)
        calendars.lockYears(months.map { it.year }.distinct().sorted())
        if (!enrollment.lockStudent(input.studentId)) fail(input, ErrorCode.ATTENDANCE_OBJECT_NOT_FOUND, "STUDENT_NOT_FOUND")
        val membership = enrollment.currentPrimaryMemberships(input.studentId, input.fromDate, input.toDate)
            .singleOrNull { it.campusId == input.campusId }
            ?: fail(input, ErrorCode.ATTENDANCE_DAY_NOT_ELIGIBLE, "OUTSIDE_MEMBERSHIP")
        access.requireStudentDay(principal, input.campusId, input.studentId, membership.clazzId, input.fromDate, permission)
        months.forEach { month ->
            if (storage.lockMonth(input.campusId, input.studentId, month).locked) {
                throw BizException(ErrorCode.ATTENDANCE_MONTH_LOCKED, data = AttendanceFailureDetail(
                    input.studentId, input.campusId, membership.clazzId, emptyList(), listOf(month.toString()),
                ))
            }
        }
        if (input.action == LeaveWriteAction.REJECT) {
            val row = applicationQueries.application(input.tenantId, input.campusId, requireNotNull(input.applicationId))
                ?: throw BizException(ErrorCode.ATTENDANCE_OBJECT_NOT_FOUND)
            if (row.version != input.expectedVersion) throw BizException(ErrorCode.OPTIMISTIC_LOCK_CONFLICT)
            val application = LeaveApplication.restore(
                row.applicationId, row.tenantId, row.campusId, row.studentId, row.fromDate, row.toDate, row.type,
                row.reason, row.sourceType, row.status, null, row.decidedBy, row.decisionReason, row.version,
            )
            application.reject(input.actorId, input.occurredAt, requireNotNull(input.reason), input.commandId)
            return LeaveCommitOutcome(application, emptyList(), emptyList())
        }
        return if (input.action in MAINTAINING) maintain(input, membership) else create(input, membership)
    }

    /** 审批通过或直接登记：覆盖日空闲后新建记录与日认定；驳回只改申请。 */
    private fun create(input: LeaveWriteInput, membership: AttendancePrimaryMembership): LeaveCommitOutcome {
        val application = input.applicationId?.let { id ->
            val row = applicationQueries.application(input.tenantId, input.campusId, id)
                ?: throw BizException(ErrorCode.ATTENDANCE_OBJECT_NOT_FOUND)
            if (row.version != input.expectedVersion) throw BizException(ErrorCode.OPTIMISTIC_LOCK_CONFLICT)
            LeaveApplication.restore(
                row.applicationId, row.tenantId, row.campusId, row.studentId, row.fromDate, row.toDate, row.type,
                row.reason, row.sourceType, row.status, null, row.decidedBy, row.decisionReason, row.version,
            )
        }
        val dates = attendanceDays(input.campusId, input.studentId, membership, input.fromDate, input.toDate)
        if (dates.isEmpty()) fail(input, ErrorCode.ATTENDANCE_DAY_NOT_ELIGIBLE, "NO_ATTENDANCE_DAY")
        val facts = facts(input)
        val blocked = dates.filter { facts[it]?.current?.result != null }
        if (blocked.isNotEmpty()) throw conflict(input, membership, facts, blocked)
        application?.approve(input.actorId, input.occurredAt, input.commandId)
        val record = EffectiveLeave.record(
            ids.nextId(), input.tenantId, input.campusId, input.studentId, input.type, input.sourceType,
            input.applicationId.takeIf { input.sourceType == LeaveSourceType.APPLICATION },
            input.fromDate, input.toDate, dates.map { EffectiveLeaveCoverage(it) },
        )
        val context = context(input, membership)
        val days = dates.map { date ->
            val day = facts[date] ?: newDay(input, membership, date)
            day.applyLeave(context, DayAttendanceLeaveRef(record.id, input.applicationId), input.reason)
            day
        }
        return LeaveCommitOutcome(application, listOf(LeaveRecordWrite(record)), days)
    }

    /** 调整/销假/拆分/作废：刷新既有记录，按覆盖变化增量维护日认定。 */
    private fun maintain(
        input: LeaveWriteInput, membership: AttendancePrimaryMembership,
    ): LeaveCommitOutcome {
        val recordId = requireNotNull(input.recordId)
        val row = applicationQueries.effectiveLeave(input.tenantId, input.campusId, recordId)
            ?: throw BizException(ErrorCode.ATTENDANCE_OBJECT_NOT_FOUND)
        if (row.version != input.expectedVersion) throw BizException(ErrorCode.OPTIMISTIC_LOCK_CONFLICT)
        if (row.status != EffectiveLeaveStatus.ACTIVE) throw BizException(ErrorCode.PARAM_INVALID, "只有生效中的请假可以维护")
        val covered = applicationQueries.coveredDates(listOf(recordId))[recordId].orEmpty()
        val record = EffectiveLeave.restore(
            row.recordId, row.tenantId, row.campusId, row.studentId, row.type, row.sourceType,
            row.sourceApplicationId, row.parentRecordId, row.fromDate, row.toDate,
            covered.map { EffectiveLeaveCoverage(it) }, row.status, row.endedOn, row.version,
        )
        val context = context(input, membership)
        val writes = mutableListOf<LeaveRecordWrite>()
        val days = mutableListOf<DayAttendance>()
        val reason = requireNotNull(input.reason)
        when (input.action) {
            LeaveWriteAction.ADJUST -> {
                val next = attendanceDays(input.campusId, input.studentId, membership,
                    requireNotNull(input.nextFrom), requireNotNull(input.nextTo))
                val own = covered.toSet()
                val outside = next.filter { it !in own && facts(input)[it]?.current?.result != null }
                if (outside.isNotEmpty()) throw conflict(input, membership, facts(input), outside)
                record.adjust(input.actorId, input.occurredAt, reason,
                    requireNotNull(input.nextFrom), requireNotNull(input.nextTo), next.map { EffectiveLeaveCoverage(it) }, input.commandId)
                writes += LeaveRecordWrite(record)
                sync(input, membership, context, own, next.toSet(), recordId, daySink = days)
            }
            LeaveWriteAction.END -> {
                val returnDate = requireNotNull(input.returnDate)
                record.end(input.actorId, input.occurredAt, reason, returnDate, input.commandId)
                writes += LeaveRecordWrite(record)
                sync(input, membership, context, covered.toSet(), covered.filter { it < returnDate }.toSet(), recordId, daySink = days)
            }
            LeaveWriteAction.SPLIT -> {
                val splitDate = requireNotNull(input.splitDate)
                val kept = covered.filter { it < splitDate }.toSet()
                val childDates = attendanceDays(input.campusId, input.studentId, membership, splitDate, row.toDate)
                val own = covered.toSet()
                val outside = childDates.filter { it !in own && facts(input)[it]?.current?.result != null }
                if (outside.isNotEmpty()) throw conflict(input, membership, facts(input), outside)
                record.split(input.actorId, input.occurredAt, reason, splitDate, input.commandId)
                val child = EffectiveLeave.childOf(record, ids.nextId(), splitDate, row.toDate,
                    childDates.map { EffectiveLeaveCoverage(it) })
                writes += LeaveRecordWrite(record)
                writes += LeaveRecordWrite(child)
                // 拆点及之后的日期原属父记录：只转移覆盖来源，不新建、不重复校验。
                val dayFacts = facts(input)
                (childDates.toSet() - own).sorted().forEach { date ->
                    val day = dayFacts[date] ?: newDay(input, membership, date)
                    if (day.current?.leave?.recordId != recordId) throw conflict(input, membership, dayFacts, listOf(date))
                    day.replaceLeave(context, recordId, DayAttendanceLeaveRef(child.id, input.applicationId), reason)
                    days += day
                }
            }
            LeaveWriteAction.VOID -> {
                record.void(input.actorId, input.occurredAt, reason, input.commandId)
                writes += LeaveRecordWrite(record)
                sync(input, membership, context, covered.toSet(), emptySet(), recordId, daySink = days)
            }
            else -> throw BizException(ErrorCode.PARAM_INVALID)
        }
        val remaining = writes.flatMap { it.record.coverages.map { c -> c.date } }.toSet()
        return LeaveCommitOutcome(null, writes, days, (covered.toSet() - remaining).sorted())
    }

    /** 依覆盖变化重算日认定：新增 applyLeave、移除 clearLeave、保留原样。 */
    private fun sync(
        input: LeaveWriteInput, membership: AttendancePrimaryMembership, context: DayAttendanceChangeContext,
        before: Set<LocalDate>, after: Set<LocalDate>, recordId: Long, daySink: MutableList<DayAttendance>,
    ) {
        val facts = facts(input)
        (after - before).sorted().forEach { date ->
            val day = facts[date] ?: newDay(input, membership, date)
            if (day.current?.result != null) throw conflict(input, membership, facts, listOf(date))
            day.applyLeave(context, DayAttendanceLeaveRef(recordId, input.applicationId), input.reason)
            daySink += day
        }
        (before - after).sorted().forEach { date ->
            val day = facts[date] ?: return@forEach
            if (day.current?.leave?.recordId != recordId) return@forEach
            day.clearLeave(context, recordId, input.reason ?: "维护")
            daySink += day
        }
    }

    private fun facts(input: LeaveWriteInput): Map<LocalDate, DayAttendance> =
        storage.currentDays(input.campusId, input.studentId, input.fromDate, input.toDate).associateBy { it.key.date }

    private fun conflict(
        input: LeaveWriteInput, membership: AttendancePrimaryMembership,
        facts: Map<LocalDate, DayAttendance>, dates: List<LocalDate>,
    ): BizException {
        val present = dates.filter { facts[it]?.current?.result == DayAttendanceResult.PRESENT }
        if (present.isNotEmpty()) return BizException(ErrorCode.ATTENDANCE_FACT_CONFLICT, data = AttendanceFailureDetail(
            input.studentId, input.campusId, membership.clazzId, present.map { AttendanceDateFailure(it, "ALREADY_PRESENT") },
        ))
        return BizException(ErrorCode.ATTENDANCE_FACT_CONFLICT, data = AttendanceFailureDetail(
            input.studentId, input.campusId, membership.clazzId, dates.map { AttendanceDateFailure(it, "ON_LEAVE") },
        ))
    }

    private fun attendanceDays(
        campusId: Long, studentId: Long, membership: AttendancePrimaryMembership, from: LocalDate, to: LocalDate,
    ): List<LocalDate> = monthsBetween(from, to)
        .flatMap { month -> calendars.currentMonth(campusId, month).filter { it.type.isAttendanceDay() }.map { it.date } }
        .filter { it in from..to && it in membership.effectiveFrom..membership.effectiveTo }
        .distinct().sorted()

    private fun newDay(input: LeaveWriteInput, membership: AttendancePrimaryMembership, date: LocalDate) =
        DayAttendance.start(ids.nextId(), input.tenantId, DayAttendanceKey(input.campusId, input.studentId, date),
            DayAttendanceAttribution(membership.clazzId, membership.membershipId))

    private fun context(input: LeaveWriteInput, membership: AttendancePrimaryMembership) = DayAttendanceChangeContext(
        DayAttendanceAttribution(membership.clazzId, membership.membershipId),
        input.actorId, input.commandId, input.occurredAt, input.applicationId, input.actorName,
    )

    private fun monthsBetween(from: LocalDate, to: LocalDate): List<YearMonth> =
        generateSequence(YearMonth.from(from)) { if (it < YearMonth.from(to)) it.plusMonths(1) else null }.toList()

    private fun fail(input: LeaveWriteInput, code: ErrorCode, reason: String): Nothing =
        throw BizException(code, data = AttendanceFailureDetail(
            input.studentId, input.campusId, null, listOf(AttendanceDateFailure(input.fromDate, reason)),
        ))

    private fun denied(): Nothing = throw BizException(ErrorCode.ACCESS_DENIED)

    private companion object {
        val MAINTAINING = setOf(LeaveWriteAction.ADJUST, LeaveWriteAction.END, LeaveWriteAction.SPLIT, LeaveWriteAction.VOID)
    }
}
