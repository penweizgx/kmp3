package com.kmpc.billing.application

import com.kmpc.billing.application.port.read
import com.kmpc.billing.domain.BillingMoney
import com.kmpc.billing.application.port.Row
import com.kmpc.billing.application.port.Table
import java.time.temporal.ChronoUnit

internal data class BalanceLot(val id: Long, val subjectId: Long, val remaining: Long)

internal fun BillingContext.balanceLots(accountId: Long, subjectId: Long? = null): List<BalanceLot> {
    val transfers = store.rows(Table.MOVEMENT,
        "account_id=? AND (to_kind='BALANCE' OR from_kind='BALANCE') ORDER BY id", accountId)
        .map { it.id to store.read<Movement>(it) }
    val used = transfers.filter { it.second.fromKind == "BALANCE" }.groupingBy { it.second.sourceMovementId }
        .fold(0L) { sum, row -> sum + row.second.amountCents }
    return transfers.mapNotNull { (id, move) ->
        val target = move.toId ?: return@mapNotNull null
        if (move.toKind != "BALANCE" || subjectId != null && target != subjectId) return@mapNotNull null
        val remaining = move.amountCents - (used[id] ?: 0L)
        check(remaining >= 0L)
        BalanceLot(id, target, remaining).takeIf { remaining > 0 }
    }
}

internal fun BillingContext.useBalance(accountId: Long, documentId: Long, lineId: Long?, subjectId: Long,
    amount: Long, to: String, target: Long?, channel: String? = null) {
    if (amount == 0L) return
    var remaining = amount
    balanceLots(accountId, subjectId).forEach { lot ->
        val used = minOf(remaining, lot.remaining)
        movement(accountId, documentId, lineId, used, "BALANCE", subjectId, to, target, channel, lot.id)
        remaining -= used
    }
    if (remaining != 0L) blocked("BALANCE_INSUFFICIENT", "可用余额不足")
}

private data class DepositTotals(val applied: Long, val refunded: Long, val retained: Long, val pending: Long, val remaining: Long) {
    val available get() = remaining - pending
}

private fun BillingContext.depositTotals(row: Row): DepositTotals {
    val item = store.read<Line>(row)
    if (item.kind != "DEPOSIT") missing()
    val moves = store.rows(Table.MOVEMENT,
        "(account_id=? OR deposit_account_id=?) AND ((from_kind='DEPOSIT' AND from_id=?) OR (to_kind='DEPOSIT' AND to_id=?))",
        item.accountId, item.accountId, row.id, row.id).map { store.read<Movement>(it) }
    val used = moves.filter { it.fromKind == "DEPOSIT" }
    val applied = used.filter { it.toKind == "LINE" }.sumOf { it.amountCents } -
        moves.filter { it.fromKind == "LINE" }.sumOf { it.amountCents }
    val refunded = used.filter { it.toKind == "EXTERNAL" }.sumOf { it.amountCents }
    val retained = used.filter { it.toKind == "RETENTION" }.sumOf { it.amountCents }
    val pending = childLines(row.id).filter { it.retentionStatus == "PENDING" }.sumOf { it.amountCents }
    return DepositTotals(applied, refunded, retained, pending, item.amountCents - applied - refunded - retained)
}

internal fun BillingContext.depositAvailable(row: Row): Long = depositTotals(row).available

internal fun BillingContext.depositRemaining(row: Row): Long = depositTotals(row).remaining

internal fun BillingContext.allDeposits(): List<Row> = store.rows(Table.LINE,
    "kind='DEPOSIT' AND document_id IN (SELECT id FROM t_billing_document WHERE campus_id=?) ORDER BY id DESC", campusId)

internal fun BillingContext.depositView(row: Row, knownStudentId: Long? = null): Map<String, Any?> {
    val item = store.read<Line>(row)
    val doc = store.read<Document>(record(item.recordId))
    val totals = depositTotals(row)
    val retentions = store.rows(Table.LINE, "kind='RETENTION' AND source_line_id=? ORDER BY id DESC", row.id).map {
        val fact = store.read<Line>(it)
        mapOf("id" to it.id, "version" to it.version, "amountCents" to fact.amountCents, "status" to fact.retentionStatus,
            "reason" to fact.adjustmentReason, "decisionReason" to fact.decisionReason, "requestedBy" to fact.requestedBy,
            "decidedBy" to fact.decidedBy)
    }
    val identity = sourceView(doc, knownStudentId)
    val linkedId = (identity["admission"] as? Map<*, *>)?.get("linkedStudentId") as? Long ?: doc.student?.id
    val block = when {
        linkedId == null -> "UNLINKED"
        !permits("charge:write") -> "NO_ACCESS"
        totals.available <= 0 -> "NO_AVAILABLE"
        school.student(campusId, linkedId)?.let { !it.departed } != true -> "STUDENT_INELIGIBLE"
        else -> null
    }
    return identity + mapOf("id" to row.id, "version" to row.version, "recordId" to item.recordId, "applyBlock" to block,
        "receivedDate" to doc.businessDate, "amountCents" to item.amountCents, "reason" to doc.reason,
        "appliedCents" to totals.applied, "refundedCents" to totals.refunded, "retainedCents" to totals.retained,
        "pendingCents" to totals.pending, "remainingCents" to totals.remaining, "availableCents" to totals.available,
        "status" to when { totals.remaining == 0L -> "CLOSED"; totals.pending > 0 -> "PENDING"; else -> "OPEN" },
        "needsAttention" to (totals.remaining > 0 && ChronoUnit.DAYS.between(doc.businessDate, today) >= config().depositNoticeDays),
        "retentions" to retentions)
}

private data class StudentDepositCommand(
    val commandId: String,
    val studentId: Long,
    val amountCents: Long,
    val channels: List<Payment>,
    val reason: String,
    val confirmed: Boolean,
)

internal fun BillingContext.receiveDeposit(input: DepositInput): Receipt {
    requirePermission("charge:write")
    if ((input.studentId == null) == (input.admissionId == null) ||
        (input.admissionId == null) != (input.admissionVersion == null)) {
        invalid("DEPOSIT_SOURCE_INVALID", "请选择一个收款对象并核对版本")
    }
    val request = input.studentId?.let {
        StudentDepositCommand(input.commandId, it, input.amountCents, input.channels, input.reason, input.confirmed)
    } ?: input
    return command("RECEIVE_DEPOSIT", input.commandId, request) {
        requiredConfirmation(input.confirmed)
        val student = input.studentId?.let { student(it, "charge:write") }
        if (student?.departed == true) blocked("STUDENT_DEPARTED", "已离校学生不能新办预收")
        val settings = configRow(lock = true)?.let { store.read<Settings>(it) } ?: Settings()
        if (!settings.depositsEnabled) blocked("DEPOSIT_DISABLED", "校区已关闭新收预收款")
        val admission = input.admissionId?.let { id ->
            val candidate = service.admissions?.find(campusId, id, today, lock = true) ?: missing()
            checkVersion(input.admissionVersion, candidate.version)
            if (candidate.stage !in setOf("PHONE", "VISIT", "INTENT") || candidate.studentId != null) {
                blocked("ADMISSION_NOT_ELIGIBLE", "预约当前不能新收诚意金")
            }
            AdmissionSnapshot(id, candidate.nickname)
        }
        val account = if (student != null) lockAccount(student.id) else admissionAccount(requireNotNull(admission).id)
        val amount = checkMoney(input.amountCents, positive = true)
        val channels = payments(input.channels, settings)
        if (channels.sumOf { it.amountCents } != amount) invalid("DEPOSIT_MISMATCH", "渠道合计须等于预收金额")
        val reason = requiredText(input.reason)
        val doc = document(account, student, "DEPOSIT", amount, received = amount, channels = channels, reason = reason, admission = admission)
        val deposit = saveLine(Line(account.id, doc.id, "DEPOSIT", amount))
        channels.forEach { movement(account.id, doc.id, deposit.id, it.amountCents, "EXTERNAL", null, "DEPOSIT", deposit.id, it.channelId) }
        touch(account)
        Effect(deposit, rootId = account.id, reason = reason)
    }
}

internal fun BillingContext.requestRetention(depositId: Long, input: RetentionInput): Receipt {
    requirePermission("deposit:retain")
    return command("REQUEST_RETENTION", input.commandId, listOf(depositId, input)) {
        requiredConfirmation(input.confirmed)
        val original = store.read<Line>(line(depositId))
        if (original.kind != "DEPOSIT") missing()
        val owner = store.read<Document>(record(original.recordId))
        val account = lockDepositAccount(owner, original.accountId, "deposit:retain")
        val source = line(depositId)
        checkVersion(input.expectedVersion, source.version)
        if (checkMoney(input.amountCents, positive = true) > depositAvailable(source)) blocked("DEPOSIT_INSUFFICIENT", "预收可用余款不足")
        val reason = requiredText(input.reason)
        val application = saveLine(Line(account.id, original.recordId, "RETENTION", input.amountCents,
            sourceId = source.id, adjustmentReason = reason, retentionStatus = "PENDING", requestedBy = actorId))
        store.update(Table.LINE, source, original)
        touch(account)
        Effect(application, rootId = account.id, reason = reason)
    }
}

internal fun BillingContext.decideRetention(retentionId: Long, input: RetentionDecision): Receipt {
    requirePermission("deposit:approve")
    return command("DECIDE_RETENTION", input.commandId, listOf(retentionId, input)) {
        requiredConfirmation(input.confirmed)
        val application = store.read<Line>(line(retentionId))
        if (application.kind != "RETENTION") missing()
        val owner = store.read<Document>(record(application.recordId))
        val account = lockDepositAccount(owner, application.accountId, "deposit:approve")
        val row = line(retentionId)
        val current = store.read<Line>(row)
        checkVersion(input.expectedVersion, row.version)
        if (current.retentionStatus != "PENDING") blocked("RETENTION_ALREADY_DECIDED", "申请已处理")
        if (current.requestedBy == actorId) blocked("RETENTION_SELF_APPROVAL", "由另一名获授权人员审批留存")
        val reason = requiredText(input.reason)
        val source = line(current.sourceId ?: missing())
        val original = store.read<Line>(source)
        if (input.approved) {
            val doc = document(account, owner.student, "RETENTION", current.amountCents, internal = current.amountCents,
                related = original.recordId, reason = reason, admission = owner.admission)
            movement(account.id, doc.id, row.id, current.amountCents, "DEPOSIT", source.id, "RETENTION", row.id)
        }
        val changed = store.update(Table.LINE, row, current.copy(retentionStatus = if (input.approved) "APPROVED" else "REJECTED",
            decisionReason = reason, decidedBy = actorId))
        store.update(Table.LINE, source, original)
        touch(account)
        Effect(changed, row, account.id, reason)
    }
}

internal data class MonthAllowance(val month: String, val amountCents: Long, val processedCents: Long) {
    val remainingCents get() = amountCents - processedCents
}

internal fun lineAllowances(original: Line, children: List<Line>): List<MonthAllowance> {
    val months = original.originalPeriod?.months().orEmpty()
    if (months.isEmpty()) return emptyList()
    val allocated = BillingMoney.allocate(original.amountCents, months.size)
    return months.mapIndexed { i, month ->
        val key = month.toString()
        val amount = allocated[i] + children.filter { it.kind == "SUPPLEMENT" && (it.month == key || it.month == null && i == months.lastIndex) }
            .sumOf { it.amountCents }
        val used = children.filter { it.month == key && it.kind in setOf("REFUND", "TRANSFER") }.sumOf { it.amountCents }
        MonthAllowance(key, amount, used)
    }
}

internal data class DispositionPreview(
    val previewToken: String, val remainingCents: Long, val monthRemainingCents: Long?, val restoreBalanceCents: Long,
    val restoreDepositCents: Long, val externalRefundCents: Long, val transferCents: Long,
    val depositSources: List<Map<String, Long>>, val warnings: List<ChargeWarning> = emptyList(),
    val transferExternalCents: Long = 0, val transferBalanceCents: Long = 0,
    val transferDeposits: List<DepositAllocation> = emptyList(),
)
private data class DispositionSource(val studentId: Long?, val row: Row?, val item: Line?, val document: Document? = null)

private fun DispositionInput.permission() = when (kind) {
    "REFUND" -> "refund:write"
    "TRANSFER" -> "fund:transfer"
    else -> invalid("DISPOSITION_KIND_INVALID", "处置方式无效")
}

private fun BillingContext.dispositionSource(input: DispositionInput): DispositionSource {
    requirePermission(input.permission())
    return when (input.source) {
        "BALANCE" -> DispositionSource(student(input.sourceId, input.permission()).id, null, null)
        "LINE", "DEPOSIT" -> {
            val row = line(input.sourceId)
            val item = store.read<Line>(row)
            if (item.kind != (if (input.source == "LINE") "CHARGE" else "DEPOSIT")) missing()
            val source = store.read<Document>(record(item.recordId))
            DispositionSource(source.student?.id, row, item, source)
        }
        else -> invalid("DISPOSITION_SOURCE_INVALID", "处置来源无效")
    }
}

internal fun BillingContext.previewDisposition(input: DispositionInput): DispositionPreview =
    quoteDisposition(input, dispositionSource(input))

private fun BillingContext.quoteDisposition(input: DispositionInput, source: DispositionSource): DispositionPreview {
    val amount = checkMoney(input.amountCents, positive = true)
    if (input.source != "LINE" && (!input.depositRestores.isNullOrEmpty() || input.newEndDate != null || input.month != null)) {
        invalid("DISPOSITION_SOURCE_INVALID", "仅原收费明细支持预收来源恢复、月份及调期")
    }
    val row = source.row
    val item = source.item
    val value = when (input.source) {
        "BALANCE" -> {
            val subjectId = input.subjectId ?: invalid("BALANCE_SUBJECT_REQUIRED", "请选择余额所属项目")
            subject(subjectId)
            val remaining = account(source.studentId ?: missing())?.let { balanceLots(it.id, subjectId).sumOf(BalanceLot::remaining) } ?: 0L
            if (input.kind != "REFUND") invalid("DISPOSITION_KIND_INVALID", "余额仅可实退")
            DispositionPreview("", remaining, null, 0, 0, amount, 0, emptyList())
        }
        "DEPOSIT" -> {
            if (input.kind != "REFUND") invalid("DEPOSIT_TRANSFER_VIA_CHARGE", "预收转用请在实际收费时选择")
            DispositionPreview("", depositAvailable(row ?: missing()), null, 0, 0, amount, 0, emptyList())
        }
        else -> {
            val charge = item ?: missing()
            val children = childLines(row?.id ?: missing())
            val supp = children.filter { it.kind == "SUPPLEMENT" }.sumOf { it.amountCents }
            val disposals = children.filter { it.kind in setOf("REFUND", "TRANSFER") }
            val remaining = charge.amountCents + supp - disposals.sumOf { it.amountCents }
            val allowances = lineAllowances(charge, children)
            val month = if (allowances.isEmpty()) null else input.month ?: allowances.singleOrNull()?.month
                ?: invalid("MONTH_REQUIRED", "请选择对应的原服务月份")
            val monthRemaining = month?.let { key -> allowances.singleOrNull { it.month == key }?.remainingCents
                ?: invalid("MONTH_INVALID", "月份不在原服务期间") }
            val restoreRemaining = charge.balanceCents - disposals.sumOf { it.restoreBalanceCents + it.transferBalanceCents }
            val extRemaining = charge.externalCents + supp - disposals.sumOf { it.externalRefundCents + it.transferExternalCents }
            val depositSources = charge.deposits.map { deposit -> mapOf("depositId" to deposit.depositId, "availableCents" to
                (deposit.amountCents - disposals.flatMap { it.restoreDeposits + it.transferDeposits }.filter { it.depositId == deposit.depositId }.sumOf { it.amountCents })) }
            if (input.kind == "TRANSFER") {
                if (!input.depositRestores.isNullOrEmpty()) invalid("DEPOSIT_RESTORE_INVALID", "结转只转入余额")
                val externalUsed = minOf(amount, extRemaining)
                val balanceUsed = minOf(amount - externalUsed, restoreRemaining)
                var depositUsed = amount - externalUsed - balanceUsed
                val taken = depositSources.mapNotNull { source ->
                    val use = minOf(depositUsed, source.getValue("availableCents"))
                    depositUsed -= use
                    if (use > 0) DepositAllocation(source.getValue("depositId"), use) else null
                }
                if (depositUsed != 0L) blocked("DISPOSITION_LIMIT", "处理金额超过原始资金来源余量")
                DispositionPreview("", remaining, monthRemaining, 0, 0, 0, amount, depositSources,
                    transferExternalCents = externalUsed, transferBalanceCents = balanceUsed, transferDeposits = taken)
            } else {
                val restore = input.depositRestores.orEmpty()
                if (restore.map { it.depositId }.distinct().size != restore.size || restore.any { allocation ->
                        checkMoney(allocation.amountCents, positive = true) >
                            (depositSources.firstOrNull { it["depositId"] == allocation.depositId }?.get("availableCents") ?: 0L)
                    }) blocked("DEPOSIT_RESTORE_EXCEEDED", "预收恢复金额超过原来源余量")
                val breakdown = try {
                    BillingMoney.refund(amount, restoreRemaining, restore.sumOf { it.amountCents }, extRemaining)
                } catch (_: IllegalArgumentException) {
                    blocked("REFUND_SOURCE_MISMATCH", "请核对可恢复的抵扣、预收及实退金额")
                }
                DispositionPreview("", remaining, monthRemaining, breakdown.restoreBalance, breakdown.restoreDeposit,
                    breakdown.external, 0, depositSources)
            }
        }
    }
    if (amount > value.remainingCents || value.monthRemainingCents?.let { amount > it } == true) {
        blocked("DISPOSITION_LIMIT", "处理金额超过原单或原月份剩余额度")
    }
    val accountVersion = source.item?.let { store.one(Table.ACCOUNT, "campus_id=? AND id=?", campusId, it.accountId)?.version }
        ?: source.studentId?.let { account(it)?.version }
    val restoreVersions = input.depositRestores.orEmpty().map { line(it.depositId).version }
    return value.copy(previewToken = service.fingerprint(listOf(input.copy(commandId = null, previewToken = null, confirmed = false),
        value, source.row?.version, accountVersion, restoreVersions, configRow()?.version)))
}

internal fun BillingContext.saveDisposition(input: DispositionInput): Receipt {
    requirePermission(input.permission())
    return command("DISPOSE_FUNDS", input.commandId, input) {
        val source = dispositionSource(input)
        configRow(lock = true)
        val account = if (source.document != null && source.item != null) {
            lockDepositAccount(source.document, source.item.accountId, input.permission())
        } else {
            lockAccount(student(source.studentId ?: missing(), input.permission()).id)
        }
        val current = dispositionSource(input)
        val result = executeDisposition(input, account, current)
        touch(account)
        result
    }
}

internal fun BillingContext.monthDisposition(input: DispositionInput, account: Row, studentId: Long, subjectId: Long, month: String): Effect {
    val source = dispositionSource(input)
    val original = source.item ?: missing()
    if (source.studentId != studentId || original.subjectId != subjectId || input.month != month || original.accountId != account.id) {
        invalid("MONTH_SOURCE_MISMATCH", "退款必须关联同月、同项目和同学生的收费明细")
    }
    val preview = quoteDisposition(input, source)
    return executeDisposition(input.copy(previewToken = preview.previewToken, confirmed = true), account, source)
}

private fun BillingContext.executeDisposition(input: DispositionInput, account: Row, source: DispositionSource): Effect {
    requiredConfirmation(input.confirmed)
    val restoreIds = input.depositRestores.orEmpty().map { it.depositId }
    val originalIds = source.item?.deposits.orEmpty().map { it.depositId }.toSet()
    if (restoreIds.any { it !in originalIds }) blocked("DEPOSIT_RESTORE_EXCEEDED", "预收恢复金额超过原来源余量")
    val extras = lockExtraDepositAccounts(account.id, restoreIds)
    val quote = quoteDisposition(input, source)
    if (input.previewToken != quote.previewToken) conflict()
    if (input.source == "LINE" && input.kind == "REFUND" &&
        quote.depositSources.any { (it["availableCents"] ?: 0) > 0 } && input.depositRestores == null) {
        invalid("DEPOSIT_RESTORE_REQUIRED", "请明确校对本次恢复预收金额")
    }
    val reason = requiredText(input.reason)
    val student = source.studentId?.let { student(it, input.permission()) }
    val channels = if (quote.externalRefundCents > 0) {
        val channelId = input.channelId ?: invalid("REFUND_CHANNEL_REQUIRED", "请填写实退渠道")
        val channel = config().channels.singleOrNull { it.id == channelId } ?: invalid("CHANNEL_INVALID", "实退渠道不存在")
        val date = input.refundDate ?: invalid("REFUND_DATE_REQUIRED", "请填写实退日期")
        val originalDate = source.item?.let { store.read<Document>(record(it.recordId)).businessDate }
        if (date > today || originalDate != null && date < originalDate) invalid("REFUND_DATE_INVALID", "实退日期超出允许范围")
        listOf(ChannelFact(channel.id, channel.name, quote.externalRefundCents))
    } else emptyList()
    val doc = document(account, student, input.kind, input.amountCents, refunded = quote.externalRefundCents,
        internal = quote.restoreBalanceCents + quote.restoreDepositCents + quote.transferCents, channels = channels,
        related = source.item?.recordId, reason = reason, date = if (channels.isNotEmpty()) input.refundDate ?: today else today,
        admission = source.document?.admission)
    val subjectId = source.item?.subjectId ?: input.subjectId
    val disposition = saveLine(Line(account.id, doc.id, input.kind, input.amountCents, subjectId, source.item?.subjectName,
        source.item?.rateId, source.item?.rateName, sourceId = source.row?.id, month = input.month
            ?: source.item?.originalPeriod?.months()?.singleOrNull()?.toString(),
        restoreBalanceCents = quote.restoreBalanceCents, restoreDeposits = input.depositRestores.orEmpty(),
        transferredCents = quote.transferCents, externalRefundCents = quote.externalRefundCents,
        transferExternalCents = quote.transferExternalCents, transferBalanceCents = quote.transferBalanceCents,
        transferDeposits = quote.transferDeposits))
    val channel = channels.firstOrNull()?.channelId
    when (input.source) {
        "BALANCE" -> useBalance(account.id, doc.id, disposition.id, subjectId ?: missing(), input.amountCents, "EXTERNAL", null, channel)
        "DEPOSIT" -> movement(account.id, doc.id, disposition.id, quote.externalRefundCents, "DEPOSIT", input.sourceId, "EXTERNAL", null, channel)
        else -> {
            movement(account.id, doc.id, disposition.id, quote.restoreBalanceCents + quote.transferCents, "LINE",
                input.sourceId, "BALANCE", subjectId)
            movement(account.id, doc.id, disposition.id, quote.externalRefundCents, "LINE", input.sourceId, "EXTERNAL", null, channel)
            input.depositRestores.orEmpty().forEach {
                val originalDeposit = line(it.depositId)
                val original = store.read<Line>(originalDeposit)
                movement(account.id, doc.id, disposition.id, it.amountCents, "LINE", input.sourceId, "DEPOSIT", it.depositId,
                    depositAccountId = original.accountId.takeIf { id -> id != account.id })
                store.update(Table.LINE, originalDeposit, original)
            }
        }
    }
    if (source.row != null && source.item != null) {
        if (input.newEndDate != null) {
            requirePermission("charge:adjust")
            changeCoverage(source.row, source.item, input.newEndDate)
        } else {
            store.update(Table.LINE, source.row, source.item)
        }
    }
    extras.forEach { touch(it) }
    return Effect(doc, rootId = account.id, reason = reason)
}
