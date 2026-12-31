package com.kmpc.attendance.application.query

import com.kmpc.attendance.application.port.*
import com.kmpc.contracts.port.AttendanceEnrollmentQueryPort
import com.kmpc.contracts.port.CalendarQueryPort
import com.kmpc.contracts.port.ClazzQueryPort
import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.security.AccountPrincipal
import com.kmpc.contracts.vo.CalendarDay
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.time.YearMonth
import java.time.temporal.ChronoUnit
import org.springframework.transaction.annotation.Transactional

@Transactional("tenantTransactionManager", readOnly = true)
open class AttendanceQueryService(
    private val access: AttendanceAccessGuard,
    private val enrollment: AttendanceEnrollmentQueryPort,
    private val calendars: CalendarQueryPort,
    private val clazzes: ClazzQueryPort,
    private val storage: AttendanceStorage,
    private val archives: com.kmpc.attendance.application.archive.AttendanceArchivePort? = null,
) {
    open fun todayOverview(principal: AccountPrincipal, campusId: Long?): AttendanceTodayOverview {
        val scope = access.accessScope(principal, campusId)
        val dayPermission = "attendance:day:read"
        if (dayPermission !in access.operationCapabilities(
                principal, scope.campusId, AttendancePermissions.SCOPE_READ, listOf(dayPermission),
            )) throw BizException(ErrorCode.ACCESS_DENIED)
        val today = scope.today
        val day = calendar(scope.campusId, YearMonth.from(today)).getValue(today)
        val membersByClazz = scope.clazzes.filterNot { it.closed }.associateWith { clazz ->
            enrollment.primaryMembershipsForClazz(clazz.clazzId, today, today).also { members ->
                check(members.all { it.clazzId == clazz.clazzId && it.campusId == scope.campusId })
            }.map { it.studentId }
        }
        val studentIds = membersByClazz.values.flatten()
        if (studentIds.size != studentIds.toSet().size) throw BizException(ErrorCode.ATTENDANCE_SOURCE_UNAVAILABLE)
        val facts = studentIds.chunked(500).flatMap { storage.days(scope.campusId, it, today, today) }
            .associateBy { it.attendance.key.studentId }
        val classes = membersByClazz.map { (clazz, ids) ->
            val statuses = ids.map { id -> status(today, today, day, facts[id]?.let(AttendanceRecognitionView::from)) }
            AttendanceTodayClazz(clazz.clazzId, clazz.displayName, ids.size, rosterSummary(day, statuses))
        }
        return AttendanceTodayOverview(scope.campusId, today, scope.scope, dayView(day), classes)
    }

    open fun daily(principal: AccountPrincipal, campusId: Long, clazzId: Long, date: LocalDate): AttendanceDailyRosterView {
        val scope = access.requireClass(principal, campusId, clazzId, "attendance:day:read")
        val calendar = calendar(campusId, YearMonth.from(date)).getValue(date)
        val members = enrollment.primaryMembershipsForClazz(clazzId, date, date).sortedBy { it.studentId }
        val ids = members.map { it.studentId }.distinct()
        val facts = storage.days(campusId, ids, date, date).associateBy { it.attendance.key.studentId }
        val locks = storage.monthLocks(campusId, ids, YearMonth.from(date))
        val permissions = permissions(principal, campusId, "attendance:day:read")
        val clazzName = scope.clazzes.single { it.clazzId == clazzId }.displayName
        val items = members.distinctBy { it.studentId }.map { member ->
            val fact = facts[member.studentId]?.let(AttendanceRecognitionView::from)
            val lock = locks[member.studentId] ?: AttendanceMonthLock(false, null)
            AttendanceRosterItem(member.studentId, member.studentName, clazzId, clazzName,
                status(date, scope.today, calendar, fact), fact, lock, actions(date, scope.today, calendar, fact, lock, permissions))
        }
        return AttendanceDailyRosterView(campusId, clazzId, date, scope.today, dayView(calendar), rosterSummary(calendar, items.map { it.status }), items)
    }

    open fun studentMonth(
        principal: AccountPrincipal, campusId: Long, studentId: Long, month: YearMonth, clazzId: Long?, archiveVersion: Long?,
    ): AttendanceStudentMonthView {
        val scope = access.requireStudentObject(principal, campusId, studentId, "attendance:student:read", month)
        val memberships = access.authorizedMemberships(principal, campusId, studentId, month, "attendance:student:read")
        val lock = storage.monthLocks(campusId, listOf(studentId), month)[studentId] ?: AttendanceMonthLock(false, null)
        val versionViews = archives?.listVersionSummaries(campusId, studentId, month, lock.archiveVersion).orEmpty().map {
            AttendanceArchiveVersionView(it.archiveVersion, it.active, it.archivedBy, it.archivedByName, it.archivedAt, it.calendarDigest)
        }
        val names = clazzes.clazzBriefs(memberships.map { it.clazzId }.distinct()).associate { it.clazzId to it.displayName }
        if (archiveVersion != null) {
            val archivePort = archives ?: throw BizException(ErrorCode.CAPABILITY_NOT_OPEN)
            val snapshot = archivePort.findSnapshot(campusId, studentId, month, archiveVersion)
                ?: throw BizException(ErrorCode.ATTENDANCE_OBJECT_NOT_FOUND)
            val allowedClazzIds = memberships.map { it.clazzId }.toSet()
            val allowedDays = snapshot.payload.days.filter { day ->
                scope.scope == AttendanceAccessScopeType.CAMPUS ||
                    (day.clazzId in allowedClazzIds && memberships.any { it.clazzId == day.clazzId && day.date in it.effectiveFrom..it.effectiveTo })
            }.sortedBy { it.date }
            val snapNames = names + allowedDays.associate { it.clazzId to it.clazzName }
            val dayViews = allowedDays.map { d ->
                val dayStatus = when {
                    !d.attendanceDay -> AttendanceDayStatus.NON_ATTENDANCE_DAY
                    d.result != null -> AttendanceDayStatus.valueOf(d.result)
                    else -> AttendanceDayStatus.UNHANDLED_ABSENCE
                }
                val recognition = d.result?.let { r ->
                    AttendanceRecognitionView(
                        attendanceId = 0L, version = snapshot.archiveVersion,
                        result = com.kmpc.attendance.domain.recognition.DayAttendanceResult.valueOf(r),
                        remark = d.remark, leaveRecordId = d.leaveRecordId, leaveApplicationId = d.leaveApplicationId,
                        recognizedAt = d.recognizedAt, actorId = d.actorId, actorName = d.actorName,
                    )
                }
                AttendanceStudentDayView(
                    date = d.date, clazzId = d.clazzId, clazzName = snapNames[d.clazzId] ?: d.clazzName,
                    calendarDay = AttendanceCalendarDayView(d.date, com.kmpc.contracts.vo.DayType.valueOf(d.calendarDayType), null, d.attendanceDay),
                    status = dayStatus, recognition = recognition, monthLock = AttendanceMonthLock(true, snapshot.archiveVersion),
                    actions = emptyList(),
                )
            }
            val expected = dayViews.count { it.calendarDay.attendanceDay }
            val present = dayViews.count { it.status == AttendanceDayStatus.PRESENT }
            val leave = dayViews.count { it.status == AttendanceDayStatus.ON_LEAVE }
            return AttendanceStudentMonthView(
                campusId, studentId, memberships.firstOrNull()?.studentName, month, scope.today, "ARCHIVE_SNAPSHOT",
                memberships.map { AttendanceAuthorizedRange(it.membershipId, it.clazzId, snapNames[it.clazzId] ?: it.clazzId.toString(), it.effectiveFrom, it.effectiveTo) },
                AttendanceStudentSummary(
                    expected, present, leave, 0, 0,
                    if (expected == 0) null else BigDecimal(present * 100).divide(BigDecimal(expected), 2, RoundingMode.HALF_UP),
                ),
                dayViews, lock, snapshot.archiveVersion, versionViews,
            )
        }
        val calendar = calendar(campusId, month)
        val facts = storage.days(campusId, listOf(studentId), month.atDay(1), month.atEndOfMonth()).associateBy { it.attendance.key.date }
        val permissions = permissions(principal, campusId, "attendance:student:read")
        val days = memberships.flatMap { membership ->
            membership.effectiveFrom.datesUntil(membership.effectiveTo.plusDays(1)).toList().map { date ->
                val day = calendar.getValue(date)
                val recognition = facts[date]?.let(AttendanceRecognitionView::from)
                AttendanceStudentDayView(date, membership.clazzId, checkNotNull(names[membership.clazzId]), dayView(day),
                    status(date, scope.today, day, recognition), recognition, lock, actions(date, scope.today, day, recognition, lock, permissions))
            }
        }.sortedBy { it.date }
        val expected = days.count { it.calendarDay.attendanceDay }
        val present = days.count { it.status == AttendanceDayStatus.PRESENT }
        return AttendanceStudentMonthView(campusId, studentId, memberships.firstOrNull()?.studentName, month, scope.today, "LIVE",
            memberships.map { AttendanceAuthorizedRange(it.membershipId, it.clazzId, checkNotNull(names[it.clazzId]), it.effectiveFrom, it.effectiveTo) },
            AttendanceStudentSummary(expected, present, days.count { it.status == AttendanceDayStatus.ON_LEAVE },
                days.count { it.status == AttendanceDayStatus.PENDING_SIGN_IN }, days.count { it.status == AttendanceDayStatus.UNHANDLED_ABSENCE },
                if (expected == 0) null else BigDecimal(present * 100).divide(BigDecimal(expected), 2, RoundingMode.HALF_UP)),
            days, lock, null, versionViews)
    }

    open fun history(
        principal: AccountPrincipal, campusId: Long, studentId: Long, from: LocalDate, to: LocalDate, clazzId: Long?, page: Int, size: Int,
    ): AttendanceHistoryPage {
        if (from > to || ChronoUnit.DAYS.between(from, to) >= 366 || page < 1 || size !in 1..200) throw BizException(ErrorCode.PARAM_INVALID)
        val scope = access.requireOperation(principal, campusId, "attendance:audit:read")
        val memberships = generateSequence(YearMonth.from(from)) { if (it < YearMonth.from(to)) it.plusMonths(1) else null }
            .flatMap { access.authorizedMemberships(principal, campusId, studentId, it, "attendance:audit:read").asSequence() }.toList()
        if (scope.scope == AttendanceAccessScopeType.CLAZZ && memberships.isEmpty()) throw BizException(ErrorCode.ACCESS_DENIED)
        if (!enrollment.studentExists(studentId)) throw BizException(ErrorCode.ATTENDANCE_OBJECT_NOT_FOUND)
        if (clazzId != null && memberships.none { it.clazzId == clazzId }) throw BizException(ErrorCode.ACCESS_DENIED)
        val dates = memberships.flatMap { member ->
            val start = maxOf(from, member.effectiveFrom)
            val end = minOf(to, member.effectiveTo)
            if (start > end) emptyList() else start.datesUntil(end.plusDays(1)).toList()
        }.toSet()
        val offset = (page.toLong() - 1) * size
        if (offset > Int.MAX_VALUE) throw BizException(ErrorCode.PARAM_INVALID)
        val result = storage.auditPage(campusId, studentId, dates, offset.toInt(), size, clazzId)
        return AttendanceHistoryPage(result.items.map { entry -> entry.event.let { event ->
            AttendanceAuditView(event.eventId, event.attendanceId, event.key.campusId, event.key.studentId, event.attribution.clazzId,
                event.key.date, event.action, AttendanceFactView.from(event.before), AttendanceFactView.from(event.after), event.reason,
                event.actorId, event.actorName, event.occurredAt, entry.version, event.relatedLeaveApplicationId)
        } }, page, size, result.total, ((result.total + size - 1) / size).toInt())
    }

    /** 单次已授权范围上取真实动作集合；缺权动作不出现在集合里，不作为业务异常抛出。 */
    private fun permissions(principal: AccountPrincipal, campusId: Long, basePermission: String): Set<String> =
        access.operationCapabilities(principal, campusId, basePermission, listOf(
            "attendance:day:manage", "attendance:day:batch-manage", "attendance:student:read", "attendance:audit:read",
        ))

    private fun calendar(campusId: Long, month: YearMonth): Map<LocalDate, CalendarDay> {
        val days = calendars.monthView(campusId, month)
        if (days.size != month.lengthOfMonth() || days.map { it.date }.toSet() != month.atDay(1).datesUntil(month.plusMonths(1).atDay(1)).toList().toSet()) {
            throw BizException(ErrorCode.ATTENDANCE_SOURCE_UNAVAILABLE)
        }
        return days.associateBy { it.date }
    }

    private fun rosterSummary(day: CalendarDay, statuses: List<AttendanceDayStatus>) = AttendanceRosterSummary(
        if (day.type.isAttendanceDay()) statuses.size else 0,
        statuses.count { it == AttendanceDayStatus.PRESENT },
        statuses.count { it == AttendanceDayStatus.ON_LEAVE },
        statuses.count { it == AttendanceDayStatus.PENDING_SIGN_IN },
        statuses.count { it == AttendanceDayStatus.UNHANDLED_ABSENCE },
    )

    private fun dayView(day: CalendarDay) = AttendanceCalendarDayView(day.date, day.type, day.remark, day.type.isAttendanceDay())
    private fun status(date: LocalDate, today: LocalDate, calendar: CalendarDay, recognition: AttendanceRecognitionView?): AttendanceDayStatus = when {
        !calendar.type.isAttendanceDay() -> AttendanceDayStatus.NON_ATTENDANCE_DAY
        recognition?.result != null -> AttendanceDayStatus.valueOf(recognition.result.name)
        date > today -> AttendanceDayStatus.NOT_STARTED
        date == today -> AttendanceDayStatus.PENDING_SIGN_IN
        else -> AttendanceDayStatus.UNHANDLED_ABSENCE
    }

    private fun actions(date: LocalDate, today: LocalDate, day: CalendarDay, fact: AttendanceRecognitionView?, lock: AttendanceMonthLock, permissions: Set<String>): List<AttendanceActionView> =
        listOf("SIGN_IN", "CANCEL", "SUPPLEMENT", "CORRECT", "VIEW_MONTH", "VIEW_HISTORY", "BATCH_SIGN_IN").map { action ->
            val permission = when (action) {
                "VIEW_MONTH" -> "attendance:student:read"
                "VIEW_HISTORY" -> "attendance:audit:read"
                "BATCH_SIGN_IN" -> "attendance:day:batch-manage"
                else -> "attendance:day:manage"
            }
            val reason = when {
                permission !in permissions -> "NO_PERMISSION"
                action.startsWith("VIEW_") -> null
                lock.locked -> "MONTH_LOCKED"
                !day.type.isAttendanceDay() -> "NON_ATTENDANCE_DAY"
                date > today -> "FUTURE_DATE"
                fact?.result?.name == "ON_LEAVE" -> "ON_LEAVE"
                action in setOf("SIGN_IN", "BATCH_SIGN_IN") && date != today || action == "SUPPLEMENT" && date >= today -> "ACTION_DATE_MISMATCH"
                action in setOf("SIGN_IN", "BATCH_SIGN_IN", "SUPPLEMENT") && fact?.result != null -> "ALREADY_PRESENT"
                action in setOf("CANCEL", "CORRECT") && fact?.result?.name != "PRESENT" -> "NO_PRESENT"
                else -> null
            }
            AttendanceActionView(action, reason == null, reason)
        }
}
