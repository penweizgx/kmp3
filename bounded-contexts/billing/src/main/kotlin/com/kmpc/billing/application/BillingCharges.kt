package com.kmpc.billing.application

import com.kmpc.billing.application.port.read
import com.kmpc.billing.domain.Period
import com.kmpc.billing.application.port.Row
import com.kmpc.billing.application.port.Table
import com.kmpc.contracts.port.BillingStudent
import java.time.LocalDate
import java.time.YearMonth
import java.time.temporal.ChronoUnit

internal data class ChargeWarning(val reason: String, val conflictIds: List<Long> = emptyList())
internal data class QuotedLine(
    val subjectId: Long, val subjectName: String, val rateId: Long, val rateName: String,
    val suggestedCents: Long, val amountCents: Long, val startDate: LocalDate?, val endDate: LocalDate?,
    val quantity: Int?, val balanceCents: Long, val depositCents: Long, val externalCents: Long,
    val termId: Long?, val termName: String?, val termStartDate: LocalDate?, val termEndDate: LocalDate?,
)
internal data class ChargePreview(
    val previewToken: String, val lines: List<QuotedLine>, val dueCents: Long, val balanceCents: Long,
    val depositCents: Long, val externalCents: Long, val receivedCents: Long, val differenceCents: Long,
    val overpaymentCents: Long, val overpaymentSubjectId: Long?, val warnings: List<ChargeWarning>,
)

internal fun BillingContext.previewCharge(input: ChargeInput): ChargePreview =
    quoteCharge(input, student(input.studentId, "charge:write"))

private fun BillingContext.quoteCharge(input: ChargeInput, student: BillingStudent): ChargePreview {
    if (input.lines.isEmpty() || input.lines.size > 30) invalid("CHARGE_LINES_INVALID", "收费明细需为 1 至 30 项")
    if (student.departed && input.lines.any { it.reviewMonth == null }) {
        blocked("STUDENT_DEPARTED", "离校后仅能结清已核对的历史月费")
    }
    val account = account(student.id)
    val settings = config()
    val histories = account?.let { lines(it.id, "CHARGE").map { row -> store.read<Line>(row) } }.orEmpty()
    val plans = account?.let { plans(it.id).map { row -> store.read<Plan>(row) }.filter { plan -> plan.active } }.orEmpty()
    val warnings = mutableListOf<ChargeWarning>()
    val takenBalance = mutableMapOf<Long, Long>()
    val takenDeposit = mutableMapOf<Long, Long>()
    val admissions by lazy { linkedAdmissions(student.id) }
    val versions = mutableListOf<Long>()
    val perSubject = mutableMapOf<Long, MutableList<Period>>()
    val campusTerms by lazy { school.terms(campusId).associateBy { it.id } }
    val quoted = input.lines.map { request ->
        val rateRow = rate(request.rateId)
        val rate = store.read<RateInput>(rateRow)
        val subjectRow = subject(rate.subjectId)
        val subject = store.read<SubjectInput>(subjectRow)
        versions += listOf(subjectRow.version, rateRow.version)
        if (!rate.active || !subject.active) blocked("RATE_INACTIVE", "项目或标准已停用")
        val at = request.startDate ?: today
        val appliedPlan = plans.singleOrNull { it.subjectId == rate.subjectId && at in it.startDate..it.period().endDate }
        if (appliedPlan != null && appliedPlan.rateId != request.rateId) conflict("RATE_CHANGED")
        val unitPrice = appliedPlan?.agreementCents ?: rate.amountCents
        if (unitPrice == 0L) blocked("FREE_NO_CHARGE", "免费项目无需开单")
        val period = if (subject.kind == "TIME") {
            val start = request.startDate ?: invalid("PERIOD_REQUIRED", "请填写服务起日")
            val end = request.endDate ?: invalid("PERIOD_REQUIRED", "请填写服务截止日")
            if (end < start || ChronoUnit.MONTHS.between(start, end) > 36) invalid("PERIOD_INVALID", "服务期不合法或超过 36 个月")
            if (student.enrolledOn?.let { start < it } == true) blocked("BEFORE_ENROLLMENT", "收费期间早于学生入园日")
            if (appliedPlan != null && (end > appliedPlan.period().endDate ||
                appliedPlan.pauses.any { it.overlaps(Period(start, end)) })) blocked("PLAN_PERIOD_MISMATCH", "所选期间含暂停或超出当前方案")
            Period(start, end)
        } else {
            if (request.startDate != null || request.endDate != null || request.termId != null) {
                invalid("UNEXPECTED_PERIOD", "按次项目不填写服务期或学期")
            }
            null
        }
        val termId = request.termId ?: if (rate.unit == "TERM" && period != null) {
            val clazzId = student.clazzId ?: blocked("TERM_REQUIRED", "缺少学期归属")
            school.term(campusId, clazzId, null, period.startDate)?.termId
                ?: blocked("TERM_REQUIRED", "未找到校区学期")
        } else null
        val term = termId?.let { campusTerms[it] ?: invalid("TERM_NOT_AVAILABLE", "所选学期不在当前校区可用范围") }
        if (term != null && period != null &&
            (period.startDate < term.startDate || period.endDate > term.endDate)) {
            invalid("TERM_PERIOD_INVALID", "服务期超出所选学期")
        }
        val history = histories.filter { it.subjectId == rate.subjectId }
        if (period != null) {
            val selected = perSubject.getOrPut(rate.subjectId) { mutableListOf() }
            if (selected.any { it.overlaps(period) }) invalid("DUPLICATE_PERIOD_IN_REQUEST", "同一项目的本次服务期重叠")
            selected += period
            val overlapping = history.filter { it.period?.overlaps(period) == true }.map { it.recordId }.distinct()
            if (overlapping.isNotEmpty()) conflict("PERIOD_OVERLAP", overlapping)
            val lastEnd = history.mapNotNull { it.endDate }.filter { it < period.startDate }.maxOrNull()
            val previousBoundary = lastEnd?.plusDays(1) ?: appliedPlan?.startDate
            if (previousBoundary != null && previousBoundary < period.startDate) warnings += ChargeWarning("PERIOD_GAP")
            if (subject.collectionTiming == "AFTER" && period.endDate >= today) {
                blocked("AFTER_SERVICE_REQUIRED", "事后收费需在服务完成后办理")
            }
        } else {
            val recent = history.filter { store.read<Document>(record(it.recordId)).businessDate == today }
                .map { it.recordId }.distinct()
            if (recent.isNotEmpty()) warnings += ChargeWarning("SIMILAR_CHARGE", recent)
        }
        val quantity = if (period == null) request.quantity?.takeIf { it in 1..100_000 }
            ?: invalid("QUANTITY_INVALID", "请填写正整数数量") else null
        if (student.departed && period?.endDate?.let { it > (student.departedOn ?: today.minusDays(1)) } != false) {
            blocked("AFTER_DEPARTURE", "月费服务期间不得晚于离校日")
        }
        val mode = request.partialMonthMode ?: settings.partialMonthMode
        if (mode !in partialMonthModes) invalid("PARTIAL_MONTH_MODE_INVALID", "不足月方式无效")
        val review = request.reviewMonth?.let { value ->
            val month = parseMonth(value)
            if (period == null || subject.collectionTiming != "AFTER" || period.months() != listOf(month)) {
                invalid("REVIEW_MONTH_MISMATCH", "事后收费期间与月度记录不一致")
            }
            val row = account?.let { monthRow(it.id, rate.subjectId, value) } ?: missing()
            versions += row.version
            store.read<MonthReview>(row).also { if (it.processedCents > 0) blocked("REVIEW_ALREADY_PROCESSED", "月度费用已收费") }
        }
        val suggested = checkMoney(review?.suggestedCents ?: when {
            quantity != null -> unitPrice * quantity
            period == null -> unitPrice
            rate.unit == "DAY" -> unitPrice * (ChronoUnit.DAYS.between(period.startDate, period.endDate) + 1)
            rate.unit == "TERM" -> unitPrice
            rate.unit == "QUARTER" -> unitPrice * ((period.months().size + 2) / 3)
            else -> period.months().sumOf { month ->
                val full = Period(month.atDay(1), month.atEndOfMonth())
                if (period.intersect(full) == full) unitPrice else when (mode) {
                    "HALF" -> (unitPrice + 1) / 2
                    "ATTENDANCE_DAYS" -> {
                        val days = school.workingDays(campusId, month)
                        if (days.isEmpty()) blocked("CALENDAR_DAYS_MISSING", "没有应出勤日，请改用人工金额")
                        (unitPrice * days.count { it in period.startDate..period.endDate } + days.size / 2) / days.size
                    }
                    else -> unitPrice
                }
            }
        })
        val charge = checkMoney(request.amountCents ?: suggested, positive = true)
        if (charge != suggested) {
            requirePermission("charge:adjust")
            requiredText(request.adjustmentReason)
        }
        val usedBalance = checkMoney(request.balanceCents)
        if (usedBalance > 0) {
            val used = takenBalance.merge(rate.subjectId, usedBalance, Long::plus) ?: usedBalance
            if (account == null || used > balanceLots(account.id, rate.subjectId).sumOf { it.remaining }) {
                blocked("BALANCE_INSUFFICIENT", "可用余额不足")
            }
        }
        if (request.deposits.size > 30 || request.deposits.map { it.depositId }.distinct().size != request.deposits.size) {
            invalid("DEPOSIT_ALLOCATION_INVALID", "预收来源重复或过多")
        }
        val deposit = request.deposits.sumOf { allocation ->
            val row = line(allocation.depositId)
            val source = store.read<Line>(row)
            if (source.kind != "DEPOSIT") missing()
            if (source.accountId != account?.id) {
                val doc = store.read<Document>(record(source.recordId))
                if (doc.admission?.id?.let(admissions::contains) != true || student.departed) missing()
                versions += source.accountId
            }
            versions += row.version
            val sum = takenDeposit.merge(row.id, checkMoney(allocation.amountCents, positive = true), Long::plus) ?: 0L
            if (sum > depositAvailable(row)) blocked("DEPOSIT_INSUFFICIENT", "可用预收不足或有待审批款")
            allocation.amountCents
        }
        val external = charge - usedBalance - deposit
        if (external < 0) invalid("ALLOCATION_EXCEEDS_DUE", "抵扣和预收转用不能超过应缴")
        QuotedLine(rate.subjectId, subject.name, request.rateId, rate.name, suggested, charge, period?.startDate, period?.endDate,
            quantity, usedBalance, deposit, external, term?.id, term?.name, term?.startDate, term?.endDate)
    }
    val paid = payments(input.channels, settings).sumOf { it.amountCents }
    val expected = quoted.sumOf { it.externalCents }
    val difference = paid - expected
    val token = service.fingerprint(listOf(input.copy(commandId = null, previewToken = null, confirmed = false,
        confirmGap = false, confirmSimilar = false, confirmOverpayment = false),
        student, today, versions, configRow()?.version ?: 0L, quoted, warnings))
    val subjects = quoted.map { it.subjectId }.distinct()
    if (input.overpaymentSubjectId != null && input.overpaymentSubjectId !in subjects) {
        invalid("OVERPAYMENT_SUBJECT_INVALID", "多收款只能归入本单项目")
    }
    val overpaymentSubject = input.overpaymentSubjectId ?: subjects.singleOrNull()
    return ChargePreview(token, quoted, quoted.sumOf { it.amountCents }, quoted.sumOf { it.balanceCents },
        quoted.sumOf { it.depositCents }, expected, paid, difference, maxOf(0, difference), overpaymentSubject, warnings.distinct())
}

internal fun BillingContext.saveCharge(input: ChargeInput): Receipt {
    val student = student(input.studentId, "charge:write")
    return command("RECORD_CHARGE", input.commandId, input) {
        requiredConfirmation(input.confirmed)
        configRow(lock = true)
        val rateIds = input.lines.map { it.rateId }.distinct().sorted()
        rateIds.map { store.read<RateInput>(rate(it)).subjectId }.distinct().sorted().forEach { subject(it, lock = true) }
        rateIds.forEach { rate(it, lock = true) }
        val account = lockAccount(student.id)
        val deposits = input.lines.flatMap { it.deposits }.map { it.depositId }
        quoteCharge(input, student)
        val extras = lockExtraDepositAccounts(account.id, deposits)
        val preview = quoteCharge(input, student)
        if (input.previewToken != preview.previewToken) conflict()
        if (preview.differenceCents < 0) blocked("UNDERPAID", "实收不足，不能登记为结清")
        if (preview.overpaymentCents > 0 && !input.confirmOverpayment) blocked("OVERPAYMENT_UNCONFIRMED", "需明确确认多收款转余额")
        if (preview.warnings.any { it.reason == "PERIOD_GAP" } && !input.confirmGap) blocked("GAP_UNCONFIRMED", "请确认服务期间存在空档")
        if (preview.warnings.any { it.reason == "SIMILAR_CHARGE" } && !input.confirmSimilar) blocked("SIMILAR_UNCONFIRMED", "请核对重复的按次收费")
        val overpaymentSubject = preview.overpaymentSubjectId
        if (preview.overpaymentCents > 0 && overpaymentSubject == null) {
            blocked("OVERPAYMENT_SUBJECT_REQUIRED", "请选择本次多收款的归属项目")
        }
        val channels = payments(input.channels)
        val doc = document(account, student, "CHARGE", preview.dueCents, received = preview.receivedCents,
            internal = preview.balanceCents + preview.depositCents + preview.overpaymentCents, channels = channels)
        channels.forEach { movement(account.id, doc.id, null, it.amountCents, "EXTERNAL", null, "POOL", doc.id, it.channelId) }
        preview.lines.zip(input.lines).forEach { (quote, request) ->
            val item = saveLine(Line(account.id, doc.id, "CHARGE", quote.amountCents, quote.subjectId, quote.subjectName,
                quote.rateId, quote.rateName, quote.suggestedCents, quote.quantity, quote.startDate, quote.endDate,
                adjustmentReason = request.adjustmentReason, balanceCents = quote.balanceCents,
                externalCents = quote.externalCents, deposits = request.deposits, termId = quote.termId, termName = quote.termName,
                termStartDate = quote.termStartDate, termEndDate = quote.termEndDate))
            movement(account.id, doc.id, item.id, quote.externalCents, "POOL", doc.id, "LINE", item.id)
            useBalance(account.id, doc.id, item.id, quote.subjectId, quote.balanceCents, "LINE", item.id)
            request.deposits.forEach {
                val source = line(it.depositId)
                val original = store.read<Line>(source)
                store.update(Table.LINE, source, original)
                movement(account.id, doc.id, item.id, it.amountCents, "DEPOSIT", it.depositId, "LINE", item.id,
                    depositAccountId = original.accountId.takeIf { id -> id != account.id })
            }
            request.reviewMonth?.let { month ->
                val row = monthRow(account.id, quote.subjectId, month) ?: missing()
                val previous = store.read<MonthReview>(row)
                store.update(Table.MONTH, row, previous.copy(processedCents = quote.amountCents, lineId = item.id))
            }
        }
        movement(account.id, doc.id, null, preview.overpaymentCents, "POOL", doc.id, "BALANCE", overpaymentSubject)
        touch(account)
        extras.forEach { touch(it) }
        Effect(doc, rootId = account.id)
    }
}

internal fun BillingContext.supplement(lineId: Long, input: SupplementInput): Receipt {
    requirePermission("charge:adjust")
    return command("COLLECT_SUPPLEMENT", input.commandId, listOf(lineId, input)) {
        requiredConfirmation(input.confirmed)
        val before = store.read<Line>(line(lineId))
        if (before.kind != "CHARGE") missing()
        val student = student(store.read<Document>(record(before.recordId)).student?.id ?: missing(), "charge:adjust")
        configRow(lock = true)
        val account = lockAccount(student.id)
        val row = line(lineId)
        val current = store.read<Line>(row)
        checkVersion(input.expectedVersion, row.version)
        val amount = checkMoney(input.amountCents, positive = true)
        val channels = payments(input.channels)
        if (channels.sumOf { it.amountCents } != amount) invalid("SUPPLEMENT_MISMATCH", "实收渠道合计须等于补收金额")
        val reason = requiredText(input.reason)
        val doc = document(account, student, "SUPPLEMENT", amount, received = amount, channels = channels,
            related = current.recordId, reason = reason)
        val added = saveLine(Line(account.id, doc.id, "SUPPLEMENT", amount, current.subjectId, current.subjectName,
            current.rateId, current.rateName, sourceId = row.id, externalCents = amount))
        channels.forEach { movement(account.id, doc.id, added.id, it.amountCents, "EXTERNAL", null, "LINE", row.id, it.channelId) }
        store.update(Table.LINE, row, current)
        touch(account)
        Effect(doc, rootId = account.id, reason = reason)
    }
}

internal fun BillingContext.adjustCoverage(lineId: Long, input: CoverageInput): Receipt {
    requirePermission("charge:adjust")
    return command("ADJUST_COVERAGE", input.commandId, listOf(lineId, input)) {
        requiredConfirmation(input.confirmed)
        val reference = store.read<Line>(line(lineId))
        val student = student(store.read<Document>(record(reference.recordId)).student?.id ?: missing(), "charge:adjust")
        val account = lockAccount(student.id)
        val row = line(lineId)
        val current = store.read<Line>(row)
        checkVersion(input.expectedVersion, row.version)
        val changed = changeCoverage(row, current, input.endDate)
        touch(account)
        Effect(changed, row, account.id, requiredText(input.reason))
    }
}

internal fun BillingContext.changeCoverage(row: Row, current: Line, endDate: LocalDate): Row {
    val start = current.startDate ?: invalid("COVERAGE_UNAVAILABLE", "原行没有可调整的服务期")
    if (current.kind != "CHARGE" || endDate < start || ChronoUnit.MONTHS.between(start, endDate) > 36) {
        invalid("COVERAGE_INVALID", "新的服务期无效")
    }
    val target = Period(start, endDate)
    val collisions = lines(current.accountId, "CHARGE").filter { it.id != row.id }.map { store.read<Line>(it) }
        .filter { it.subjectId == current.subjectId && it.period?.overlaps(target) == true }.map { it.recordId }
    if (collisions.isNotEmpty()) conflict("PERIOD_OVERLAP", collisions)
    val prior = current.endDate ?: endDate
    if (prior > endDate && childLines(row.id).any { child -> child.month?.let { parseMonth(it).atEndOfMonth() > endDate } == true }) {
        blocked("DISPOSED_PERIOD", "缩短会移除已处置的期间")
    }
    return store.update(Table.LINE, row, current.copy(endDate = endDate), mapOf("end_on" to endDate))
}

internal fun BillingContext.childLines(lineId: Long): List<Line> =
    store.rows(Table.LINE, "source_line_id=? ORDER BY id", lineId).map { store.read<Line>(it) }
