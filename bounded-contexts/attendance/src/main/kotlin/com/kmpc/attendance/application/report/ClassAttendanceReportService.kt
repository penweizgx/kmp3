package com.kmpc.attendance.application.report

import com.kmpc.attendance.application.archive.AttendanceArchivePort
import com.kmpc.attendance.application.archive.AttendanceSnapshotCalendarDay
import com.kmpc.attendance.application.archive.CalendarDigest
import com.kmpc.attendance.application.archive.StoredStudentSnapshot
import com.kmpc.attendance.application.port.AttendanceTransactions
import com.kmpc.attendance.application.query.AttendanceAccessGuard
import com.kmpc.attendance.application.query.AttendanceAccessScopeType
import com.kmpc.attendance.application.query.AttendanceActionView
import com.kmpc.attendance.application.query.AttendanceBusinessDate
import com.kmpc.attendance.application.query.AttendancePermissions
import com.kmpc.attendance.domain.recognition.DayAttendanceResult
import com.kmpc.attendance.domain.report.ArchivedStudentAttendance
import com.kmpc.attendance.domain.report.ClassAttendanceReportStatistics
import com.kmpc.attendance.domain.report.ClassReportStatus
import com.kmpc.attendance.domain.report.ClassReportTriggerType
import com.kmpc.attendance.domain.report.calculateClassAttendanceReport
import com.kmpc.contracts.port.*
import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.security.AccountPrincipal
import java.math.RoundingMode
import java.time.Clock
import java.time.LocalDate
import java.time.YearMonth
import java.util.UUID
import org.springframework.dao.DataIntegrityViolationException

open class ClassAttendanceReportService(
    private val access: AttendanceAccessGuard,
    private val calendars: CalendarQueryPort,
    private val calendarWrites: AttendanceCalendarWritePort,
    private val enrollment: AttendanceEnrollmentQueryPort,
    private val enrollmentWrites: AttendanceEnrollmentWritePort,
    private val clazzes: ClazzQueryPort,
    private val campusClazzes: AttendanceClazzQueryPort,
    private val archives: AttendanceArchivePort,
    private val reports: ClassReportStoragePort,
    private val transactions: AttendanceTransactions,
    private val clock: Clock,
    private val businessDate: AttendanceBusinessDate,
) {
    /** 列出报表：指定 month 时合并返回符合筛选条件的 PENDING_GENERATION 班月；未指定 month 时仅列已有报表。 */
    open fun listReports(
        principal: AccountPrincipal,
        campusId: Long,
        clazzId: Long?,
        month: YearMonth?,
        gradeLevel: String?,
        termId: Long?,
        page: Int,
        size: Int,
    ): ClassReportPageView {
        if (page < 1 || size !in 1..200) throw BizException(ErrorCode.PARAM_INVALID)
        val scope = access.requireOperation(principal, campusId, AttendancePermissions.REPORT_READ)
        if (clazzId != null && scope.clazzes.none { it.clazzId == clazzId }) throw BizException(ErrorCode.ACCESS_DENIED)
        val normalizedGrade = gradeLevel?.trim()?.takeIf { it.isNotEmpty() }
        val allowedClazzIds = if (scope.scope == AttendanceAccessScopeType.CAMPUS) null else scope.clazzes.map { it.clazzId }.toSet()

        val roots = reports.listPublishedRoots(campusId, allowedClazzIds, clazzId, month, normalizedGrade, termId)
        val rootByKey = roots.associateBy { it.clazzId to it.month }
        val summaries = mutableListOf<ClassReportSummaryItemView>()

        roots.forEach { root ->
            val ver = reports.findLatestVersion(root.reportId, root.latestVersion) ?: return@forEach
            val status = evaluateLiveStatus(campusId, root.clazzId, root.month, ver.sourceDigest)
            summaries += ClassReportSummaryItemView(
                campusId = campusId,
                clazzId = root.clazzId,
                clazzDisplayName = ver.clazzDisplayName,
                month = root.month,
                termId = ver.termId,
                termName = ver.termName,
                gradeLevel = ver.gradeLevel,
                status = status,
                printable = status == ClassReportStatus.GENERATED,
                latestVersion = ver.reportVersion,
                generatedAt = ver.generatedAt,
                generatedByName = ver.generatedByName,
                studentCount = ver.payload.studentCount,
                requiredDays = ver.payload.totals.requiredDays,
                presentDays = ver.payload.totals.presentDays,
                leaveDays = ver.payload.totals.leaveDays,
                attendanceRate = ver.payload.attendanceRate,
            )
        }

        if (month != null) {
            val candidateClazzes = if (clazzId != null) {
                scope.clazzes.filter { it.clazzId == clazzId }
            } else {
                scope.clazzes
            }.filter { (it.clazzId to month) !in rootByKey }

            if (candidateClazzes.isNotEmpty()) {
                val anchorDate = anchorDateFor(campusId, month)
                val derivations = clazzes.clazzTermDerivations(candidateClazzes.map { it.clazzId }, null, anchorDate)
                    .associateBy { it.clazzId }
                val termNames = campusClazzes.termNames(derivations.values.map { it.resolvedTermId }.distinct())
                candidateClazzes.forEach { clazz ->
                    val members = enrollment.primaryMembershipsForClazz(clazz.clazzId, month.atDay(1), month.atEndOfMonth())
                        .filter { it.campusId == campusId }
                    if (members.isEmpty()) return@forEach
                    val deriv = derivations[clazz.clazzId]
                    val matchGrade = normalizedGrade == null || deriv?.derivedGrade == normalizedGrade
                    val matchTerm = termId == null || deriv?.resolvedTermId == termId
                    if (!matchGrade || !matchTerm) return@forEach
                    summaries += ClassReportSummaryItemView(
                        campusId = campusId,
                        clazzId = clazz.clazzId,
                        clazzDisplayName = deriv?.derivedDisplayName ?: clazz.displayName,
                        month = month,
                        termId = deriv?.resolvedTermId,
                        termName = deriv?.resolvedTermId?.let { termNames[it] },
                        gradeLevel = deriv?.derivedGrade,
                        status = ClassReportStatus.PENDING_GENERATION,
                        printable = false,
                        latestVersion = null,
                        generatedAt = null,
                        generatedByName = null,
                        studentCount = null,
                        requiredDays = null,
                        presentDays = null,
                        leaveDays = null,
                        attendanceRate = null,
                    )
                }
            }
        }

        val sorted = summaries.sortedWith(compareByDescending<ClassReportSummaryItemView> { it.month }.thenBy { it.clazzId })
        val total = sorted.size.toLong()
        val fromIdx = ((page - 1) * size).coerceAtMost(sorted.size)
        val toIdx = (fromIdx + size).coerceAtMost(sorted.size)
        return ClassReportPageView(
            items = sorted.subList(fromIdx, toIdx),
            page = page,
            size = size,
            total = total,
            totalPages = ((total + size - 1) / size).toInt(),
        )
    }

    /** 详情：读时同步比对当前 sourceDigest vs 最新版本 sourceDigest（覆盖国家校历发布、校区覆盖与 Outbox 延迟）。 */
    open fun getReport(
        principal: AccountPrincipal,
        campusId: Long,
        clazzId: Long,
        month: YearMonth,
    ): ClassReportDetailView {
        val scope = access.requireClass(principal, campusId, clazzId, AttendancePermissions.REPORT_READ)
        val canGenerate = scope.scope == AttendanceAccessScopeType.CAMPUS &&
            AttendancePermissions.REPORT_GENERATE in access.operationCapabilities(
                principal, campusId, AttendancePermissions.REPORT_READ, listOf(AttendancePermissions.REPORT_GENERATE),
            )
        val root = reports.findPublishedRootsByClazz(campusId, clazzId, month)
        val ver = root?.let { reports.findLatestVersion(it.reportId, it.latestVersion) }
        if (ver == null) {
            val clazzName = scope.clazzes.single { it.clazzId == clazzId }.displayName
            val cName = campusClazzes.campusName(campusId) ?: campusId.toString()
            val anchor = anchorDateFor(campusId, month)
            val deriv = clazzes.clazzTermDerivations(listOf(clazzId), null, anchor).singleOrNull()
            val tName = deriv?.resolvedTermId?.let { campusClazzes.termNames(listOf(it))[it] }
            return ClassReportDetailView(
                campusId = campusId, campusName = cName, clazzId = clazzId,
                clazzDisplayName = deriv?.derivedDisplayName ?: clazzName, month = month,
                termId = deriv?.resolvedTermId, termName = tName, gradeLevel = deriv?.derivedGrade,
                status = ClassReportStatus.PENDING_GENERATION, printable = false,
                reportVersion = null, triggerType = null, generatedAt = null,
                generatedBy = null, generatedByName = null, calendarDigest = null, sourceDigest = null, payload = null,
                actions = listOf(
                    AttendanceActionView("GENERATE", canGenerate, if (canGenerate) null else "NO_PERMISSION"),
                    AttendanceActionView("PRINT", false, "NOT_GENERATED"),
                ),
            )
        }
        val status = evaluateLiveStatus(campusId, clazzId, month, ver.sourceDigest)
        val printable = status == ClassReportStatus.GENERATED
        return ClassReportDetailView(
            campusId = campusId, campusName = ver.campusName, clazzId = clazzId,
            clazzDisplayName = ver.clazzDisplayName, month = month,
            termId = ver.termId, termName = ver.termName, gradeLevel = ver.gradeLevel,
            status = status, printable = printable,
            reportVersion = ver.reportVersion, triggerType = ver.triggerType,
            generatedAt = ver.generatedAt, generatedBy = ver.generatedBy, generatedByName = ver.generatedByName,
            calendarDigest = ver.calendarDigest, sourceDigest = ver.sourceDigest, payload = ver.payload,
            actions = listOf(
                AttendanceActionView("GENERATE", canGenerate, if (canGenerate) null else "NO_PERMISSION"),
                AttendanceActionView("PRINT", printable, if (printable) null else "REPORT_STALE"),
            ),
        )
    }

    /** 管理员手动生成 / 重新生成（严格遵守两阶段来源复核与全局锁顺序 DAG）。 */
    open fun generateReport(
        principal: AccountPrincipal,
        clazzId: Long,
        month: YearMonth,
        request: GenerateClassReportRequest,
    ): ClassReportDetailView {
        val tenantId = principal.tenantId ?: throw BizException(ErrorCode.ACCESS_DENIED)
        val scope = access.requireClass(principal, request.campusId, clazzId, AttendancePermissions.REPORT_GENERATE)
        if (scope.scope != AttendanceAccessScopeType.CAMPUS) throw BizException(ErrorCode.ACCESS_DENIED)
        val fingerprint = CalendarDigest.sha256(
            "report-gen:$tenantId:${principal.accountId}:${request.campusId}:$clazzId:$month:${request.expectedReportVersion ?: ""}",
        )
        val ver = generateInternal(
            tenantId = tenantId,
            campusId = request.campusId,
            clazzId = clazzId,
            month = month,
            commandId = request.commandId,
            fingerprint = fingerprint,
            expectedReportVersion = request.expectedReportVersion,
            triggerType = ClassReportTriggerType.MANUAL,
            actorId = principal.accountId,
            actorName = principal.employeeName,
        )
        return ClassReportDetailView(
            campusId = ver.campusId, campusName = ver.campusName, clazzId = ver.clazzId,
            clazzDisplayName = ver.clazzDisplayName, month = ver.month,
            termId = ver.termId, termName = ver.termName, gradeLevel = ver.gradeLevel,
            status = ClassReportStatus.GENERATED, printable = true,
            reportVersion = ver.reportVersion, triggerType = ver.triggerType,
            generatedAt = ver.generatedAt, generatedBy = ver.generatedBy, generatedByName = ver.generatedByName,
            calendarDigest = ver.calendarDigest, sourceDigest = ver.sourceDigest, payload = ver.payload,
            actions = listOf(
                AttendanceActionView("GENERATE", true, null),
                AttendanceActionView("PRINT", true, null),
            ),
        )
    }

    /** 供事件监听器调用：复核真实来源后才补标 staleFlagged（迟到事件绝不反向标脏新版）。 */
    open fun reconcilePublishedReport(
        campusId: Long,
        clazzId: Long,
        month: YearMonth,
        triggerEventId: UUID,
    ): Boolean = transactions.independent {
        val root = reports.findPublishedRootsByClazz(campusId, clazzId, month) ?: return@independent false
        val ver = reports.findLatestVersion(root.reportId, root.latestVersion) ?: return@independent false
        val currentDigest = computeCurrentSourceDigest(campusId, clazzId, month)
        reports.markStaleIfPublished(campusId, clazzId, month, ver.sourceDigest, currentDigest, triggerEventId, clock.instant())
    }

    /** 定时任务首跑核心逻辑（默认关闭，仅在配置启用或测试显式调用时运行）。 */
    open fun runDueFirstGenerationsForCurrentTenant(now: java.time.Instant): Int {
        val tenantId = com.kmpc.platform.persistence.tenant.TenantContext.require()
        var generated = 0
        for (campusId in campusClazzes.campusIdsInTenant()) {
            val today = businessDate.today(campusId)
            if (today.dayOfMonth != 1) continue
            val targetMonth = YearMonth.from(today).minusMonths(1)
            for (clazz in campusClazzes.clazzesInCampus(campusId)) {
                if (reports.findPublishedRootsByClazz(campusId, clazz.clazzId, targetMonth) != null) continue
                val runId = try {
                    transactions.independent {
                        reports.tryClaimScheduleRun(tenantId, campusId, clazz.clazzId, targetMonth, now)
                    }
                } catch (_: DataIntegrityViolationException) {
                    null
                } ?: continue
                try {
                    val cmdId = UUID.randomUUID()
                    val fp = CalendarDigest.sha256("report-sched:$tenantId:$campusId:${clazz.clazzId}:$targetMonth:$cmdId")
                    val ver = generateInternal(
                        tenantId = tenantId, campusId = campusId, clazzId = clazz.clazzId, month = targetMonth,
                        commandId = cmdId, fingerprint = fp, expectedReportVersion = 0L,
                        triggerType = ClassReportTriggerType.SCHEDULED, actorId = 0L, actorName = "SYSTEM_SCHEDULER",
                    )
                    transactions.independent {
                        reports.finishScheduleRun(runId, "GENERATED", ver.reportVersion, null, clock.instant())
                    }
                    generated++
                } catch (failure: BizException) {
                    transactions.independent {
                        reports.finishScheduleRun(runId, "SKIPPED_INCOMPLETE", null, "${failure.errorCode.code}: ${failure.message}", clock.instant())
                    }
                } catch (failure: Exception) {
                    transactions.independent {
                        reports.finishScheduleRun(runId, "FAILED", null, failure.message, clock.instant())
                    }
                }
            }
        }
        return generated
    }

    private fun generateInternal(
        tenantId: Long,
        campusId: Long,
        clazzId: Long,
        month: YearMonth,
        commandId: UUID,
        fingerprint: String,
        expectedReportVersion: Long?,
        triggerType: ClassReportTriggerType,
        actorId: Long,
        actorName: String?,
    ): StoredClassReportVersion {
        transactions.independent { reports.replayGenerate(commandId, tenantId, fingerprint) }?.let { return it }

        // 阶段一：构建候选快照并计算来源摘要。
        val candidate = buildCandidate(campusId, clazzId, month)

        // 阶段二：按全局锁 DAG（校历共享锁 → 班级来源修订锁 → 参与学生升序锁 → 报表根锁）复核并发布。
        calendarWrites.prepareYears(listOf(month.year))
        enrollmentWrites.prepareClazzSource(clazzId)
        return transactions.independent {
            reports.replayGenerate(commandId, tenantId, fingerprint)?.let { return@independent it }
            calendarWrites.lockYears(listOf(month.year))
            enrollmentWrites.lockClazzSource(clazzId)
            val studentIds = candidate.participatingMemberships.keys.sorted()
            studentIds.forEach { enrollmentWrites.lockStudent(it) }

            val monthStart = month.atDay(1)
            val monthEnd = month.atEndOfMonth()
            val liveCal = calendarWrites.currentMonth(campusId, month).sortedBy { it.date }
                .map { AttendanceSnapshotCalendarDay(it.date, it.type.name, it.type.isAttendanceDay()) }
            val liveMemberships = enrollmentWrites.currentPrimaryMembershipsForClazz(clazzId, monthStart, monthEnd)
                .filter { it.campusId == campusId }
            val liveParticipating = selectParticipating(liveCal, liveMemberships)
            val liveSnapshots = archives.findActiveSnapshots(campusId, liveParticipating.keys, month)
            val liveDigest = ClassReportSourceCalculator.digest(liveCal, liveParticipating, liveSnapshots)
            if (liveDigest != candidate.sourceDigest) {
                throw BizException(ErrorCode.ATTENDANCE_REPORT_SOURCE_CHANGED)
            }

            reports.publishVersion(
                commandId = commandId, tenantId = tenantId, fingerprint = fingerprint,
                campusId = campusId, clazzId = clazzId, month = month,
                expectedReportVersion = expectedReportVersion, triggerType = triggerType,
                actorId = actorId, actorName = actorName, occurredAt = clock.instant(),
                campusName = candidate.campusName, clazzDisplayName = candidate.clazzDisplayName,
                termId = candidate.termId, termName = candidate.termName, gradeLevel = candidate.gradeLevel,
                calendarDigest = candidate.calendarDigest, sourceDigest = candidate.sourceDigest,
                payload = candidate.payload,
            )
        }
    }

    private data class CandidateReport(
        val campusName: String,
        val clazzDisplayName: String,
        val termId: Long?,
        val termName: String?,
        val gradeLevel: String?,
        val calendarDigest: String,
        val sourceDigest: String,
        val participatingMemberships: Map<Long, List<AttendancePrimaryMembership>>,
        val payload: ClassReportPayload,
    )

    private fun buildCandidate(campusId: Long, clazzId: Long, month: YearMonth): CandidateReport {
        val monthStart = month.atDay(1)
        val monthEnd = month.atEndOfMonth()
        val calDaysRaw = calendars.monthView(campusId, month).sortedBy { it.date }
        if (calDaysRaw.size != month.lengthOfMonth()) throw BizException(ErrorCode.ATTENDANCE_SOURCE_UNAVAILABLE)
        val calDays = calDaysRaw.map { AttendanceSnapshotCalendarDay(it.date, it.type.name, it.type.isAttendanceDay()) }
        val attendanceDates = calDays.filter { it.attendanceDay }.map { it.date }
        val attendanceDateSet = attendanceDates.toSet()

        val allMemberships = enrollment.primaryMembershipsForClazz(clazzId, monthStart, monthEnd)
            .filter { it.campusId == campusId }
        if (allMemberships.isEmpty()) {
            throw BizException(
                ErrorCode.ATTENDANCE_REPORT_PREREQUISITE_MISSING,
                data = ReportPrerequisiteDetail(campusId, clazzId, month.toString(), "NO_PRIMARY_MEMBERSHIPS", emptyList()),
            )
        }
        val participating = selectParticipating(calDays, allMemberships)
        val snapshots = archives.findActiveSnapshots(campusId, participating.keys, month)

        val missing = mutableListOf<ReportMissingStudent>()
        val statsInput = linkedMapOf<Long, ArchivedStudentAttendance>()
        participating.keys.sorted().forEach { studentId ->
            val ranges = participating[studentId].orEmpty()
            val name = ranges.firstOrNull()?.studentName
            val requiredDates = attendanceDateSet.filter { d -> ranges.any { d in it.effectiveFrom..it.effectiveTo } }.toSet()
            val snap = snapshots[studentId]
            if (snap == null) {
                missing += ReportMissingStudent(studentId, name, "NOT_ARCHIVED", requiredDates.sorted())
            } else {
                val resultsByDate = snap.payload.days
                    .filter { it.clazzId == clazzId && it.result != null }
                    .associate { it.date to DayAttendanceResult.valueOf(requireNotNull(it.result)) }
                statsInput[studentId] = ArchivedStudentAttendance(requiredDates, resultsByDate)
            }
        }
        if (missing.isNotEmpty()) {
            throw BizException(
                ErrorCode.ATTENDANCE_REPORT_PREREQUISITE_MISSING,
                data = ReportPrerequisiteDetail(campusId, clazzId, month.toString(), "MISSING_ARCHIVES_OR_FACTS", missing),
            )
        }
        val calc = calculateClassAttendanceReport(statsInput)
        if (calc is ClassAttendanceReportStatistics.MissingFacts) {
            val factMissing = calc.datesByStudent.map { (sid, dates) ->
                ReportMissingStudent(sid, participating[sid]?.firstOrNull()?.studentName, "MISSING_FACTS", dates)
            }
            throw BizException(
                ErrorCode.ATTENDANCE_REPORT_PREREQUISITE_MISSING,
                data = ReportPrerequisiteDetail(campusId, clazzId, month.toString(), "MISSING_ARCHIVES_OR_FACTS", factMissing),
            )
        }
        val complete = calc as ClassAttendanceReportStatistics.Complete
        val studentRows = complete.students.map { s ->
            val ranges = participating[s.studentId].orEmpty()
            val snap = snapshots.getValue(s.studentId)
            val snapDayMap = snap.payload.days.filter { it.clazzId == clazzId }.associateBy { it.date }
            val frozenDays = calDays.map { cal ->
                val inClazz = ranges.any { cal.date in it.effectiveFrom..it.effectiveTo }
                val snapDay = snapDayMap[cal.date]
                when {
                    !cal.attendanceDay -> ClassReportStudentDay(cal.date, false, inClazz, "NON_ATTENDANCE_DAY")
                    !inClazz -> ClassReportStudentDay(cal.date, true, false, "OUTSIDE_MEMBERSHIP")
                    else -> ClassReportStudentDay(
                        date = cal.date, attendanceDay = true, inClazz = true,
                        status = snapDay?.result ?: "OUTSIDE_MEMBERSHIP",
                        leaveType = snapDay?.leaveType,
                    )
                }
            }
            ClassReportStudentRow(
                studentId = s.studentId,
                studentName = ranges.firstOrNull()?.studentName ?: s.studentId.toString(),
                archiveVersion = snap.archiveVersion,
                requiredDays = s.totals.requiredDays,
                presentDays = s.totals.presentDays,
                leaveDays = s.totals.leaveDays,
                attendanceRate = s.attendanceRate?.setScale(2, RoundingMode.HALF_UP),
                days = frozenDays,
            )
        }
        val anchorDate = attendanceDates.maxOrNull() ?: monthEnd
        val deriv = clazzes.clazzTermDerivations(listOf(clazzId), null, anchorDate).singleOrNull()
        val clazzBrief = clazzes.clazzBriefs(listOf(clazzId)).singleOrNull()
        val termName = deriv?.resolvedTermId?.let { campusClazzes.termNames(listOf(it))[it] }
        val campusName = campusClazzes.campusName(campusId) ?: campusId.toString()
        val payload = ClassReportPayload(
            calendarDays = calDays,
            attendanceDates = attendanceDates,
            studentCount = studentRows.size,
            totals = ClassReportTotals(complete.totals.requiredDays, complete.totals.presentDays, complete.totals.leaveDays),
            attendanceRate = complete.attendanceRate?.setScale(2, RoundingMode.HALF_UP),
            students = studentRows,
        )
        return CandidateReport(
            campusName = campusName,
            clazzDisplayName = deriv?.derivedDisplayName ?: clazzBrief?.displayName ?: clazzId.toString(),
            termId = deriv?.resolvedTermId,
            termName = termName,
            gradeLevel = deriv?.derivedGrade,
            calendarDigest = CalendarDigest.of(calDays),
            sourceDigest = ClassReportSourceCalculator.digest(calDays, participating, snapshots),
            participatingMemberships = participating,
            payload = payload,
        )
    }

    private fun evaluateLiveStatus(campusId: Long, clazzId: Long, month: YearMonth, publishedDigest: String): ClassReportStatus {
        val currentDigest = computeCurrentSourceDigest(campusId, clazzId, month)
        return if (currentDigest == publishedDigest) ClassReportStatus.GENERATED else ClassReportStatus.STALE
    }

    private fun computeCurrentSourceDigest(campusId: Long, clazzId: Long, month: YearMonth): String {
        val calRaw = calendars.monthView(campusId, month).sortedBy { it.date }
        val calDays = calRaw.map { AttendanceSnapshotCalendarDay(it.date, it.type.name, it.type.isAttendanceDay()) }
        val members = enrollment.primaryMembershipsForClazz(clazzId, month.atDay(1), month.atEndOfMonth())
            .filter { it.campusId == campusId }
        val participating = selectParticipating(calDays, members)
        val snapshots = archives.findActiveSnapshots(campusId, participating.keys, month)
        return ClassReportSourceCalculator.digest(calDays, participating, snapshots)
    }

    /** 参与范围：若有应考勤日，只含当月在该班至少有一个应考勤日的学生；若整月零应考勤日，含全部主班历史学生。 */
    private fun selectParticipating(
        calendarDays: List<AttendanceSnapshotCalendarDay>,
        memberships: List<AttendancePrimaryMembership>,
    ): Map<Long, List<AttendancePrimaryMembership>> {
        val attendanceDates = calendarDays.filter { it.attendanceDay }.map { it.date }.toSet()
        val grouped = memberships.groupBy { it.studentId }
        if (attendanceDates.isEmpty()) return grouped
        return grouped.filterValues { ranges ->
            attendanceDates.any { d -> ranges.any { d in it.effectiveFrom..it.effectiveTo } }
        }
    }

    private fun anchorDateFor(campusId: Long, month: YearMonth): LocalDate =
        calendars.maxWorkingDate(campusId, month) ?: month.atEndOfMonth()
}
