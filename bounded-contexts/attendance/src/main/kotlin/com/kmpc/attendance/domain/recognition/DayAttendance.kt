package com.kmpc.attendance.domain.recognition

import com.kmpc.platform.domain.BaseAggregateRoot

/** 日认定的业务唯一键为校区、学生和日期。清除认定时保留聚合身份及版本。 */
class DayAttendance private constructor(
    attendanceId: Long,
    val tenantId: Long,
    val key: DayAttendanceKey,
    attribution: DayAttendanceAttribution,
    current: DayAttendanceFact?,
    storedVersion: Long?,
) : BaseAggregateRoot(attendanceId) {

    var attribution: DayAttendanceAttribution = attribution
        private set

    var current: DayAttendanceFact? = current
        private set

    init {
        if (storedVersion != null) restorePersistedVersion(storedVersion)
    }

    fun signIn(context: DayAttendanceChangeContext, remark: String? = null): DayAttendanceChangedEvt =
        startPresent(context, DayAttendanceAction.SIGN_IN, remark, null)

    fun supplement(
        context: DayAttendanceChangeContext,
        remark: String? = null,
        reason: String? = null,
    ): DayAttendanceChangedEvt = startPresent(context, DayAttendanceAction.SUPPLEMENT, remark, reason)

    fun cancel(context: DayAttendanceChangeContext, reason: String? = null): DayAttendanceChangedEvt {
        requirePresent()
        return change(context, DayAttendanceAction.CANCEL, null, reason)
    }

    fun correct(
        context: DayAttendanceChangeContext,
        remark: String?,
        reason: String,
    ): DayAttendanceChangedEvt {
        requirePresent()
        requireReason(reason)
        return change(context, DayAttendanceAction.CORRECT, present(remark), reason)
    }

    /** 由有效请假流程在全部日期复核后调用。已有到校须先独立处理。 */
    fun applyLeave(
        context: DayAttendanceChangeContext,
        leave: DayAttendanceLeaveRef,
        reason: String? = null,
    ): DayAttendanceChangedEvt {
        when (current?.result) {
            DayAttendanceResult.ON_LEAVE -> fail(DayAttendanceViolation.LEAVE_ALREADY_EFFECTIVE)
            DayAttendanceResult.PRESENT -> fail(DayAttendanceViolation.PRESENT_CONFLICTS_WITH_LEAVE)
            null -> Unit
        }
        return change(context, DayAttendanceAction.APPLY_LEAVE, onLeave(leave), reason)
    }

    /** 拆分等请假维护在同一事务内转移覆盖来源。 */
    fun replaceLeave(
        context: DayAttendanceChangeContext,
        expectedLeaveRecordId: Long,
        replacement: DayAttendanceLeaveRef,
        reason: String,
    ): DayAttendanceChangedEvt {
        requireLeaveOwner(expectedLeaveRecordId)
        requireReason(reason)
        return change(context, DayAttendanceAction.REPLACE_LEAVE, onLeave(replacement), reason)
    }

    /** 清除覆盖后交还人工确认，历史到校事实留在审计中。 */
    fun clearLeave(
        context: DayAttendanceChangeContext,
        expectedLeaveRecordId: Long,
        reason: String,
    ): DayAttendanceChangedEvt {
        requireLeaveOwner(expectedLeaveRecordId)
        requireReason(reason)
        return change(context, DayAttendanceAction.CLEAR_LEAVE, null, reason)
    }

    private fun startPresent(
        context: DayAttendanceChangeContext,
        action: DayAttendanceAction,
        remark: String?,
        reason: String?,
    ): DayAttendanceChangedEvt {
        when (current?.result) {
            DayAttendanceResult.PRESENT -> fail(DayAttendanceViolation.PRESENT_ALREADY_RECORDED)
            DayAttendanceResult.ON_LEAVE -> fail(DayAttendanceViolation.LEAVE_ALREADY_EFFECTIVE)
            null -> Unit
        }
        return change(context, action, present(remark), reason)
    }

    private fun requirePresent() {
        when (current?.result) {
            DayAttendanceResult.PRESENT -> Unit
            DayAttendanceResult.ON_LEAVE -> fail(DayAttendanceViolation.LEAVE_ALREADY_EFFECTIVE)
            null -> fail(DayAttendanceViolation.PRESENT_NOT_RECORDED)
        }
    }

    private fun requireLeaveOwner(expectedLeaveRecordId: Long) {
        if (current?.leave?.recordId != expectedLeaveRecordId) {
            fail(DayAttendanceViolation.LEAVE_SOURCE_MISMATCH)
        }
    }

    private fun requireReason(reason: String?) {
        if (reason.isNullOrBlank()) fail(DayAttendanceViolation.REASON_REQUIRED)
    }

    private fun change(
        context: DayAttendanceChangeContext,
        action: DayAttendanceAction,
        next: DayAttendanceFact?,
        reason: String?,
    ): DayAttendanceChangedEvt {
        val event = DayAttendanceChangedEvt(
            attendanceId = id,
            tenantId = tenantId,
            key = key,
            previousAttribution = attribution,
            attribution = context.attribution,
            action = action,
            before = current,
            after = next,
            reason = reason,
            baseVersion = if (isNew) null else version,
            actorId = context.actorId,
            commandId = context.commandId,
            relatedLeaveApplicationId = context.relatedLeaveApplicationId,
            occurredAt = context.occurredAt,
            actorName = context.actorName,
        )
        attribution = context.attribution
        current = next
        register(event)
        return event
    }

    private var isNew: Boolean = storedVersion == null

    /** 由仓储在成功保存快照并取得实际乐观锁版本后调用。首次插入的版本可为零。 */
    fun markStored(persistedVersion: Long) {
        if (isNew) {
            restorePersistedVersion(persistedVersion)
            isNew = false
        } else {
            markPersisted(persistedVersion)
        }
    }

    companion object {
        fun start(
            attendanceId: Long,
            tenantId: Long,
            key: DayAttendanceKey,
            attribution: DayAttendanceAttribution,
        ): DayAttendance = DayAttendance(attendanceId, tenantId, key, attribution, null, null)

        fun restore(
            attendanceId: Long,
            tenantId: Long,
            key: DayAttendanceKey,
            attribution: DayAttendanceAttribution,
            current: DayAttendanceFact?,
            version: Long,
        ): DayAttendance = DayAttendance(attendanceId, tenantId, key, attribution, current, version)

        private fun present(remark: String?): DayAttendanceFact =
            DayAttendanceFact(DayAttendanceResult.PRESENT, remark)

        private fun onLeave(leave: DayAttendanceLeaveRef): DayAttendanceFact =
            DayAttendanceFact(DayAttendanceResult.ON_LEAVE, leave = leave)

        private fun fail(violation: DayAttendanceViolation): Nothing =
            throw DayAttendanceRuleViolation(violation)
    }
}
