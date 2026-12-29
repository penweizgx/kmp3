package com.kmpc.billing.application

import com.kmpc.billing.application.port.read
import com.kmpc.billing.domain.BillingMoney
import com.kmpc.billing.domain.BillingOperationRecordedEvt
import com.kmpc.billing.application.port.BillingStore
import com.kmpc.billing.application.port.Row
import com.kmpc.billing.application.port.Table
import com.kmpc.contracts.port.BillingAdmissionPort
import com.kmpc.contracts.port.BillingSchoolPort
import com.kmpc.contracts.port.BillingStudent
import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.security.AccountPrincipal
import com.kmpc.platform.outbox.OutboxRecorder
import org.springframework.dao.DuplicateKeyException
import org.springframework.security.access.AccessDeniedException
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import java.time.Clock
import java.time.LocalDate
import java.time.YearMonth
import java.util.HexFormat
import java.util.UUID

internal fun fail(code: ErrorCode, reason: String, message: String, conflicts: List<Long> = emptyList()): Nothing =
    throw BizException(code, message, data = mapOf("reason" to reason, "conflictIds" to conflicts))

internal fun invalid(reason: String, message: String): Nothing = fail(ErrorCode.BILLING_INVALID, reason, message)
internal fun missing(): Nothing = fail(ErrorCode.BILLING_NOT_FOUND, "NOT_FOUND", "收费对象不存在")
internal fun conflict(reason: String = "STALE_PREVIEW", ids: List<Long> = emptyList()): Nothing =
    fail(ErrorCode.BILLING_CONFLICT, reason, "收费状态已变化，请复核后重试", ids)
internal fun blocked(reason: String, message: String): Nothing = fail(ErrorCode.BILLING_BLOCKED, reason, message)

internal fun checkMoney(amount: Long, positive: Boolean = false): Long {
    if (amount !in (if (positive) 1L else 0L)..BillingMoney.LIMIT) invalid("AMOUNT_INVALID", "金额超出允许范围")
    return amount
}
internal fun requiredText(text: String?, max: Int = 500): String = text?.trim()?.takeIf { it.length in 1..max }
    ?: invalid("TEXT_REQUIRED", "请填写必要文字，且不超过 ${max} 字")
internal fun requiredConfirmation(confirmed: Boolean) {
    if (!confirmed) invalid("CONFIRMATION_REQUIRED", "请先核对并确认")
}
internal fun parseMonth(value: String): YearMonth = try {
    YearMonth.parse(value).also { if (it.year !in 1971..9998) invalid("MONTH_INVALID", "月份无效") }
} catch (_: java.time.format.DateTimeParseException) {
    invalid("MONTH_INVALID", "月份格式应为 yyyy-MM")
}
internal fun checkVersion(expected: Long?, actual: Long) {
    if (expected != actual) conflict("VERSION_CONFLICT")
}
internal fun <T> page(items: List<T>, page: Int, size: Int): Map<String, Any> {
    if (page < 0 || size !in 1..100) invalid("PAGE_INVALID", "分页参数无效")
    return mapOf("items" to items.drop((page.toLong() * size).coerceAtMost(items.size.toLong()).toInt()).take(size),
        "page" to page, "size" to size, "total" to items.size, "totalPages" to (items.size + size - 1) / size)
}

internal class BillingService(
    val store: BillingStore,
    val school: BillingSchoolPort,
    private val clock: Clock,
    manager: PlatformTransactionManager,
    private val outbox: OutboxRecorder,
    val admissions: BillingAdmissionPort? = null,
) {
    private val transaction = TransactionTemplate(manager).apply {
        isolationLevel = TransactionDefinition.ISOLATION_READ_COMMITTED
    }

    fun campuses(actor: AccountPrincipal): List<Map<String, Any>> = actor.authorities
        .filter { it.startsWith("billing:") }
        .flatMap { permission -> school.campuses(actor, permission).map { it to permission } }
        .groupBy { it.first }
        .map { (campus, grants) ->
            mapOf("id" to campus.id, "name" to campus.name, "timeZone" to campus.timezone.id,
                "today" to LocalDate.now(clock.withZone(campus.timezone)), "permissions" to grants.map { it.second })
        }.sortedBy { it["id"] as Long }

    fun context(actor: AccountPrincipal, campusId: Long) = BillingContext(this, actor, campusId)

    fun parentSummary(campusId: Long, studentId: Long, today: LocalDate): com.kmpc.contracts.port.ParentBillingSummaryView {
        val systemActor = AccountPrincipal(
            accountId = 0L,
            tenantId = null,
            employeeId = null,
            employeeName = null,
            authorities = emptySet(),
            tokenId = "parent-summary",
        )
        return BillingContext(this, systemActor, campusId, todayOverride = today).parentSummary(studentId)
    }

    fun now() = clock.instant()
    fun today(actor: AccountPrincipal, campusId: Long): LocalDate {
        val campus = actor.authorities.asSequence().filter { it.startsWith("billing:") }
            .flatMap { school.campuses(actor, it).asSequence() }.firstOrNull { it.id == campusId }
            ?: throw AccessDeniedException("无收费校区访问权限")
        return LocalDate.now(clock.withZone(campus.timezone))
    }

    fun fingerprint(value: Any): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(store.encode(value).toByteArray(UTF_8)))

    fun emit(event: BillingOperationRecordedEvt) = outbox.record(listOf(event))
    fun <T : Any> write(block: () -> T): T = requireNotNull(transaction.execute { block() })
}

internal data class Effect(
    val entity: Row, val before: Row? = null, val rootId: Long = entity.id, val reason: String? = null,
)

internal class BillingContext(
    val service: BillingService,
    val actor: AccountPrincipal,
    val campusId: Long,
    private val todayOverride: LocalDate? = null,
) {
    val store get() = service.store
    val school get() = service.school
    val actorId get() = actor.employeeId ?: actor.accountId
    val actorName get() = actor.employeeName ?: "账号 ${actor.accountId}"
    val today by lazy { todayOverride ?: service.today(actor, campusId) }

    private val permissions = mutableMapOf<Pair<String, Long?>, Boolean>()
    fun permits(permission: String, clazzId: Long? = null): Boolean = permissions.getOrPut(permission to clazzId) {
        school.permits(actor, "billing:$permission", campusId, clazzId)
    }
    fun requirePermission(permission: String, clazzId: Long? = null) {
        if (!permits(permission, clazzId)) throw AccessDeniedException("无收费操作权限")
    }
    fun requireOne(vararg permissions: String) {
        if (permissions.none { permits(it) }) throw AccessDeniedException("无收费访问权限")
    }
    fun student(studentId: Long, permission: String): BillingStudent {
        requirePermission(permission)
        return school.student(campusId, studentId) ?: missing()
    }
    fun students(clazzId: Long?, keyword: String?, departed: Boolean?, permission: String): List<BillingStudent> {
        if (!permits(permission) && (clazzId != null && !permits(permission, clazzId))) {
            throw AccessDeniedException("无班级收费访问权限")
        }
        if (!permits(permission) && school.campuses(actor, "billing:$permission").none { it.id == campusId }) {
            throw AccessDeniedException("无校区收费访问权限")
        }
        val campusWide = permits(permission)
        return school.students(campusId, clazzId, keyword?.trim()?.takeIf { it.isNotEmpty() },
            if (campusWide) departed else false).filter { campusWide || permits(permission, it.clazzId) }
    }
    fun clazzes(): List<com.kmpc.contracts.port.BillingClazz> {
        today
        return school.clazzes(campusId).filter { clazz ->
            actor.authorities.any { it.startsWith("billing:") && permits(it.removePrefix("billing:"), clazz.id) }
        }
    }
    fun terms(): List<com.kmpc.contracts.port.BillingTerm> {
        requirePermission("campus:read")
        return school.terms(campusId)
    }

    fun configRow(lock: Boolean = false): Row? =
        store.one(Table.CONFIG, "campus_id=?${if (lock) " FOR SHARE" else ""}", campusId)
    fun config(): Settings = configRow()?.let { store.read<Settings>(it) } ?: Settings()
    fun subject(id: Long, lock: Boolean = false): Row =
        store.one(Table.SUBJECT, "campus_id=? AND id=?${if (lock) " FOR SHARE" else ""}", campusId, id) ?: missing()
    fun rate(id: Long, lock: Boolean = false): Row =
        store.one(Table.RATE, "campus_id=? AND id=?${if (lock) " FOR SHARE" else ""}", campusId, id) ?: missing()
    fun account(studentId: Long): Row? =
        store.one(Table.ACCOUNT, "campus_id=? AND student_id=?", campusId, studentId)
    fun lockAccount(studentId: Long): Row {
        val key = mapOf("campus_id" to campusId, "student_id" to studentId)
        store.ensure(Table.ACCOUNT, Account(), key)
        val row = store.one(Table.ACCOUNT, "campus_id=? AND student_id=? FOR UPDATE", campusId, studentId) ?: missing()
        if (store.read<Account>(row).cleared) blocked("ACCOUNT_CLEARED", "学生已完成离校清算")
        return row
    }
    fun touch(account: Row): Row = store.update(Table.ACCOUNT, account, store.read<Account>(account))
    fun record(id: Long): Row = store.one(Table.DOCUMENT, "campus_id=? AND id=?", campusId, id) ?: missing()
    fun line(id: Long): Row = store.one(Table.LINE,
        "id=? AND document_id IN (SELECT id FROM t_billing_document WHERE campus_id=?)", id, campusId) ?: missing()
    fun plans(accountId: Long): List<Row> = store.rows(Table.PLAN, "account_id=? ORDER BY start_on,id", accountId)
    fun lines(accountId: Long, kind: String): List<Row> =
        store.rows(Table.LINE, "account_id=? AND kind=? ORDER BY id", accountId, kind)

    fun receipt(commandId: String): Receipt? {
        if (actor.authorities.none { it.startsWith("billing:") && permits(it.removePrefix("billing:")) }) {
            throw AccessDeniedException("无收费回执访问权限")
        }
        return operation(commandId)?.takeIf { it.actorId == actorId }?.receipt
    }
    private fun operation(commandId: String): Operation? =
        store.one(Table.OPERATION, "campus_id=? AND command_id=?", campusId, commandId)?.let { store.read<Operation>(it) }

    fun command(action: String, commandId: String?, body: Any, block: () -> Effect): Receipt {
        val id = try {
            UUID.fromString(commandId).toString().also { if (it != commandId) invalid("COMMAND_ID_INVALID", "命令 ID 应为标准 UUID") }
        } catch (_: IllegalArgumentException) {
            invalid("COMMAND_ID_INVALID", "命令 ID 应为标准 UUID")
        } catch (_: NullPointerException) {
            invalid("COMMAND_ID_INVALID", "命令 ID 必填")
        }
        val fingerprint = service.fingerprint(listOf(action, body))
        fun existing(): Receipt? {
            val op = operation(id) ?: return null
            if (op.actorId != actorId || op.fingerprint != fingerprint) {
                fail(ErrorCode.BILLING_IDEMPOTENCY_CONFLICT, "COMMAND_ID_REUSED", "命令 ID 已用于其他输入")
            }
            return op.receipt
        }
        return try {
            service.write {
                existing() ?: run {
                    val effect = block()
                    val receipt = Receipt(id, action, effect.entity.id, effect.entity.version, service.now())
                    store.insert(Table.OPERATION,
                        Operation(fingerprint, actorId, actorName, receipt, effect.reason, effect.before?.payload, effect.entity.payload),
                        columns = mapOf("campus_id" to campusId, "command_id" to id, "entity_id" to effect.entity.id, "actor_id" to actorId))
                    service.emit(BillingOperationRecordedEvt(effect.rootId.toString(), receipt.committedAt, campusId, id,
                        action, receipt.entityId, receipt.version, actorId, effect.before?.payload, effect.entity.payload))
                    receipt
                }
            }
        } catch (failure: DuplicateKeyException) {
            existing() ?: throw failure
        } catch (failure: BizException) {
            existing() ?: throw failure
        }
    }

    fun document(account: Row, student: BillingStudent?, kind: String, amount: Long, received: Long = 0,
        refunded: Long = 0, internal: Long = 0, channels: List<ChannelFact> = emptyList(), related: Long? = null,
        reason: String? = null, date: LocalDate = today, admission: AdmissionSnapshot? = null,
    ): Row = store.insert(Table.DOCUMENT,
        Document(student, kind, date, service.now(), actorId, actorName, amount, received, refunded, internal, channels, related, reason, admission = admission),
        columns = mapOf("account_id" to account.id, "student_id" to student?.id, "admission_id" to admission?.id, "campus_id" to campusId,
            "clazz_id" to student?.clazzId, "kind" to kind, "business_date" to date, "operator_id" to actorId, "original_doc_id" to related))

    fun saveLine(line: Line): Row = store.insert(Table.LINE, line, columns = mapOf("account_id" to line.accountId,
        "document_id" to line.recordId, "subject_id" to line.subjectId, "kind" to line.kind, "start_on" to line.startDate,
        "end_on" to line.endDate, "source_line_id" to line.sourceId, "period_month" to line.month, "amount_cents" to line.amountCents))

    fun movement(accountId: Long, documentId: Long, lineId: Long?, amount: Long, from: String, fromId: Long?,
        to: String, toId: Long?, channel: String? = null, sourceMovementId: Long? = null, depositAccountId: Long? = null) {
        if (amount == 0L) return
        checkMoney(amount, positive = true)
        store.insert(Table.MOVEMENT, Movement(amount, from, fromId, to, toId, channel, sourceMovementId),
            columns = mapOf("account_id" to accountId, "document_id" to documentId, "line_id" to lineId,
                "from_kind" to from, "from_id" to fromId, "to_kind" to to, "to_id" to toId,
                "channel_id" to channel, "deposit_account_id" to depositAccountId, "source_movement_id" to sourceMovementId, "amount_cents" to amount))
    }

    fun payments(payments: List<Payment>, settings: Settings = config()): List<ChannelFact> {
        if (payments.size > 30 || payments.map { it.channelId }.distinct().size != payments.size) {
            invalid("CHANNEL_INVALID", "渠道重复或数量超限")
        }
        return payments.map { value ->
            val channel = settings.channels.singleOrNull { it.id == value.channelId && it.active }
                ?: invalid("CHANNEL_INACTIVE", "收款渠道不可用")
            ChannelFact(channel.id, channel.name, checkMoney(value.amountCents, positive = true))
        }
    }
}
