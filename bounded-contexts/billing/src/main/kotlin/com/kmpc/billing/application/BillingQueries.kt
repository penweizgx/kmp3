package com.kmpc.billing.application

import com.kmpc.billing.application.port.read
import com.kmpc.billing.application.port.Row
import com.kmpc.billing.application.port.Table
import com.kmpc.contracts.port.BillingStudent
import java.time.LocalDate

internal fun BillingContext.parentSummary(studentId: Long): com.kmpc.contracts.port.ParentBillingSummaryView {
    val student = school.student(campusId, studentId)
        ?: return com.kmpc.contracts.port.ParentBillingSummaryView(
            studentId = studentId,
            campusId = campusId,
            asOfDate = today,
            overallStatus = "UNASSIGNED",
            plans = emptyList(),
            reminders = emptyList(),
        )
    val start = LocalDate.of(today.year, 1, 1)
    val end = today.plusDays(config().renewalNoticeDays.toLong())
    val account = account(studentId)
    val allGaps = gaps(student, account, start, end)
    val gapsBySubject = allGaps.groupBy { it["subjectId"] as Long }
    val activePlans = account?.let { plans(it.id) }.orEmpty().map { store.read<Plan>(it) }.filter {
        it.active && today >= it.startDate && (it.endDate == null || today <= it.endDate)
    }

    val planItems = mutableListOf<com.kmpc.contracts.port.ParentBillingPlanItem>()
    val statuses = mutableListOf<String>()
    activePlans.forEach { plan ->
        val subject = store.read<SubjectInput>(subject(plan.subjectId))
        val rate = store.read<RateInput>(rate(plan.rateId))
        val subjectGaps = gapsBySubject[plan.subjectId].orEmpty()
        val status = when {
            (plan.agreementCents ?: rate.amountCents) == 0L || plan.pauses.any { today in it.startDate..it.endDate } -> "NOT_REQUIRED"
            !subject.active || !rate.active -> "UNASSIGNED"
            subjectGaps.any { it["status"] in setOf("NEVER_PAID", "GAP") } -> "UNPAID"
            subjectGaps.isNotEmpty() -> "DUE"
            subject.kind == "QUANTITY" -> "NOT_REQUIRED"
            else -> "PAID"
        }
        statuses += status
        val paidThrough = subjectGaps.mapNotNull { it["paidThrough"] as? LocalDate }.maxOrNull()
        planItems += com.kmpc.contracts.port.ParentBillingPlanItem(
            subjectId = plan.subjectId,
            subjectName = subject.name,
            rateName = rate.name,
            unit = rate.unit,
            startDate = plan.startDate,
            endDate = plan.endDate,
            paidThrough = paidThrough,
            active = plan.active,
        )
    }

    val overallStatus = when {
        statuses.isEmpty() -> "UNASSIGNED"
        "UNPAID" in statuses -> "UNPAID"
        "DUE" in statuses -> "DUE"
        "PAID" in statuses -> "PAID"
        "NOT_REQUIRED" in statuses -> "NOT_REQUIRED"
        else -> "UNASSIGNED"
    }

    val reminders = allGaps.map { gap ->
        com.kmpc.contracts.port.ParentBillingReminderItem(
            subjectId = gap.getValue("subjectId") as Long,
            subjectName = gap.getValue("subjectName") as String,
            startDate = gap.getValue("startDate") as LocalDate,
            endDate = gap.getValue("endDate") as LocalDate,
            status = gap.getValue("status") as String,
            suggestedCents = (gap["suggestedCents"] as? Number)?.toLong() ?: 0L,
        )
    }

    return com.kmpc.contracts.port.ParentBillingSummaryView(
        studentId = studentId,
        campusId = campusId,
        asOfDate = today,
        overallStatus = overallStatus,
        plans = planItems,
        reminders = reminders,
    )
}

internal fun BillingContext.studentList(clazzId: Long?, keyword: String?, departed: Boolean?, index: Int, size: Int) =
    page(students(clazzId, keyword, departed, "campus:read"), index, size)

internal fun BillingContext.paymentStatuses(clazzId: Long?, keyword: String?, index: Int, size: Int): Map<String, Any> {
    val students = students(clazzId, keyword, false, "status:read")
    val range = LocalDate.of(today.year, 1, 1) to today.plusDays(config().renewalNoticeDays.toLong())
    val values = students.flatMap { student ->
        val account = account(student.id)
        val gaps = gaps(student, account, range.first, range.second).groupBy { it["subjectId"] }
        val plans = account?.let { plans(it.id) }.orEmpty().map { store.read<Plan>(it) }.filter {
            it.active && today >= it.startDate && (it.endDate == null || today <= it.endDate)
        }
        fun summary(status: String, subjectId: Long? = null, subjectName: String? = null) = mapOf("id" to student.id,
            "studentNo" to student.studentNo, "name" to student.name, "clazzId" to student.clazzId, "clazzName" to student.clazzName,
            "subjectId" to subjectId, "subjectName" to subjectName, "status" to status)
        if (plans.isEmpty()) listOf(summary("UNASSIGNED")) else plans.map { plan ->
            val subject = store.read<SubjectInput>(subject(plan.subjectId))
            val rate = store.read<RateInput>(rate(plan.rateId))
            val status = when {
                (plan.agreementCents ?: rate.amountCents) == 0L || plan.pauses.any { today in it.startDate..it.endDate } -> "NOT_REQUIRED"
                !subject.active || !rate.active -> "UNASSIGNED"
                gaps[plan.subjectId].orEmpty().any { it["status"] in setOf("NEVER_PAID", "GAP") } -> "UNPAID"
                !gaps[plan.subjectId].isNullOrEmpty() -> "DUE"
                subject.kind == "QUANTITY" -> "NOT_REQUIRED"
                else -> "PAID"
            }
            summary(status, plan.subjectId, subject.name)
        }
    }
    return page(values, index, size)
}

private fun BillingContext.window(from: LocalDate?, to: LocalDate?): Pair<LocalDate, LocalDate> {
    val start = from ?: LocalDate.of(today.year, 1, 1)
    val end = to ?: today.plusDays(config().renewalNoticeDays.toLong())
    if (end < start || end > start.plusYears(3)) invalid("SEARCH_RANGE_INVALID", "到期查询范围须为三年内")
    return start to end
}

internal fun BillingContext.dues(from: LocalDate?, to: LocalDate?, clazzId: Long?, keyword: String?, subjectId: Long?,
    status: String?, index: Int, size: Int): Map<String, Any> {
    val statuses = setOf("NEVER_PAID", "GAP", "DUE", "SOON")
    if (status != null && status !in statuses) invalid("STATUS_INVALID", "待收费状态无效")
    val (start, end) = window(from, to)
    val values = students(clazzId, keyword, false, "campus:read").flatMap { student ->
        gaps(student, account(student.id), start, end).filter { subjectId == null || it["subjectId"] == subjectId }.map {
            it.getValue("status") to mapOf("student" to student, "gap" to it)
        }
    }
    val summary = statuses.associateWith { value -> values.count { it.first == value } }
    return page(values.filter { status == null || it.first == status }.map { it.second }, index, size) + ("summary" to summary)
}

internal fun BillingContext.profile(studentId: Long, from: LocalDate?, to: LocalDate?): Map<String, Any?> {
    val student = student(studentId, "campus:read")
    val (start, end) = window(from, to)
    val account = account(studentId)
    val balances = account?.let { balanceLots(it.id) }.orEmpty().groupBy { it.subjectId }.map { (subject, lots) ->
        mapOf("subjectId" to subject, "amountCents" to lots.sumOf { it.remaining })
    }
    val charges = account?.let { lines(it.id, "CHARGE") }.orEmpty()
    val admissions = linkedAdmissions(studentId)
    val deposits = studentDeposits(account, admissions)
    val identity = studentDocumentCondition(admissions)
    val recent = store.rows(Table.DOCUMENT, "campus_id=? AND $identity ORDER BY business_date DESC,id DESC LIMIT 20",
        campusId, student.id, *admissions.toTypedArray()).map { recordView(it, studentId) }
    return mapOf("student" to student, "version" to (account?.version ?: 0L),
        "balanceCents" to balances.sumOf { it["amountCents"] ?: 0L }, "balances" to balances,
        "plans" to account?.let { plans(it.id).map { row -> planView(row, store.read<Plan>(row)) } }.orEmpty(),
        "gaps" to gaps(student, account, start, end), "deposits" to deposits.map { depositView(it, studentId) },
        "coverage" to charges.map { lineView(it) }, "records" to recent, "clearance" to
            mapOf("status" to when {
                !student.departed -> "ACTIVE"
                account != null && store.read<Account>(account).cleared -> "CLEARED"
                else -> "PENDING"
            }, "blockers" to clearanceBlockers(account, student)))
}

private fun BillingContext.clearanceBlockers(account: Row?, student: BillingStudent): List<Map<String, Any?>> {
    if (!student.departed) return emptyList()
    return buildList {
        studentDeposits(account, linkedAdmissions(student.id)).forEach { row ->
            val remaining = depositRemaining(row)
            if (remaining > 0) add(mapOf("type" to "DEPOSIT", "id" to row.id, "amountCents" to remaining))
        }
        if (account == null) return@buildList
        balanceLots(account.id).groupBy { it.subjectId }.forEach { (subject, lots) ->
            add(mapOf("type" to "BALANCE", "id" to subject, "amountCents" to lots.sumOf { it.remaining }))
        }
        val cutoff = student.departedOn ?: today
        lines(account.id, "CHARGE").forEach { row ->
            val line = store.read<Line>(row)
            if (line.endDate?.let { it > cutoff } == true) add(mapOf("type" to "COVERAGE", "id" to row.id))
        }
        store.rows(Table.MONTH, "account_id=?", account.id).forEach { row ->
            val month = store.read<MonthReview>(row)
            val remaining = kotlin.math.abs(month.suggestedCents - month.processedCents) - month.resolvedCents
            if (remaining > 0) add(mapOf("type" to "MONTH_REVIEW", "id" to row.id, "amountCents" to remaining))
        }
    }
}

internal fun BillingContext.clear(studentId: Long, input: ConfirmInput): Receipt {
    val student = student(studentId, "clearance:write")
    return command("CONFIRM_CLEARANCE", input.commandId, listOf(studentId, input)) {
        requiredConfirmation(input.confirmed)
        if (!student.departed) blocked("STUDENT_ACTIVE", "在校学生不能完成离校清算")
        val row = lockAccount(studentId)
        checkVersion(input.expectedVersion, row.version)
        val blockers = clearanceBlockers(row, student)
        if (blockers.isNotEmpty()) blocked("UNRESOLVED_CLEARANCE", "还有未完结收费事项")
        Effect(store.update(Table.ACCOUNT, row, Account(cleared = true)), row)
    }
}

private fun placeholders(size: Int) = List(size) { "?" }.joinToString(",")

private fun studentDocumentCondition(admissions: Set<Long>) =
    if (admissions.isEmpty()) "student_id=?" else "(student_id=? OR admission_id IN (${placeholders(admissions.size)}))"

private fun BillingContext.studentDeposits(account: Row?, admissions: Set<Long>): List<Row> {
    val existing = account?.let { lines(it.id, "DEPOSIT") }.orEmpty()
    if (admissions.isEmpty()) return existing
    val admissionsDeposits = store.rows(Table.LINE, """kind='DEPOSIT' AND document_id IN (
        SELECT id FROM t_billing_document WHERE campus_id=? AND admission_id IN (${placeholders(admissions.size)})
    )""", campusId, *admissions.toTypedArray())
    return (existing + admissionsDeposits).sortedByDescending { it.id }
}

internal fun BillingContext.depositList(studentId: Long?, admissionId: Long?, keyword: String?, status: String?, from: LocalDate?, to: LocalDate?,
    needsAttention: Boolean?, index: Int, size: Int): Map<String, Any> {
    requirePermission("campus:read")
    if (from != null && to != null && from > to) invalid("SEARCH_RANGE_INVALID", "查询起日不能晚于截止")
    if (status != null && status !in setOf("OPEN", "PENDING", "CLOSED")) invalid("STATUS_INVALID", "预收状态无效")
    val term = keyword?.trim()?.takeIf { it.isNotEmpty() }
    val found = term?.let { students(null, it, null, "campus:read").map(BillingStudent::id).toSet() }
    val admissions = studentId?.let { linkedAdmissions(it) }.orEmpty()
    val conditions = mutableListOf("campus_id=?", "kind='DEPOSIT'")
    val params = mutableListOf<Any>(campusId)
    if (studentId != null) {
        conditions += studentDocumentCondition(admissions)
        params += studentId
        params.addAll(admissions)
    }
    if (admissionId != null) {
        conditions += "admission_id=?"
        params += admissionId
    }
    if (from != null) {
        conditions += "business_date>=?"
        params += from
    }
    if (to != null) {
        conditions += "business_date<=?"
        params += to
    }
    val values = store.rows(Table.LINE, "kind='DEPOSIT' AND document_id IN (SELECT id FROM t_billing_document WHERE " +
        conditions.joinToString(" AND ") + ") ORDER BY id DESC", *params.toTypedArray()).filter {
        if (term == null) return@filter true
        val doc = store.read<Document>(record(store.read<Line>(it).recordId))
        doc.student?.id?.let { found.orEmpty().contains(it) } == true || doc.admission?.let { source ->
            source.id.toString() == term || source.nicknameAtReceipt?.contains(term, ignoreCase = true) == true
        } == true
    }.map { depositView(it, studentId) }.filter {
        (status == null || it["status"] == status) && (needsAttention == null || it["needsAttention"] == needsAttention)
    }
    return page(values, index, size) + ("remainingTotalCents" to values.sumOf { it.getValue("remainingCents") as Long })
}

internal fun BillingContext.depositDetail(depositId: Long): Map<String, Any?> {
    requirePermission("campus:read")
    val row = line(depositId)
    if (store.read<Line>(row).kind != "DEPOSIT") missing()
    return depositView(row)
}

internal fun BillingContext.monthList(month: String, subjectId: Long, clazzId: Long?, keyword: String?,
    status: String?, index: Int, size: Int): Map<String, Any> {
    parseMonth(month)
    requirePermission("campus:read")
    subject(subjectId)
    val rows = students(clazzId, keyword, null, "campus:read").map { student ->
        monthView(student, subjectId, month, account(student.id)?.let { monthRow(it.id, subjectId, month) })
    }
    val statuses = setOf("UNARCHIVED", "MISSING_SOURCE", "NO_ACTION", "PENDING", "PROCESSED", "RECONCILE")
    if (status != null && status != "ANOMALIES" && status !in statuses) invalid("STATUS_INVALID", "月度状态无效")
    val summary = statuses.associateWith { value -> rows.count { it["status"] == value } }
    val selected = when (status) {
        null -> rows
        "ANOMALIES" -> rows.filter { it["status"] in setOf("UNARCHIVED", "MISSING_SOURCE", "RECONCILE") }
        else -> rows.filter { it["status"] == status }
    }
    return page(selected, index, size) + ("summary" to summary)
}

internal fun BillingContext.lineView(row: Row): Map<String, Any?> {
    val value = store.read<Line>(row)
    val children = childLines(row.id)
    val supplements = children.filter { it.kind == "SUPPLEMENT" }.sumOf { it.amountCents }
    val refunds = children.filter { it.kind == "REFUND" }.sumOf { it.amountCents }
    val transfers = children.filter { it.kind == "TRANSFER" }.sumOf { it.amountCents }
    val depositSources = value.deposits.map { deposit ->
        mapOf("depositId" to deposit.depositId, "availableCents" to (deposit.amountCents -
            children.flatMap { it.restoreDeposits + it.transferDeposits }.filter { it.depositId == deposit.depositId }.sumOf { it.amountCents }))
    }
    return with(value) { mapOf("id" to row.id, "version" to row.version, "recordId" to recordId, "subjectId" to subjectId,
        "subjectName" to subjectName, "rateId" to rateId, "rateName" to rateName, "amountCents" to amountCents,
        "suggestedCents" to suggestedCents, "quantity" to quantity, "originalStartDate" to originalStartDate,
        "originalEndDate" to originalEndDate, "startDate" to startDate, "endDate" to endDate,
        "termId" to termId, "termName" to termName, "termStartDate" to termStartDate, "termEndDate" to termEndDate,
        "adjustmentReason" to adjustmentReason,
        "supplementCents" to supplements, "refundCents" to refunds, "transferCents" to transfers,
        "remainingCents" to (amountCents + supplements - refunds - transfers), "balanceCents" to balanceCents,
        "restoredBalanceCents" to children.sumOf { it.restoreBalanceCents }, "externalCents" to externalCents,
        "depositCents" to depositCents, "depositSources" to depositSources, "months" to lineAllowances(value, children), "kind" to kind,
        "sourceId" to sourceId) }
}

internal fun BillingContext.recordView(row: Row, knownStudentId: Long? = null): Map<String, Any?> = with(store.read<Document>(row)) {
    sourceView(this, knownStudentId) + mapOf("id" to row.id, "number" to "SF${row.id}", "kind" to kind, "status" to status,
        "businessDate" to businessDate, "committedAt" to committedAt, "operatorId" to operatorId,
        "operatorName" to operatorName, "amountCents" to amountCents, "receivedCents" to receivedCents,
        "refundedCents" to refundedCents, "internalCents" to internalCents, "channels" to channels, "relatedId" to relatedId)
}

internal fun BillingContext.recordDetail(recordId: Long): Map<String, Any?> {
    requirePermission("record:read")
    val record = record(recordId)
    val lines = store.rows(Table.LINE, "document_id=? AND kind<>'RETENTION' ORDER BY id", recordId)
    val entityIds = (listOf(recordId) + lines.map(Row::id)).toSet()
    val relations = store.rows(Table.DOCUMENT, "campus_id=? AND original_doc_id=? ORDER BY id", campusId, recordId).map(Row::id)
    return recordView(record) + mapOf("lines" to lines.map { lineView(it) }, "relatedIds" to relations,
        "audit" to entityIds.flatMap { operationAudit(it) }.sortedBy { it["committedAt"] as java.time.Instant })
}

internal fun BillingContext.audit(entityId: Long, index: Int, size: Int): Map<String, Any> {
    val config = store.one(Table.CONFIG, "campus_id=? AND id=?", campusId, entityId) != null
    val settingObject = config || store.one(Table.SUBJECT, "campus_id=? AND id=?", campusId, entityId) != null ||
        store.one(Table.RATE, "campus_id=? AND id=?", campusId, entityId) != null
    if (settingObject) requirePermission("settings:write") else requirePermission("campus:read")
    val deposits = if (settingObject) emptyList() else store.rows(Table.LINE,
        "id=? AND kind='DEPOSIT' AND document_id IN (SELECT id FROM t_billing_document WHERE campus_id=?)", entityId, campusId)
    if (deposits.isEmpty()) return page(operationAudit(entityId), index, size)
    val retentions = store.rows(Table.LINE, "source_line_id=? AND kind='RETENTION'", entityId)
        .associate { it.id to store.read<Line>(it) }
    val deposit = store.read<Line>(deposits.single())
    val movements = store.movementReferences("DEPOSIT", entityId)
    val records = movements.groupBy { it.recordId }
    val approvedRecords = movements.filter { it.lineId != null && it.lineId in retentions }.associate { it.lineId to it.recordId }
    val entries = (listOf(entityId) + retentions.keys + records.keys).distinct().flatMap { root ->
        operationAudit(root).map { entry ->
            val action = entry["action"]
            val recordId = when {
                root == entityId -> deposit.recordId
                action == "DECIDE_RETENTION" -> approvedRecords[root]
                root in records -> root
                else -> null
            }
            val amount = when {
                root == entityId -> deposit.amountCents
                root in retentions -> retentions.getValue(root).amountCents
                else -> records[root]?.sumOf { it.amountCents }
            }
            entry + mapOf("recordId" to recordId, "amountCents" to amount)
        }
    }
    return page(entries.sortedByDescending { it["committedAt"] as java.time.Instant }, index, size)
}

private fun BillingContext.operationAudit(entityId: Long): List<Map<String, Any?>> =
    store.rows(Table.OPERATION, "campus_id=? AND entity_id=? ORDER BY id DESC", campusId, entityId).map {
        val operation = store.read<Operation>(it)
        mapOf("action" to operation.receipt.action, "entityId" to entityId, "operatorId" to operation.actorId,
            "operatorName" to operation.actorName, "committedAt" to operation.receipt.committedAt, "reason" to operation.reason,
            "before" to operation.before?.let { jsonObject(it) }, "after" to operation.after?.let { jsonObject(it) })
    }

private fun BillingContext.jsonObject(value: String): Any? = store.decode(value, Map::class.java)

internal data class RecordSelection(val rows: List<Row>, val totals: Map<String, Long?>)

internal fun BillingContext.selectRecords(filter: RecordFilters, permission: String): RecordSelection {
    requirePermission(permission)
    if (filter.from != null && filter.to != null && filter.from > filter.to) invalid("SEARCH_RANGE_INVALID", "查询日期范围无效")
    if (filter.status != null && filter.status !in setOf("VALID", "VOID")) invalid("STATUS_INVALID", "记录状态无效")
    val conditions = mutableListOf("campus_id=?")
    val params = mutableListOf<Any?>(campusId)
    fun condition(sql: String, value: Any?) {
        if (value != null) { conditions += sql; params += value }
    }
    condition("business_date>=?", filter.from)
    condition("business_date<=?", filter.to)
    filter.studentId?.let { studentId ->
        val linked = linkedAdmissions(studentId)
        condition(studentDocumentCondition(linked), studentId)
        params.addAll(linked)
    }
    condition("admission_id=?", filter.admissionId)
    condition("clazz_id=?", filter.clazzId)
    condition("operator_id=?", filter.operatorId)
    condition("id IN (SELECT document_id FROM t_billing_line WHERE subject_id=?)", filter.subjectId)
    condition("id IN (SELECT document_id FROM t_billing_movement WHERE channel_id=?)", filter.channelId)
    val keyword = filter.keyword?.trim()?.takeIf { it.isNotEmpty() }
    if (keyword != null) {
        val like = "%" + keyword.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%"
        condition("""(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.student.name')) LIKE ? ESCAPE '!'
            OR JSON_UNQUOTE(JSON_EXTRACT(payload, '$.student.studentNo'))=?
            OR JSON_UNQUOTE(JSON_EXTRACT(payload, '$.admission.nicknameAtReceipt')) LIKE ? ESCAPE '!'
            OR CAST(admission_id AS CHAR)=?)""", like)
        params.addAll(listOf(keyword, like, keyword))
    }
    val matching = store.rows(Table.DOCUMENT, conditions.joinToString(" AND ") + " ORDER BY business_date DESC,id DESC",
        *params.toTypedArray()).map { it to store.read<Document>(it) }.filter { filter.status == null || it.second.status == filter.status }
    val valid = matching.filter { it.second.status == "VALID" }
    val received = valid.sumOf { it.second.receivedCents }
    val refunded = valid.sumOf { it.second.refundedCents }
    val subjectTotal = filter.subjectId?.let { subjectId ->
        valid.sumOf { (row, _) -> store.rows(Table.LINE, "document_id=? AND subject_id=?", row.id, subjectId)
            .map { store.read<Line>(it) }.sumOf { if (it.kind in setOf("REFUND", "TRANSFER")) -it.amountCents else it.amountCents } }
    }
    val channelReceived = filter.channelId?.let { channel ->
        valid.filter { it.second.receivedCents > 0 }.sumOf { (_, doc) -> doc.channels.filter { it.channelId == channel }.sumOf { it.amountCents } }
    }
    val channelRefunded = filter.channelId?.let { channel ->
        valid.filter { it.second.refundedCents > 0 }.sumOf { (_, doc) -> doc.channels.filter { it.channelId == channel }.sumOf { it.amountCents } }
    }
    return RecordSelection(matching.map { it.first }, mapOf("receivedCents" to received, "refundedCents" to refunded,
        "netCents" to (received - refunded), "internalCents" to valid.sumOf { it.second.internalCents },
        "subjectCents" to subjectTotal, "channelReceivedCents" to channelReceived, "channelRefundedCents" to channelRefunded))
}

internal fun BillingContext.records(filter: RecordFilters, index: Int, size: Int): Map<String, Any?> {
    val selected = selectRecords(filter, "record:read")
    val result = page(selected.rows, index, size)
    return result + mapOf("items" to (result["items"] as List<*>).filterIsInstance<Row>().map { recordView(it, filter.studentId) },
        "totals" to selected.totals)
}
