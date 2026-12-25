package com.kmpc.attendance.domain.leave

import com.kmpc.platform.domain.BaseAggregateRoot
import com.kmpc.platform.domain.DomainEvent
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** 预设请假类型。V1.0 为固定集合，后续由字典维护；休学是特殊类型。 */
enum class LeaveType(val displayName: String, val suspension: Boolean = false) {
    SICK_LEAVE("病假"),
    PERSONAL_LEAVE("事假"),
    SUSPENSION("休学", suspension = true),
    ;

    companion object {
        fun of(code: String): LeaveType? = entries.firstOrNull { it.name == code }
    }
}

enum class LeaveApplicationStatus { PENDING_REVIEW, APPROVED, REJECTED, WITHDRAWN }

enum class LeaveSourceType { APPLICATION, DIRECT }

enum class LeaveDecision { APPROVE, REJECT }

/** 聚合不变量被破坏时抛出；由应用层翻译成既有业务错误码。 */
class LeaveRuleViolation(message: String) : RuntimeException(message)

/**
 * 请假申请聚合。D3 只开放后台审批：`PENDING_REVIEW → APPROVED | REJECTED`。
 *
 * 提交与撤回属家长入口（D6），本聚合不提供；待受理申请由受控测试数据构造。
 */
open class LeaveApplication private constructor(
    applicationId: Long,
    val tenantId: Long,
    val campusId: Long,
    val studentId: Long,
    val fromDate: LocalDate,
    val toDate: LocalDate,
    val type: LeaveType,
    val reason: String,
    val sourceType: LeaveSourceType,
    status: LeaveApplicationStatus,
    decidedAt: Instant?,
    decidedBy: Long?,
    decisionReason: String?,
    storedVersion: Long?,
) : BaseAggregateRoot(applicationId) {

    var status: LeaveApplicationStatus = status
        private set

    var decidedAt: Instant? = decidedAt
        private set

    var decidedBy: Long? = decidedBy
        private set

    var decisionReason: String? = decisionReason
        private set

    init {
        require(fromDate <= toDate) { "请假区间起点不得晚于终点" }
        require(reason.isNotBlank()) { "请假原因不能为空" }
        if (storedVersion != null) restorePersistedVersion(storedVersion)
    }

    /** 后台通过：只允许待受理；有效记录与日认定由应用层在同一事务内生成。 */
    fun approve(actorId: Long, at: Instant, commandId: UUID): LeaveApplicationDecidedEvt {
        requireStatus(LeaveApplicationStatus.PENDING_REVIEW, "只有待受理申请可以通过")
        val event = event(LeaveDecision.APPROVE, null, actorId, at, commandId)
        status = LeaveApplicationStatus.APPROVED
        decidedAt = at
        decidedBy = actorId
        register(event)
        return event
    }

    /** 后台驳回：只改申请，原因必填，不触碰任何日认定。 */
    fun reject(actorId: Long, at: Instant, reason: String, commandId: UUID): LeaveApplicationDecidedEvt {
        requireStatus(LeaveApplicationStatus.PENDING_REVIEW, "只有待受理申请可以驳回")
        if (reason.isBlank()) throw LeaveRuleViolation("驳回原因不能为空")
        val event = event(LeaveDecision.REJECT, reason, actorId, at, commandId)
        status = LeaveApplicationStatus.REJECTED
        decidedAt = at
        decidedBy = actorId
        decisionReason = reason
        register(event)
        return event
    }

    private fun requireStatus(expected: LeaveApplicationStatus, message: String) {
        if (status != expected) throw LeaveRuleViolation(message)
    }

    private fun event(decision: LeaveDecision, reason: String?, actorId: Long, at: Instant, commandId: UUID) =
        LeaveApplicationDecidedEvt(
            applicationId = id, tenantId = tenantId, campusId = campusId, studentId = studentId,
            fromDate = fromDate, toDate = toDate, type = type, decision = decision,
            decisionReason = reason, actorId = actorId, commandId = commandId, occurredAt = at,
        )

    companion object {
        /** 构造待受理申请；D3 不开放提交端点，仅由受控测试数据或既有数据产生。 */
        fun pending(
            applicationId: Long,
            tenantId: Long,
            campusId: Long,
            studentId: Long,
            fromDate: LocalDate,
            toDate: LocalDate,
            type: LeaveType,
            reason: String,
        ): LeaveApplication = LeaveApplication(
            applicationId, tenantId, campusId, studentId, fromDate, toDate, type, reason,
            LeaveSourceType.APPLICATION, LeaveApplicationStatus.PENDING_REVIEW, null, null, null, null,
        )

        fun restore(
            applicationId: Long,
            tenantId: Long,
            campusId: Long,
            studentId: Long,
            fromDate: LocalDate,
            toDate: LocalDate,
            type: LeaveType,
            reason: String,
            sourceType: LeaveSourceType,
            status: LeaveApplicationStatus,
            decidedAt: Instant?,
            decidedBy: Long?,
            decisionReason: String?,
            version: Long,
        ): LeaveApplication = LeaveApplication(
            applicationId, tenantId, campusId, studentId, fromDate, toDate, type, reason, sourceType,
            status, decidedAt, decidedBy, decisionReason, version,
        )
    }
}

/** 审批结果事件；通过与驳回共用载荷，以 [LeaveDecision] 区分。 */
data class LeaveApplicationDecidedEvt(
    val applicationId: Long,
    val tenantId: Long,
    val campusId: Long,
    val studentId: Long,
    val fromDate: LocalDate,
    val toDate: LocalDate,
    val type: LeaveType,
    val decision: LeaveDecision,
    val decisionReason: String?,
    val actorId: Long,
    val commandId: UUID,
    override val occurredAt: Instant,
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String = applicationId.toString(),
) : DomainEvent
