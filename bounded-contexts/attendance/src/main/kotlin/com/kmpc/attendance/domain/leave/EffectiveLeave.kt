package com.kmpc.attendance.domain.leave

import com.kmpc.platform.domain.BaseAggregateRoot
import com.kmpc.platform.domain.DomainEvent
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

enum class EffectiveLeaveStatus { ACTIVE, ENDED, SPLIT, VOIDED }

/** 覆盖只物化应考勤日；非考勤日不进覆盖（AT-16）。 */
data class EffectiveLeaveCoverage(val date: LocalDate, val result: LeaveCoverageResult = LeaveCoverageResult.ON_LEAVE)

enum class LeaveCoverageResult { ON_LEAVE }

/**
 * 有效请假聚合。覆盖日由应用层按有效校历计算后传入，聚合只保证"至少一日、区间不重叠于自身"。
 *
 * D3 开放：登记（由审批通过或老师直接登记产生）、调整、销假、拆分、作废；
 * 归档锁与快照交互属 D4，本聚合只暴露状态判断所需字段。
 */
class EffectiveLeave private constructor(
    recordId: Long,
    val tenantId: Long,
    val campusId: Long,
    val studentId: Long,
    val type: LeaveType,
    val sourceType: LeaveSourceType,
    val sourceApplicationId: Long?,
    val parentRecordId: Long?,
    fromDate: LocalDate,
    toDate: LocalDate,
    coverages: List<EffectiveLeaveCoverage>,
    status: EffectiveLeaveStatus,
    endedOn: LocalDate?,
    storedVersion: Long?,
) : BaseAggregateRoot(recordId) {

    var fromDate: LocalDate = fromDate
        private set

    var toDate: LocalDate = toDate
        private set

    var coverages: List<EffectiveLeaveCoverage> = coverages
        private set

    var status: EffectiveLeaveStatus = status
        private set

    var endedOn: LocalDate? = endedOn
        private set

    init {
        require(fromDate <= toDate) { "有效请假区间起点不得晚于终点" }
        require(coverages.map { it.date }.distinct().size == coverages.size) { "覆盖日不得重复" }
        if (storedVersion != null) restorePersistedVersion(storedVersion)
    }

    /** 调整区间：重算覆盖日，日期变化必须交给应用层按校历重新计算。 */
    fun adjust(
        actorId: Long,
        at: Instant,
        reason: String,
        nextFrom: LocalDate,
        nextTo: LocalDate,
        nextCoverages: List<EffectiveLeaveCoverage>,
        commandId: UUID,
    ): EffectiveLeaveChangedEvt {
        requireActive("调整")
        if (reason.isBlank()) throw LeaveRuleViolation("调整原因不能为空")
        require(nextFrom <= nextTo) { "调整后区间起点不得晚于终点" }
        val event = event(
            action = EffectiveLeaveAction.ADJUST, reason = reason, actorId = actorId, at = at, commandId = commandId,
            before = fromDate to toDate, after = nextFrom to nextTo, changed = nextCoverages.map { it.date },
        )
        fromDate = nextFrom
        toDate = nextTo
        coverages = nextCoverages
        register(event)
        return event
    }

    /** 销假：自返校日（含）起清除覆盖；返校日之前的覆盖与历史保留。 */
    fun end(actorId: Long, at: Instant, reason: String, returnDate: LocalDate, commandId: UUID): EffectiveLeaveChangedEvt {
        requireActive("销假")
        if (reason.isBlank()) throw LeaveRuleViolation("销假原因不能为空")
        val cleared = coverages.filter { it.date >= returnDate }.map { it.date }
        val event = event(
            action = EffectiveLeaveAction.END, reason = reason, actorId = actorId, at = at, commandId = commandId,
            before = fromDate to toDate, after = fromDate to returnDate.minusDays(1), changed = cleared,
        )
        coverages = coverages.filter { it.date < returnDate }
        if (returnDate <= fromDate) {
            toDate = fromDate.minusDays(1)
        } else {
            toDate = returnDate.minusDays(1)
        }
        status = EffectiveLeaveStatus.ENDED
        endedOn = returnDate
        register(event)
        return event
    }

    /** 拆分：父记录保留拆点前区间并终结为 SPLIT，子记录由应用层新建。 */
    fun split(actorId: Long, at: Instant, reason: String, splitDate: LocalDate, commandId: UUID): EffectiveLeaveChangedEvt {
        requireActive("拆分")
        if (reason.isBlank()) throw LeaveRuleViolation("拆分原因不能为空")
        if (splitDate <= fromDate || splitDate > toDate) throw LeaveRuleViolation("拆点必须落在区间内")
        val kept = coverages.filter { it.date < splitDate }
        val event = event(
            action = EffectiveLeaveAction.SPLIT, reason = reason, actorId = actorId, at = at, commandId = commandId,
            before = fromDate to toDate, after = fromDate to splitDate.minusDays(1), changed = kept.map { it.date },
        )
        coverages = kept
        toDate = splitDate.minusDays(1)
        status = EffectiveLeaveStatus.SPLIT
        register(event)
        return event
    }

    /** 作废整条：清除全部覆盖，历史留存为 VOIDED。 */
    fun void(actorId: Long, at: Instant, reason: String, commandId: UUID): EffectiveLeaveChangedEvt {
        requireActive("作废")
        if (reason.isBlank()) throw LeaveRuleViolation("作废原因不能为空")
        val event = event(
            action = EffectiveLeaveAction.VOID, reason = reason, actorId = actorId, at = at, commandId = commandId,
            before = fromDate to toDate, after = null, changed = coverages.map { it.date },
        )
        coverages = emptyList()
        status = EffectiveLeaveStatus.VOIDED
        register(event)
        return event
    }

    private fun requireActive(operation: String) {
        if (status != EffectiveLeaveStatus.ACTIVE) throw LeaveRuleViolation("只有生效中的请假可以$operation")
    }

    private fun event(
        action: EffectiveLeaveAction,
        reason: String,
        actorId: Long,
        at: Instant,
        commandId: UUID,
        before: Pair<LocalDate, LocalDate>,
        after: Pair<LocalDate, LocalDate>?,
        changed: List<LocalDate>,
    ) = EffectiveLeaveChangedEvt(
        recordId = id, tenantId = tenantId, campusId = campusId, studentId = studentId, type = type,
        sourceType = sourceType, sourceApplicationId = sourceApplicationId, parentRecordId = parentRecordId,
        action = action, beforeFrom = before.first, beforeTo = before.second,
        afterFrom = after?.first, afterTo = after?.second, changedDates = changed.sorted(),
        reason = reason, actorId = actorId, commandId = commandId, occurredAt = at,
    )

    companion object {
        /** 由审批通过或老师直接登记产生；覆盖日由应用层按校历计算。 */
        fun record(
            recordId: Long,
            tenantId: Long,
            campusId: Long,
            studentId: Long,
            type: LeaveType,
            sourceType: LeaveSourceType,
            sourceApplicationId: Long?,
            fromDate: LocalDate,
            toDate: LocalDate,
            coverages: List<EffectiveLeaveCoverage>,
        ): EffectiveLeave {
            require(sourceType != LeaveSourceType.APPLICATION || sourceApplicationId != null) {
                "申请来源的有效请假必须带申请 ID"
            }
            return EffectiveLeave(
                recordId, tenantId, campusId, studentId, type, sourceType, sourceApplicationId, null,
                fromDate, toDate, coverages, EffectiveLeaveStatus.ACTIVE, null, null,
            )
        }

        /** 拆分产生的新子记录：同源、同类型、同一申请引用。 */
        fun childOf(
            parent: EffectiveLeave,
            recordId: Long,
            fromDate: LocalDate,
            toDate: LocalDate,
            coverages: List<EffectiveLeaveCoverage>,
        ): EffectiveLeave = EffectiveLeave(
            recordId, parent.tenantId, parent.campusId, parent.studentId, parent.type, parent.sourceType,
            parent.sourceApplicationId, parent.id, fromDate, toDate, coverages, EffectiveLeaveStatus.ACTIVE, null, null,
        )

        fun restore(
            recordId: Long,
            tenantId: Long,
            campusId: Long,
            studentId: Long,
            type: LeaveType,
            sourceType: LeaveSourceType,
            sourceApplicationId: Long?,
            parentRecordId: Long?,
            fromDate: LocalDate,
            toDate: LocalDate,
            coverages: List<EffectiveLeaveCoverage>,
            status: EffectiveLeaveStatus,
            endedOn: LocalDate?,
            version: Long,
        ): EffectiveLeave = EffectiveLeave(
            recordId, tenantId, campusId, studentId, type, sourceType, sourceApplicationId, parentRecordId,
            fromDate, toDate, coverages, status, endedOn, version,
        )
    }
}

enum class EffectiveLeaveAction { ADJUST, END, SPLIT, VOID }

data class EffectiveLeaveChangedEvt(
    val recordId: Long,
    val tenantId: Long,
    val campusId: Long,
    val studentId: Long,
    val type: LeaveType,
    val sourceType: LeaveSourceType,
    val sourceApplicationId: Long?,
    val parentRecordId: Long?,
    val action: EffectiveLeaveAction,
    val beforeFrom: LocalDate,
    val beforeTo: LocalDate,
    val afterFrom: LocalDate?,
    val afterTo: LocalDate?,
    val changedDates: List<LocalDate>,
    val reason: String,
    val actorId: Long,
    val commandId: UUID,
    override val occurredAt: Instant,
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String = recordId.toString(),
) : DomainEvent
