package com.kmpc.orgstructure.application.command

import com.kmpc.contracts.security.AccountPrincipal
import com.kmpc.orgstructure.application.query.CAMPUS_LIFECYCLE
import com.kmpc.orgstructure.application.query.CampusCalendarAccess
import com.kmpc.orgstructure.application.query.CampusCalendarFacts
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarAccessException
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarAction
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarAudit
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarAuditAction
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarCampus
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarConflictException
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarDefinition
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarLifecycle
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarOrganization
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarPreviewRecord
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarPreviewResult
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarReceipt
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarRuleException
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarSelection
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarSnapshot
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarStore
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarPublicReader
import com.kmpc.orgstructure.domain.calendar.v2.invalidCalendarField
import com.kmpc.orgstructure.domain.calendar.v2.normalizeCalendarText
import com.kmpc.orgstructure.domain.calendar.v2.planCampusCalendarChange
import com.kmpc.orgstructure.domain.calendar.v2.toCampusDefinition
import com.kmpc.orgstructure.domain.event.CampusCalendarEffectiveChange
import com.kmpc.orgstructure.domain.event.CampusEffectiveCalendarChangedEvt
import com.kmpc.orgstructure.domain.event.toEffectiveInfo
import com.kmpc.orgstructure.domain.port.CalendarMutationLock
import com.kmpc.platform.domain.id.IdGenerator
import com.kmpc.platform.outbox.OutboxEventCodec
import com.kmpc.platform.outbox.OutboxRecorder
import org.springframework.transaction.support.TransactionOperations
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.security.MessageDigest
import java.security.SecureRandom
import java.sql.Connection
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Base64
import java.util.HexFormat

data class CampusCalendarPreviewCommand(
    val action: CampusCalendarAction,
    val selection: CampusCalendarSelection,
    val definition: CampusCalendarDefinition?,
    val checkDefinitionRevision: Boolean,
    val expectedDefinitionRevision: Long?,
)

data class CampusCalendarConfirmation(
    val previewToken: String,
    val overwriteConfirmed: Boolean,
    val historyConfirmed: Boolean,
    val operationReason: String?,
)

open class CampusCalendarChangeService(
    private val access: CampusCalendarAccess,
    private val organization: CampusCalendarOrganization,
    private val store: CampusCalendarStore,
    private val facts: CampusCalendarFacts,
    private val national: NationalCalendarPublicReader,
    private val tenantLock: CalendarMutationLock,
    private val outbox: OutboxRecorder,
    private val codec: OutboxEventCodec,
    private val ids: IdGenerator,
    private val clock: Clock,
    private val previewTtl: Duration = Duration.ofMinutes(10),
    private val transactions: TransactionOperations,
    private val prepareYears: (Collection<Int>) -> Unit = {},
) {
    private val random = SecureRandom()

    open fun preview(
        principal: AccountPrincipal,
        campusId: Long,
        command: CampusCalendarPreviewCommand,
    ): CampusCalendarPreviewResult {
        val scope = access.scope(principal)
        scope.requireEdit(command.action)
        val replacement = when (command.action) {
            CampusCalendarAction.SET -> command.definition?.normalize()
                ?: invalidCalendarField("definition", "请选择校区日期类型")
            CampusCalendarAction.DELETE -> {
                if (command.definition != null) invalidCalendarField("definition", "删除操作不接受新定义")
                null
            }
        }
        val candidates = command.selection.candidates()
        if (command.checkDefinitionRevision && candidates.size != 1) {
            invalidCalendarField("expectedDefinitionRevision", "详情修订仅适用于单日")
        }
        prepareYears(candidates.map { it.year })
        return checkNotNull(transactions.execute {
            previewWithin(principal, campusId, command, scope, replacement, candidates)
        })
    }

    private fun previewWithin(
        principal: AccountPrincipal,
        campusId: Long,
        command: CampusCalendarPreviewCommand,
        scope: com.kmpc.orgstructure.application.query.CampusCalendarAccessScope,
        replacement: CampusCalendarDefinition?,
        candidates: List<LocalDate>,
    ): CampusCalendarPreviewResult {
        lockCalendars(candidates)
        access.edit(scope, campusId, command.action, lock = true)
        val now = clock.instant()
        val today = businessDate(now)
        val snapshot = facts.snapshot(campusId, candidates)
        if (command.checkDefinitionRevision) {
            val current = snapshot.campus[candidates.single()]?.revision
            if (current != command.expectedDefinitionRevision) throw CampusCalendarConflictException("DETAIL_REVISION_CHANGED", current)
        }
        val plan = planCampusCalendarChange(snapshot, command.selection, candidates, replacement)
        val historical = plan.historicalDates(today)
        val token = if (plan.selectedDates.isEmpty()) null else newToken()
        val expiry = token?.let { now.plus(previewTtl) }
        if (token != null && expiry != null) {
            store.clearExpiredPreviews(campusId, now)
            store.savePreview(
                CampusCalendarPreviewRecord(
                    hash(token), campusId, principal.accountId, expiry, command.action, replacement,
                    candidates, plan.selectedDates, command.selection.effectiveStates, command.selection.weekdays,
                    snapshot.revisions(), snapshot.nationalRevisions(), historical,
                ),
            )
        }
        return CampusCalendarPreviewResult(
            token, expiry, today, plan.selectedDates, plan.conflicts, plan.changes, plan.skippedDates,
            plan.conflicts.isNotEmpty(), historical.isNotEmpty(), historical,
        )
    }

    open fun confirm(
        principal: AccountPrincipal,
        campusId: Long,
        input: CampusCalendarConfirmation,
    ): CampusCalendarReceipt {
        val scope = access.scope(principal)
        if (principal.platformAdmin) throw CampusCalendarAccessException()
        val tokenHash = hash(input.previewToken)
        val initial = verifyPreview(store.preview(tokenHash), principal.accountId, campusId)
        scope.requireEdit(initial.action)
        if (initial.receipt == null) prepareYears(initial.candidates.map { it.year })
        return checkNotNull(transactions.execute {
            confirmWithin(principal, campusId, input, scope, tokenHash, initial)
        })
    }

    private fun confirmWithin(
        principal: AccountPrincipal,
        campusId: Long,
        input: CampusCalendarConfirmation,
        scope: com.kmpc.orgstructure.application.query.CampusCalendarAccessScope,
        tokenHash: String,
        initial: CampusCalendarPreviewRecord,
    ): CampusCalendarReceipt {
        lockCalendars(initial.candidates)
        val campus = access.edit(scope, campusId, initial.action, lock = true)
        val preview = verifyPreview(store.preview(tokenHash, lock = true), principal.accountId, campusId)
        val reason = normalizeCalendarText(input.operationReason, "operationReason")
        val fingerprint = hash("${input.overwriteConfirmed}|${input.historyConfirmed}|${reason.orEmpty()}")
        preview.receipt?.let {
            if (fingerprint != preview.confirmationFingerprint) throw CampusCalendarConflictException("CONFIRMATION_INPUT_CHANGED")
            return it
        }

        val snapshot = facts.snapshot(campusId, preview.candidates)
        if (snapshot.revisions() != preview.revisions || snapshot.nationalRevisions() != preview.nationalRevisions) {
            throw CampusCalendarConflictException("PREVIEW_STALE")
        }
        val criteria = CampusCalendarSelection(weekdays = preview.weekdays, effectiveStates = preview.effectiveStates)
        val plan = planCampusCalendarChange(snapshot, criteria, preview.candidates, preview.replacement)
        if (plan.selectedDates != preview.selectedDates) throw CampusCalendarConflictException("PREVIEW_STALE")
        val now = clock.instant()
        val historical = plan.historicalDates(businessDate(now))
        if (historical != preview.historicalDates) throw CampusCalendarConflictException("HISTORY_CHANGED")
        if (plan.conflicts.isNotEmpty() && !input.overwriteConfirmed) {
            throw CampusCalendarRuleException("OVERWRITE_CONFIRMATION_REQUIRED")
        }
        if (historical.isNotEmpty() && (!input.historyConfirmed || reason == null)) {
            throw CampusCalendarRuleException("HISTORY_CONFIRMATION_REQUIRED")
        }
        val effective = plan.changes.mapNotNull { change ->
            val before = change.before.effective.toEffectiveInfo()
            val after = change.after.effective.toEffectiveInfo()
            if (before == after) null else CampusCalendarEffectiveChange(change.date.toString(), before, after)
        }
        val batchId = if (plan.changes.isEmpty()) null else ids.nextId()
        if (batchId != null) {
            val event = if (effective.isEmpty()) null else CampusEffectiveCalendarChangedEvt(scope.tenantId, campusId, batchId, effective, now)
            if (event != null && codec.encode(event).payload.toByteArray(Charsets.UTF_8).size > 65_535) {
                invalidCalendarField("selection", "批量变更通知超出容量，请缩小操作范围")
            }
            store.saveDefinitions(
                campusId,
                plan.changes.associate { it.date to ((snapshot.campus[it.date]?.revision ?: 0) + 1) },
                preview.replacement,
            )
            plan.changes.forEach { change ->
                val before = change.before.campus?.toCampusDefinition()
                val after = change.after.campus?.toCampusDefinition()
                val action = when {
                    before == null -> CampusCalendarAuditAction.CREATE
                    after == null -> CampusCalendarAuditAction.DELETE
                    else -> CampusCalendarAuditAction.UPDATE
                }
                store.appendAudit(
                    CampusCalendarAudit(ids.nextId(), campusId, campus.name, change.date, batchId, principal.accountId,
                        now, action, before, after, reason),
                )
            }
            if (event != null) outbox.record(listOf(event))
        }
        val receipt = CampusCalendarReceipt(batchId, plan.changes.size, plan.skippedDates.size, effective.size)
        store.completePreview(tokenHash, receipt, fingerprint)
        return receipt
    }

    @Transactional("tenantTransactionManager", isolation = Isolation.READ_COMMITTED)
    open fun setActive(principal: AccountPrincipal, campusId: Long, active: Boolean): CampusCalendarCampus {
        val scope = access.scope(principal)
        scope.require(CAMPUS_LIFECYCLE)
        val campus = access.campus(scope, campusId, lock = true)
        if (campus.lifecycle == CampusCalendarLifecycle.DELETED) throw CampusCalendarAccessException()
        return organization.setActive(campusId, active)
    }

    private fun verifyPreview(record: CampusCalendarPreviewRecord?, accountId: Long, campusId: Long): CampusCalendarPreviewRecord {
        if (record == null || !clock.instant().isBefore(record.expiresAt)) throw CampusCalendarConflictException("PREVIEW_EXPIRED")
        if (record.campusId != campusId || record.actorId != accountId) throw CampusCalendarAccessException()
        return record
    }

    private fun lockCalendars(dates: List<LocalDate>) {
        check(TransactionSynchronizationManager.getCurrentTransactionIsolationLevel() == Connection.TRANSACTION_READ_COMMITTED) {
            "校区预览与确认必须在 READ COMMITTED 事务内进行"
        }
        val years = dates.map { it.year }.distinct().sorted()
        national.lockSharedYears(years)
        years.forEach(tenantLock::lockYear)
    }

    private fun CampusCalendarSnapshot.revisions() = campus.mapValues { it.value.revision }
    private fun CampusCalendarSnapshot.nationalRevisions() = national.mapValues { checkNotNull(it.value.year.revision) }

    private fun businessDate(now: Instant): LocalDate = now.atZone(BUSINESS_ZONE).toLocalDate()
    private fun newToken(): String = ByteArray(32).also(random::nextBytes).let(Base64.getUrlEncoder().withoutPadding()::encodeToString)
    private fun hash(input: String): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8)))

    private companion object {
        val BUSINESS_ZONE: ZoneId = ZoneId.of("Asia/Shanghai")
    }
}
