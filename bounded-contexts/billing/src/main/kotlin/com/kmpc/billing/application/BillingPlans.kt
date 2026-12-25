package com.kmpc.billing.application

import com.kmpc.billing.application.port.read
import com.kmpc.billing.domain.Period
import com.kmpc.billing.application.port.Row
import com.kmpc.billing.application.port.Table
import com.kmpc.contracts.port.BillingStudent
import java.time.LocalDate
import java.time.YearMonth

private val endOfPlan = LocalDate.of(9998, 12, 31)
internal fun Plan.period() = Period(startDate, endDate ?: endOfPlan)

internal fun BillingContext.planView(row: Row?, plan: Plan): Map<String, Any?> {
    val rate = store.read<RateInput>(rate(plan.rateId))
    val subject = store.read<SubjectInput>(subject(plan.subjectId))
    return mapOf("id" to row?.id, "version" to row?.version, "subjectId" to plan.subjectId,
        "subjectName" to subject.name, "rateId" to plan.rateId, "rateName" to rate.name, "startDate" to plan.startDate,
        "endDate" to plan.endDate, "pauses" to plan.pauses, "agreementCents" to plan.agreementCents,
        "agreementReason" to plan.agreementReason, "effectiveCents" to (plan.agreementCents ?: rate.amountCents),
        "active" to plan.active)
}

private data class PlanProposal(
    val student: BillingStudent, val old: Row?, val target: Plan?, val status: String, val reason: String? = null,
)

private fun BillingContext.proposals(input: PlanInput): List<PlanProposal> {
    if (input.studentIds.isEmpty() || input.studentIds.size > 100 || input.studentIds.distinct().size != input.studentIds.size ||
        (input.planId != null && input.studentIds.size != 1)) invalid("PLAN_STUDENTS_INVALID", "请选择不重复的学生，最多 100 人")
    if (input.mode !in setOf("MISSING_ONLY", "REPLACE") || input.agreementMode !in setOf("KEEP", "CLEAR", "SET")) {
        invalid("PLAN_MODE_INVALID", "方案设置方式无效")
    }
    val configuredRate = store.read<RateInput>(rate(input.rateId))
    val configuredSubject = store.read<SubjectInput>(subject(input.subjectId))
    if (configuredRate.subjectId != input.subjectId || !configuredRate.active || !configuredSubject.active) {
        blocked("RATE_INACTIVE", "收费项目或标准已停用")
    }
    input.agreementCents?.let { checkMoney(it); requiredText(input.agreementReason) }
    if (input.agreementMode == "SET" && input.agreementCents == null) invalid("AGREEMENT_REQUIRED", "请填写协议价")
    if (input.pauses.size > 30 || input.pauses.sortedBy { it.startDate }.zipWithNext().any { (a, b) -> a.overlaps(b) }) {
        invalid("PAUSE_OVERLAP", "暂停期间重叠或超出 30 段")
    }
    return input.studentIds.map { studentId ->
        val student = student(studentId, "plan:write")
        val account = account(studentId)
        val rows = account?.let { plans(it.id) }.orEmpty()
            .map { it to store.read<Plan>(it) }.filter { it.second.subjectId == input.subjectId && it.second.active }
        val selected = input.planId?.let { id -> rows.singleOrNull { it.first.id == id } ?: missing() }
        val firstPlan = account?.let { plans(it.id).isEmpty() } ?: true
        val start = input.startDate ?: selected?.second?.startDate ?: if (firstPlan) student.enrolledOn else today
        if (start == null) return@map PlanProposal(student, null, null, "CONFLICT", "ENROLLMENT_DATE_REQUIRED")
        if (student.departed && input.planId == null) return@map PlanProposal(student, null, null, "CONFLICT", "STUDENT_DEPARTED")
        if (input.endDate != null && input.endDate < start) invalid("PLAN_PERIOD_INVALID", "方案截止早于起日")
        val proposed = Period(start, input.endDate ?: endOfPlan)
        if (input.pauses.any { it.intersect(proposed) != it }) invalid("PAUSE_OUTSIDE_PLAN", "暂停日期须位于方案期间")
        val overlaps = rows.filter { it.first.id != input.planId && it.second.period().overlaps(proposed) }
        if (selected == null && overlaps.isNotEmpty() && input.mode == "MISSING_ONLY") {
            return@map PlanProposal(student, overlaps.first().first, null, "SKIP")
        }
        if (selected != null && overlaps.isNotEmpty() || overlaps.size > 1) {
            return@map PlanProposal(student, null, null, "CONFLICT", "PLAN_PERIOD_OVERLAP")
        }
        val old = selected ?: overlaps.singleOrNull()
        val (agreement, reason) = when {
            input.agreementMode == "CLEAR" -> null to null
            input.agreementMode == "SET" || input.agreementCents != null && input.studentIds.size == 1 ->
                input.agreementCents to input.agreementReason?.trim()
            else -> old?.second?.let { it.agreementCents to it.agreementReason } ?: (null to null)
        }
        PlanProposal(student, old?.first, Plan(studentId, input.subjectId, input.rateId, start, input.endDate,
            input.pauses, agreement, reason), when { selected != null -> "EDIT"; old != null -> "REPLACE"; else -> "ADD" })
    }
}

private fun BillingContext.planToken(input: PlanInput, proposed: List<PlanProposal>): String = service.fingerprint(listOf(
    input.copy(commandId = null, previewToken = null), rate(input.rateId).version, subject(input.subjectId).version,
    proposed.map { listOf(it.student, it.old?.id, it.old?.version, it.target, it.status, it.reason) }))

internal fun BillingContext.previewPlans(input: PlanInput): Map<String, Any> {
    requirePermission("plan:write")
    val proposed = proposals(input)
    return mapOf("previewToken" to planToken(input, proposed), "items" to proposed.map {
        mapOf("student" to it.student, "plan" to it.target?.let { plan -> planView(it.old, plan) },
            "status" to it.status, "reason" to it.reason)
    })
}

internal fun BillingContext.savePlans(input: PlanInput): Receipt {
    requirePermission("plan:write")
    return command("CHANGE_PLAN", input.commandId, input) {
        proposals(input)
        subject(input.subjectId, lock = true)
        rate(input.rateId, lock = true)
        val accounts = input.studentIds.sorted().associateWith { lockAccount(it) }
        val proposed = proposals(input)
        if (input.previewToken != planToken(input, proposed) || proposed.any { it.status == "CONFLICT" }) conflict()
        val effects = proposed.mapNotNull { proposal ->
            val target = proposal.target ?: return@mapNotNull null
            val account = accounts.getValue(proposal.student.id)
            val old = proposal.old
            val row = if (old == null) {
                insertPlan(account, target)
            } else if (input.planId != null) {
                store.update(Table.PLAN, old, target, planColumns(account, target))
            } else {
                val prior = store.read<Plan>(old)
                val remainder = prior.period().subtract(target.period())
                if (remainder.isEmpty()) {
                    store.update(Table.PLAN, old, prior.copy(active = false))
                } else {
                    remainder.forEachIndexed { index, part ->
                        val segment = prior.copy(startDate = part.startDate, endDate = part.endDate.takeUnless { it == endOfPlan },
                            pauses = prior.pauses.mapNotNull { it.intersect(part) })
                        if (index == 0) store.update(Table.PLAN, old, segment, planColumns(account, segment))
                        else insertPlan(account, segment)
                    }
                }
                insertPlan(account, target)
            }
            touch(account)
            Effect(row, old, account.id, target.agreementReason)
        }
        effects.firstOrNull() ?: blocked("NO_PLAN_CHANGES", "选中的学生无需修改")
    }
}

private fun planColumns(account: Row, plan: Plan) = mapOf("account_id" to account.id, "subject_id" to plan.subjectId,
    "rate_id" to plan.rateId, "start_on" to plan.startDate, "end_on" to plan.endDate)

private fun BillingContext.insertPlan(account: Row, plan: Plan): Row =
    store.insert(Table.PLAN, plan, columns = planColumns(account, plan))

internal fun BillingContext.gaps(student: BillingStudent, account: Row?, from: LocalDate, to: LocalDate): List<Map<String, Any?>> {
    if (account == null) return emptyList()
    val range = Period(from, to)
    val enrolled = student.enrolledOn ?: from
    val departed = student.departedOn ?: if (student.departed) today else maxOf(to, enrolled)
    if (departed < enrolled) return emptyList()
    val effectiveEnrollment = Period(enrolled, departed)
    val coverage = lines(account.id, "CHARGE").map { store.read<Line>(it) }
    return plans(account.id).map { store.read<Plan>(it) }.filter { it.active }.flatMap { plan ->
        val subject = store.read<SubjectInput>(subject(plan.subjectId))
        val rate = store.read<RateInput>(rate(plan.rateId))
        val price = plan.agreementCents ?: rate.amountCents
        if (subject.kind != "TIME" || !subject.active || !rate.active || price == 0L) return@flatMap emptyList()
        val eligible = plan.period().intersect(range)?.intersect(effectiveEnrollment) ?: return@flatMap emptyList()
        val paid = coverage.filter { it.subjectId == plan.subjectId }.mapNotNull { it.period }
        val paidThrough = paid.maxOfOrNull { it.endDate }
        val missing = (plan.pauses + paid).fold(listOf(eligible)) { periods, excluded -> periods.flatMap { it.subtract(excluded) } }
        missing.filter { subject.collectionTiming != "AFTER" || it.endDate < today &&
            hasMonthReview(account.id, plan.subjectId, YearMonth.from(it.startDate).toString()) }.map { gap ->
            val status = when {
                gap.startDate > today -> "SOON"
                paidThrough == null -> "NEVER_PAID"
                paidThrough >= gap.startDate -> "GAP"
                else -> "DUE"
            }
            mapOf("subjectId" to plan.subjectId, "subjectName" to subject.name, "rateId" to plan.rateId, "startDate" to gap.startDate,
                "endDate" to gap.endDate, "status" to status, "paidThrough" to paidThrough, "suggestedCents" to price)
        }
    }.sortedBy { it["startDate"] as LocalDate }
}

private fun BillingContext.hasMonthReview(accountId: Long, subjectId: Long, month: String) =
    store.one(Table.MONTH, "account_id=? AND subject_id=? AND period_month=?", accountId, subjectId, month) != null
