package com.kmpc.billing.application

import com.kmpc.billing.application.port.read
import com.kmpc.billing.application.port.Row
import com.kmpc.billing.application.port.Table

internal val partialMonthModes = setOf("FULL", "HALF", "ATTENDANCE_DAYS", "MANUAL")

internal fun BillingContext.catalog(): Map<String, Any> {
    requireOne("campus:read", "settings:write")
    val config = configRow()
    val settings = config?.let { store.read<Settings>(it) } ?: Settings()
    val openDeposits = allDeposits().map { depositRemaining(it) }.filter { it > 0 }
    return mapOf("settings" to with(settings) {
        mapOf("version" to (config?.version ?: 0L), "channels" to channels, "renewalNoticeDays" to renewalNoticeDays,
            "depositsEnabled" to depositsEnabled, "balanceReminder" to balanceReminder, "depositNoticeDays" to depositNoticeDays,
            "partialMonthMode" to partialMonthMode, "openDepositCount" to openDeposits.size,
            "openDepositCents" to openDeposits.sum())
    }, "subjects" to store.rows(Table.SUBJECT, "campus_id=? ORDER BY id", campusId).map { subjectView(it) })
}

private fun BillingContext.subjectView(row: Row): Map<String, Any?> {
    val plans = store.rows(Table.PLAN, "subject_id=? AND start_on<=? AND (end_on IS NULL OR end_on>=?)",
        row.id, today, today).map { store.read<Plan>(it) }.filter { it.active }
    val rates = store.rows(Table.RATE, "campus_id=? AND subject_id=? ORDER BY id", campusId, row.id)
        .map { rate -> rateView(rate, plans.filter { it.rateId == rate.id }.map(Plan::studentId).distinct().size) }
    val pending = store.monthReferences(row.id).filter { month ->
        val review = store.decode(month.payload, MonthReview::class.java)
        kotlin.math.abs(review.suggestedCents - review.processedCents) > review.resolvedCents
    }
    val input = store.read<SubjectInput>(row)
    return with(input) { mapOf("id" to row.id, "version" to row.version, "name" to name, "kind" to kind,
        "collectionTiming" to collectionTiming, "attendanceLinked" to attendanceLinked, "leavePolicy" to leavePolicy,
        "leaveThresholdDays" to leaveThresholdDays, "refundMode" to refundMode, "dailyRefundCents" to dailyRefundCents,
        "postChargeMode" to postChargeMode, "dailyChargeCents" to dailyChargeCents, "active" to active,
        "usageCount" to plans.map(Plan::studentId).distinct().size, "rates" to rates,
        "pendingMonthCount" to pending.size, "pendingStudentCount" to pending.map { it.accountId }.distinct().size,
        "affectedMonths" to pending.map { it.month }.distinct().sorted()) }
}

private fun BillingContext.rateView(row: Row, use: Int): Map<String, Any?> {
    val input = store.read<RateInput>(row)
    return with(input) { mapOf("id" to row.id, "version" to row.version, "subjectId" to subjectId,
        "name" to name, "amountCents" to amountCents, "unit" to unit, "dailyRefundCents" to dailyRefundCents,
        "active" to active, "usageCount" to use) }
}

internal fun BillingContext.saveSettings(input: Settings): Receipt {
    requirePermission("settings:write")
    return command("CONFIGURE_CAMPUS", input.commandId, input) {
        requiredConfirmation(input.confirmed)
        if (input.channels.isEmpty() || input.channels.size > 30 ||
            input.channels.map { it.id }.distinct().size != input.channels.size ||
            input.channels.any { !it.id.matches(Regex("[A-Za-z0-9_-]{1,40}")) || it.name.trim().length !in 1..40 } ||
            input.renewalNoticeDays !in 0..365 || input.depositNoticeDays !in 0..365 ||
            input.partialMonthMode !in partialMonthModes) invalid("SETTINGS_INVALID", "设置值无效")
        store.ensure(Table.CONFIG, Settings(), mapOf("campus_id" to campusId))
        val current = store.one(Table.CONFIG, "campus_id=? FOR UPDATE", campusId) ?: missing()
        checkVersion(input.expectedVersion, current.version)
        val previous = store.read<Settings>(current)
        val retained = previous.channels.filter { old -> input.channels.none { it.id == old.id } }.map { it.copy(active = false) }
        val value = input.copy(channels = input.channels.map { it.copy(name = it.name.trim()) } + retained,
            commandId = null, expectedVersion = null, confirmed = false)
        if (value.channels.size > 30) invalid("CHANNEL_LIMIT", "历史及当前渠道合计不能超过 30")
        Effect(store.update(Table.CONFIG, current, value), current)
    }
}

internal fun BillingContext.saveSubject(input: SubjectInput): Receipt {
    requirePermission("settings:write")
    return command("DEFINE_SUBJECT", input.commandId, input) {
        val value = input.copy(name = requiredText(input.name, 64), id = null, expectedVersion = null, commandId = null, confirmed = false)
        if (value.kind !in setOf("TIME", "QUANTITY")) invalid("SUBJECT_KIND_INVALID", "收费方式无效")
        val normalized = if (value.kind == "QUANTITY") {
            value.copy(collectionTiming = null, attendanceLinked = false, leavePolicy = null, leaveThresholdDays = null,
                refundMode = null, dailyRefundCents = null, postChargeMode = null, dailyChargeCents = null)
        } else {
            if (value.collectionTiming !in setOf("ADVANCE", "AFTER")) invalid("TIMING_REQUIRED", "请选择收费时机")
            if (value.collectionTiming == "ADVANCE" && value.attendanceLinked) {
                if (value.leavePolicy !in setOf("ANY", "CONSECUTIVE", "MANUAL") ||
                    (value.leavePolicy == "CONSECUTIVE" && (value.leaveThresholdDays ?: 0) !in 1..31) ||
                    value.refundMode !in setOf("FIXED", "PRORATED", "MANUAL")) invalid("REFUND_RULE_INVALID", "退费规则无效")
                if (value.refundMode == "FIXED") checkMoney(value.dailyRefundCents
                    ?: invalid("DAILY_REFUND_REQUIRED", "请填写项目日退金额"))
                value.copy(postChargeMode = null, dailyChargeCents = null,
                    leaveThresholdDays = value.leaveThresholdDays.takeIf { value.leavePolicy == "CONSECUTIVE" },
                    dailyRefundCents = value.dailyRefundCents.takeIf { value.refundMode == "FIXED" })
            } else {
                val postMode = value.postChargeMode.takeIf { value.collectionTiming == "AFTER" }
                if (postMode != null && postMode !in setOf("FIXED", "ATTENDED_DAYS", "MANUAL")) {
                    invalid("POST_CHARGE_RULE_INVALID", "事后收规则无效")
                }
                if (postMode == "ATTENDED_DAYS") {
                    if (!value.attendanceLinked) invalid("ATTENDANCE_REQUIRED", "实到计价需关联考勤")
                    checkMoney(value.dailyChargeCents ?: invalid("DAILY_CHARGE_REQUIRED", "请填写日价"))
                }
                value.copy(leavePolicy = null, leaveThresholdDays = null, refundMode = null, dailyRefundCents = null,
                    postChargeMode = postMode, dailyChargeCents = value.dailyChargeCents.takeIf { postMode == "ATTENDED_DAYS" })
            }
        }
        val old = input.id?.let { store.one(Table.SUBJECT, "campus_id=? AND id=? FOR UPDATE", campusId, it) ?: missing() }
        if (old == null) {
            Effect(store.insert(Table.SUBJECT, normalized, columns = mapOf("campus_id" to campusId)))
        } else {
            checkVersion(input.expectedVersion, old.version)
            requiredConfirmation(input.confirmed)
            if (store.read<SubjectInput>(old).kind != normalized.kind &&
                store.rows(Table.RATE, "subject_id=? LIMIT 1", old.id).isNotEmpty()) {
                blocked("SUBJECT_KIND_IN_USE", "已有标准的项目不能修改计费方式")
            }
            Effect(store.update(Table.SUBJECT, old, normalized), old)
        }
    }
}

internal fun BillingContext.saveRate(input: RateInput): Receipt {
    requirePermission("settings:write")
    return command("DEFINE_RATE", input.commandId, input) {
        val subjectRow = subject(input.subjectId, lock = true)
        val subject = store.read<SubjectInput>(subjectRow)
        val units = if (subject.kind == "TIME") setOf("DAY", "MONTH", "QUARTER", "TERM") else setOf("PIECE", "SET", "TIME")
        if (input.unit !in units) invalid("UNIT_INVALID", "收费单位和项目类型不匹配")
        checkMoney(input.amountCents)
        input.dailyRefundCents?.let { if (subject.refundMode != "FIXED") invalid("REFUND_RULE_INVALID", "当前项目未使用固定日退额") else checkMoney(it) }
        val value = input.copy(name = requiredText(input.name, 64), id = null, commandId = null, expectedVersion = null, confirmed = false)
        val old = input.id?.let {
            store.one(Table.RATE, "campus_id=? AND subject_id=? AND id=? FOR UPDATE", campusId, input.subjectId, it) ?: missing()
        }
        if (old == null) {
            Effect(store.insert(Table.RATE, value, columns = mapOf("campus_id" to campusId, "subject_id" to input.subjectId)),
                rootId = subjectRow.id)
        } else {
            checkVersion(input.expectedVersion, old.version)
            requiredConfirmation(input.confirmed)
            Effect(store.update(Table.RATE, old, value), old, subjectRow.id)
        }
    }
}
