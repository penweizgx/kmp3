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
        val (lockFrom, lockTo) = effectiveRange(input)
        access.requireStudentObject(principal, input.campusId, input.studentId, permission, YearMonth.from(lockFrom))
        calendars.prepareYears(monthsBetween(lockFrom, lockTo).map { it.year }.distinct())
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
        val (lockFrom, lockTo) = effectiveRange(input)
        val fullMonths = monthsBetween(lockFrom, lockTo)
        access.requireStudentObject(principal, input.campusId, input.studentId, permission, YearMonth.from(lockFrom))
        calendars.lockYears(fullMonths.map { it.year }.distinct().sorted())
        if (!enrollment.lockStudent(input.studentId)) fail(input, ErrorCode.ATTENDANCE_OBJECT_NOT_FOUND, "STUDENT_NOT_FOUND")
        // AT-04 / AT-39：待受理申请在月份归档后仍允许驳回，不触碰任何日认定或月锁。
        if (input.action == LeaveWriteAction.REJECT) {
            val row = applicationQueries.application(input.tenantId, input.campusId, requireNotNull(input.applicationId))
                ?: throw BizException(ErrorCode.ATTENDANCE_OBJECT_NOT_FOUND)
            if (row.version != input.expectedVersion) throw BizException(ErrorCode.OPTIMISTIC_LOCK_CONFLICT)
            val rejectMemberships = enrollment.currentPrimaryMemberships(input.studentId, input.fromDate, input.toDate)
                .filter { it.campusId == input.campusId }
            val rejectTarget = rejectMemberships.firstOrNull()
            if (rejectTarget != null) {
                access.requireStudentDay(principal, input.campusId, input.studentId, rejectTarget.clazzId, rejectTarget.effectiveFrom, permission)
            }
            val application = LeaveApplication.restore(
                row.applicationId, row.tenantId, row.campusId, row.studentId, row.fromDate, row.toDate, row.type,
                row.reason, row.sourceType, row.status, null, row.decidedBy, row.decisionReason, row.version,
            )
            application.reject(input.actorId, input.occurredAt, requireNotNull(input.reason), input.commandId)
            return LeaveCommitOutcome(application, emptyList(), emptyList())
        }
        val memberships = enrollment.currentPrimaryMemberships(input.studentId, lockFrom, lockTo)
            .filter { it.campusId == input.campusId }
            .sortedBy { it.effectiveFrom }
        if (memberships.isEmpty()) fail(input, ErrorCode.ATTENDANCE_DAY_NOT_ELIGIBLE, "OUTSIDE_MEMBERSHIP")
        // 锁定受影响的月根：SPLIT 仅检查拆点及之后的未归档目标段（AT-05 / AT-32）；ADJUST 检查新旧区间并集。
        val monthsToCheckLock = if (input.action == LeaveWriteAction.SPLIT) {
            monthsBetween(requireNotNull(input.splitDate), input.toDate)
        } else {
            fullMonths
        }
        val primaryClazzId = memberships.first().clazzId
        monthsToCheckLock.forEach { month ->
            if (storage.lockMonth(input.campusId, input.studentId, month).locked) {
                throw BizException(ErrorCode.ATTENDANCE_MONTH_LOCKED, data = AttendanceFailureDetail(
                    input.studentId, input.campusId, primaryClazzId, emptyList(), listOf(month.toString()),
                ))
            }
        }
        // 逐主班归属段核验对象权限，确保跨转班请假时所有受影响日期都有权操作。
        val authMemberships = if (input.action == LeaveWriteAction.SPLIT) {
            val splitDate = requireNotNull(input.splitDate)
            memberships.filter { it.effectiveTo >= splitDate }.ifEmpty { memberships }
        } else {
            memberships
        }
        authMemberships.forEach { m ->
            val checkDate = if (input.action == LeaveWriteAction.SPLIT) maxOf(m.effectiveFrom, requireNotNull(input.splitDate)) else m.effectiveFrom
            access.requireStudentDay(principal, input.campusId, input.studentId, m.clazzId, checkDate, permission)
        }
        return if (input.action in MAINTAINING) maintain(input, memberships, lockFrom, lockTo) else create(input, memberships)
    }

    /** 审批通过或直接登记：覆盖日空闲后新建记录与日认定；驳回已在上方独立处理。 */
    private fun create(input: LeaveWriteInput, memberships: List<AttendancePrimaryMembership>): LeaveCommitOutcome {
        val application = input.applicationId?.let { id ->
            val row = applicationQueries.application(input.tenantId, input.campusId, id)
                ?: throw BizException(ErrorCode.ATTENDANCE_OBJECT_NOT_FOUND)
            if (row.version != input.expectedVersion) throw BizException(ErrorCode.OPTIMISTIC_LOCK_CONFLICT)
            LeaveApplication.restore(
                row.applicationId, row.tenantId, row.campusId, row.studentId, row.fromDate, row.toDate, row.type,
                row.reason, row.sourceType, row.status, null, row.decidedBy, row.decisionReason, row.version,
            )
        }
        val dates = attendanceDays(input.campusId, memberships, input.fromDate, input.toDate)
        if (dates.isEmpty()) fail(input, ErrorCode.ATTENDANCE_DAY_NOT_ELIGIBLE, "NO_ATTENDANCE_DAY")
        val dayFacts = facts(input, input.fromDate, input.toDate)
        val blocked = dates.filter { dayFacts[it]?.current?.result != null }
        if (blocked.isNotEmpty()) throw conflict(input, membershipFor(memberships, blocked.first()), dayFacts, blocked)
        application?.approve(input.actorId, input.occurredAt, input.commandId)
        val record = EffectiveLeave.record(
            ids.nextId(), input.tenantId, input.campusId, input.studentId, input.type, input.sourceType,
            input.applicationId.takeIf { input.sourceType == LeaveSourceType.APPLICATION },
            input.fromDate, input.toDate, dates.map { EffectiveLeaveCoverage(it) },
        )
        val days = dates.map { date ->
            val m = membershipFor(memberships, date)
            val day = dayFacts[date] ?: newDay(input, m, date)
            day.applyLeave(context(input, m), DayAttendanceLeaveRef(record.id, input.applicationId), input.reason)
            day
        }
        return LeaveCommitOutcome(application, listOf(LeaveRecordWrite(record)), days)
    }

    /** 调整/销假/拆分/作废：刷新既有记录，按覆盖变化增量维护日认定。 */
    private fun maintain(
        input: LeaveWriteInput, memberships: List<AttendancePrimaryMembership>, lockFrom: LocalDate, lockTo: LocalDate,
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
        val writes = mutableListOf<LeaveRecordWrite>()
        val days = mutableListOf<DayAttendance>()
        val reason = requireNotNull(input.reason)
        val dayFacts = facts(input, lockFrom, lockTo)
        when (input.action) {
            LeaveWriteAction.ADJUST -> {
                val nextFrom = requireNotNull(input.nextFrom)
                val nextTo = requireNotNull(input.nextTo)
                val next = attendanceDays(input.campusId, memberships, nextFrom, nextTo)
                val own = covered.toSet()
                val outside = next.filter { it !in own && dayFacts[it]?.current?.result != null }
                if (outside.isNotEmpty()) throw conflict(input, membershipFor(memberships, outside.first()), dayFacts, outside)
                record.adjust(input.actorId, input.occurredAt, reason,
                    nextFrom, nextTo, next.map { EffectiveLeaveCoverage(it) }, input.commandId)
                writes += LeaveRecordWrite(record)
                sync(input, memberships, dayFacts, own, next.toSet(), recordId, daySink = days)
            }
            LeaveWriteAction.END -> {
                val returnDate = requireNotNull(input.returnDate)
                record.end(input.actorId, input.occurredAt, reason, returnDate, input.commandId)
                writes += LeaveRecordWrite(record)
                sync(input, memberships, dayFacts, covered.toSet(), covered.filter { it < returnDate }.toSet(), recordId, daySink = days)
            }
            LeaveWriteAction.SPLIT -> {
                val splitDate = requireNotNull(input.splitDate)
                val childDates = attendanceDays(input.campusId, memberships, splitDate, row.toDate)
                val own = covered.toSet()
                val outside = childDates.filter { it !in own && dayFacts[it]?.current?.result != null }
                if (outside.isNotEmpty()) throw conflict(input, membershipFor(memberships, outside.first()), dayFacts, outside)
                record.split(input.actorId, input.occurredAt, reason, splitDate, input.commandId)
                val child = EffectiveLeave.childOf(record, ids.nextId(), splitDate, row.toDate,
                    childDates.map { EffectiveLeaveCoverage(it) })
                writes += LeaveRecordWrite(record)
                writes += LeaveRecordWrite(child)
                // 原属父记录的拆点及之后日期：转移覆盖来源到子记录（修复此前误写 `- own` 导致未转移的缺陷）。
                (childDates.toSet() intersect own).sorted().forEach { date ->
                    val m = membershipFor(memberships, date)
                    val day = dayFacts[date] ?: newDay(input, m, date)
                    if (day.current?.leave?.recordId != recordId) throw conflict(input, m, dayFacts, listOf(date))
                    day.replaceLeave(context(input, m), recordId, DayAttendanceLeaveRef(child.id, input.applicationId), reason)
                    days += day
                }
                // 若拆点及之后存在新出现的应考勤日（如校历变更后），补写子记录请假认定。
                (childDates.toSet() - own).sorted().forEach { date ->
                    val m = membershipFor(memberships, date)
                    val day = dayFacts[date] ?: newDay(input, m, date)
                    if (day.current?.result != null) throw conflict(input, m, dayFacts, listOf(date))
                    day.applyLeave(context(input, m), DayAttendanceLeaveRef(child.id, input.applicationId), reason)
                    days += day
                }
            }
            LeaveWriteAction.VOID -> {
                record.void(input.actorId, input.occurredAt, reason, input.commandId)
                writes += LeaveRecordWrite(record)
                sync(input, memberships, dayFacts, covered.toSet(), emptySet(), recordId, daySink = days)
            }
            else -> throw BizException(ErrorCode.PARAM_INVALID)
        }
        val remaining = writes.flatMap { it.record.coverages.map { c -> c.date } }.toSet()
        return LeaveCommitOutcome(null, writes, days, (covered.toSet() - remaining).sorted())
    }

    /** 依覆盖变化重算日认定：新增 applyLeave、移除 clearLeave、保留原样。 */
    private fun sync(
        input: LeaveWriteInput, memberships: List<AttendancePrimaryMembership>,
        dayFacts: Map<LocalDate, DayAttendance>,
        before: Set<LocalDate>, after: Set<LocalDate>, recordId: Long, daySink: MutableList<DayAttendance>,
    ) {
        (after - before).sorted().forEach { date ->
            val m = membershipFor(memberships, date)
            val day = dayFacts[date] ?: newDay(input, m, date)
            if (day.current?.result != null) throw conflict(input, m, dayFacts, listOf(date))
            day.applyLeave(context(input, m), DayAttendanceLeaveRef(recordId, input.applicationId), input.reason)
            daySink += day
        }
        (before - after).sorted().forEach { date ->
            val day = dayFacts[date] ?: return@forEach
            if (day.current?.leave?.recordId != recordId) return@forEach
            val m = membershipForOrNull(memberships, date)
                ?: AttendancePrimaryMembership(day.attribution.membershipId, input.studentId, null,
                    day.attribution.clazzId, input.campusId, date, date, date, date)
            day.clearLeave(context(input, m), recordId, input.reason ?: "维护")
            daySink += day
        }
    }

    private fun effectiveRange(input: LeaveWriteInput): Pair<LocalDate, LocalDate> =
        if (input.action == LeaveWriteAction.ADJUST) {
            minOf(input.fromDate, requireNotNull(input.nextFrom)) to maxOf(input.toDate, requireNotNull(input.nextTo))
        } else {
            input.fromDate to input.toDate
        }

    private fun membershipFor(memberships: List<AttendancePrimaryMembership>, date: LocalDate): AttendancePrimaryMembership =
        membershipForOrNull(memberships, date)
            ?: throw BizException(ErrorCode.ATTENDANCE_DAY_NOT_ELIGIBLE)

    private fun membershipForOrNull(memberships: List<AttendancePrimaryMembership>, date: LocalDate): AttendancePrimaryMembership? =
        memberships.firstOrNull { date in it.effectiveFrom..it.effectiveTo }

    private fun facts(input: LeaveWriteInput, from: LocalDate, to: LocalDate): Map<LocalDate, DayAttendance> =
        storage.currentDays(input.campusId, input.studentId, from, to).associateBy { it.key.date }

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
        campusId: Long, memberships: List<AttendancePrimaryMembership>, from: LocalDate, to: LocalDate,
    ): List<LocalDate> = monthsBetween(from, to)
        .flatMap { month -> calendars.currentMonth(campusId, month).filter { it.type.isAttendanceDay() }.map { it.date } }
        .filter { date -> date in from..to && memberships.any { date in it.effectiveFrom..it.effectiveTo } }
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
