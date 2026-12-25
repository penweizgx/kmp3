package com.kmpc.billing.application

import com.kmpc.billing.application.port.read
import com.kmpc.billing.application.port.Row
import com.kmpc.billing.application.port.Table
import com.kmpc.contracts.port.BillingStudent

internal fun BillingContext.monthRow(accountId: Long, subjectId: Long, month: String): Row? =
    store.one(Table.MONTH, "account_id=? AND subject_id=? AND period_month=?", accountId, subjectId, month)

internal fun BillingContext.monthView(student: BillingStudent, subjectId: Long, month: String, row: Row?,
    data: MonthReview? = row?.let { store.read<MonthReview>(it) }): Map<String, Any?> {
    val delta = data?.let { it.suggestedCents - it.processedCents }
    val unresolved = delta?.let { maxOf(0, kotlin.math.abs(it) - data.resolvedCents) }
    val status = when {
        data == null -> "UNARCHIVED"
        data.processedCents != 0L && unresolved != 0L -> "RECONCILE"
        data.suggestedCents == 0L && data.processedCents == 0L -> "NO_ACTION"
        delta == 0L || data.processedCents != 0L && unresolved == 0L -> "PROCESSED"
        else -> "PENDING"
    }
    return mapOf("student" to student, "subjectId" to subjectId, "month" to month, "version" to (row?.version ?: 0L),
        "source" to if (data == null) "NONE" else "MANUAL", "status" to status, "suggestedCents" to data?.suggestedCents,
        "processedCents" to (data?.processedCents ?: 0L), "deltaCents" to delta, "resolvedCents" to (data?.resolvedCents ?: 0L),
        "remainingDeltaCents" to unresolved, "evidence" to data?.evidence, "reason" to data?.reason,
        "attendanceDays" to data?.attendanceDays, "attendedDays" to data?.attendedDays, "leaveDays" to data?.leaveDays,
        "refundableDays" to data?.refundableDays, "lineId" to data?.lineId)
}

private fun BillingContext.monthCandidate(month: String, student: BillingStudent, input: MonthInput): Pair<Row?, MonthReview> {
    val calendarMonth = parseMonth(month)
    if (calendarMonth.atDay(1) > today) invalid("MONTH_IN_FUTURE", "不能办理未来月份")
    val subject = store.read<SubjectInput>(subject(input.subjectId))
    if (subject.kind != "TIME") invalid("MONTH_SUBJECT_INVALID", "月度核对只适用于时间类收费")
    listOfNotNull(input.attendanceDays, input.attendedDays, input.leaveDays, input.refundableDays).forEach {
        if (it !in 0..calendarMonth.lengthOfMonth()) invalid("ATTENDANCE_DAYS_INVALID", "日数超出当月范围")
    }
    val expected = input.attendanceDays
    if (expected != null && (input.attendedDays ?: 0) + (input.leaveDays ?: 0) > expected ||
        input.leaveDays != null && (input.refundableDays ?: 0) > input.leaveDays) {
        invalid("ATTENDANCE_DAYS_INVALID", "实际出勤、请假或可退天数超出依据范围")
    }
    val account = account(student.id)
    val old = account?.let { monthRow(it.id, input.subjectId, month) }
    val previous = old?.let { store.read<MonthReview>(it) }
    val lineId = input.lineId ?: previous?.lineId
    val original = lineId?.let {
        val original = store.read<Line>(line(it))
        if (original.kind != "CHARGE" || original.accountId != account?.id || original.subjectId != input.subjectId ||
            original.originalPeriod?.months()?.contains(calendarMonth) != true) invalid("MONTH_SOURCE_MISMATCH", "原收费明细与学生、项目或月份不符")
        original
    }
    val actualProcessed = if (subject.collectionTiming == "AFTER") previous?.processedCents ?: 0L
        else if (original != null && lineId != null) childLines(lineId).filter { it.month == month && it.kind in setOf("REFUND", "TRANSFER") }
            .sumOf { it.amountCents } else previous?.processedCents ?: 0L
    if (previous?.processedCents != null && previous.processedCents > 0 && lineId != previous.lineId) {
        blocked("MONTH_SOURCE_LOCKED", "已处理的月份不能更换原明细")
    }
    val amount = checkMoney(input.amountCents)
    val disposition = input.disposition
    if (disposition != null) {
        if (lineId == null || disposition.sourceId != lineId || disposition.source != "LINE" ||
            disposition.amountCents != amount - actualProcessed || disposition.month != month ||
            subject.collectionTiming == "AFTER") invalid("MONTH_DISPOSITION_MISMATCH", "本次处置须与未处理差额一致")
        previewDisposition(disposition)
    }
    return old to MonthReview(amount, actualProcessed,
        previous?.resolvedCents?.takeIf { previous.suggestedCents == amount && previous.processedCents == actualProcessed } ?: 0,
        requiredText(input.evidence), requiredText(input.reason), input.attendanceDays, input.attendedDays,
        input.leaveDays, input.refundableDays, lineId, previous?.resolutionRecordIds.orEmpty())
}

private fun BillingContext.monthToken(month: String, input: MonthInput, student: BillingStudent, row: Row?, candidate: MonthReview): String =
    service.fingerprint(listOf(month, input.copy(commandId = null, previewToken = null, confirmed = false), student,
        row?.version, subject(input.subjectId).version, candidate, input.disposition?.let { previewDisposition(it) }))

internal fun BillingContext.previewMonth(month: String, input: MonthInput): Map<String, Any> {
    val student = student(input.studentId, "month:write")
    val (old, candidate) = monthCandidate(month, student, input)
    val processed = candidate.copy(processedCents = candidate.processedCents + (input.disposition?.amountCents ?: 0))
    return mapOf("previewToken" to monthToken(month, input, student, old, candidate),
        "row" to monthView(student, input.subjectId, month, old, processed))
}

internal fun BillingContext.saveMonth(month: String, input: MonthInput): Receipt {
    val student = student(input.studentId, "month:write")
    return command("REVIEW_MONTH", input.commandId, listOf(month, input)) {
        requiredConfirmation(input.confirmed)
        configRow(lock = true)
        subject(input.subjectId, lock = true)
        val account = lockAccount(student.id)
        val (old, candidate) = monthCandidate(month, student, input)
        if (input.previewToken != monthToken(month, input, student, old, candidate)) conflict()
        val disposition = input.disposition
        if (disposition != null) monthDisposition(disposition, account, student.id, input.subjectId, month)
        val processed = candidate.copy(processedCents = candidate.processedCents + (disposition?.amountCents ?: 0))
        val saved = if (old != null) store.update(Table.MONTH, old, processed) else store.insert(Table.MONTH, processed,
            columns = mapOf("account_id" to account.id, "subject_id" to input.subjectId, "period_month" to month))
        touch(account)
        Effect(saved, old, account.id, candidate.reason)
    }
}

internal fun BillingContext.reconcileMonth(month: String, input: ReconciliationInput): Receipt {
    val student = student(input.studentId, "month:reconcile")
    return command("RECONCILE_MONTH", input.commandId, listOf(month, input)) {
        requiredConfirmation(input.confirmed)
        parseMonth(month)
        val account = lockAccount(student.id)
        val row = monthRow(account.id, input.subjectId, month) ?: missing()
        checkVersion(input.expectedVersion, row.version)
        val previous = store.read<MonthReview>(row)
        val requested = checkMoney(input.amountCents, positive = true)
        val unresolved = kotlin.math.abs(previous.suggestedCents - previous.processedCents) - previous.resolvedCents
        if (previous.processedCents == 0L || requested > unresolved) blocked("RECONCILIATION_LIMIT", "该金额超过待核差额度")
        val evidence = requiredText(input.evidence)
        val reason = requiredText(input.reason)
        input.recordId?.let { id ->
            val doc = store.read<Document>(record(id))
            if (doc.student?.id != student.id || doc.status != "VALID" ||
                maxOf(doc.receivedCents, doc.refundedCents) != requested || reconciliationUsed(account.id, id)) {
                blocked("RECONCILIATION_EVIDENCE_INVALID", "实收退款凭据不匹配或已被使用")
            }
        }
        val value = previous.copy(resolvedCents = previous.resolvedCents + requested, evidence = evidence, reason = reason,
            resolutionRecordIds = previous.resolutionRecordIds + listOfNotNull(input.recordId))
        val saved = store.update(Table.MONTH, row, value)
        touch(account)
        Effect(saved, row, account.id, reason)
    }
}

private fun BillingContext.reconciliationUsed(accountId: Long, recordId: Long): Boolean =
    store.rows(Table.MONTH, "account_id=?", accountId).any { recordId in store.read<MonthReview>(it).resolutionRecordIds }
