package com.kmpc.attendance.domain.recognition

import com.kmpc.platform.domain.DomainEvent
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

data class DayAttendanceKey(
    val campusId: Long,
    val studentId: Long,
    val date: LocalDate,
)

/** 写入时实际有效的主班归属，与操作人的授权班级分开。 */
data class DayAttendanceAttribution(val clazzId: Long, val membershipId: Long)

data class DayAttendanceChangeContext(
    val attribution: DayAttendanceAttribution,
    val actorId: Long,
    val commandId: UUID,
    val occurredAt: Instant,
    /** 独立日认定修正可记录经应用服务校验的关联申请。该关联不会生成有效请假。 */
    val relatedLeaveApplicationId: Long? = null,
    val actorName: String? = null,
)

enum class DayAttendanceResult { PRESENT, ON_LEAVE }

data class DayAttendanceLeaveRef(val recordId: Long, val applicationId: Long? = null) {
    init {
        require(recordId > 0)
        require(applicationId == null || applicationId > 0)
    }
}

/** 备注用于审计前后内容，认定规则仅依赖结果及请假覆盖来源。 */
data class DayAttendanceFact(
    val result: DayAttendanceResult,
    val remark: String? = null,
    val leave: DayAttendanceLeaveRef? = null,
) {
    init {
        when (result) {
            DayAttendanceResult.PRESENT -> require(leave == null)
            DayAttendanceResult.ON_LEAVE -> require(leave != null && remark == null)
        }
    }
}

enum class DayAttendanceAction { SIGN_IN, CANCEL, SUPPLEMENT, CORRECT, APPLY_LEAVE, REPLACE_LEAVE, CLEAR_LEAVE }

enum class DayAttendanceViolation {
    PRESENT_ALREADY_RECORDED,
    PRESENT_NOT_RECORDED,
    PRESENT_CONFLICTS_WITH_LEAVE,
    LEAVE_ALREADY_EFFECTIVE,
    LEAVE_SOURCE_MISMATCH,
    REASON_REQUIRED,
}

class DayAttendanceRuleViolation(val violation: DayAttendanceViolation) : RuntimeException(violation.name)

data class DayAttendanceChangedEvt(
    val attendanceId: Long,
    val tenantId: Long,
    val key: DayAttendanceKey,
    val previousAttribution: DayAttendanceAttribution,
    val attribution: DayAttendanceAttribution,
    val action: DayAttendanceAction,
    val before: DayAttendanceFact?,
    val after: DayAttendanceFact?,
    val reason: String?,
    /** 发起变更时已持久化的版本。首次插入为空，审计持久化记录变更后的实际版本。 */
    val baseVersion: Long?,
    val actorId: Long,
    val commandId: UUID,
    val relatedLeaveApplicationId: Long?,
    override val occurredAt: Instant,
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String = attendanceId.toString(),
    val actorName: String? = null,
) : DomainEvent
