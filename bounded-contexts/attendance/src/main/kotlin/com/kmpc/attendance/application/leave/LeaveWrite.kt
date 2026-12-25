package com.kmpc.attendance.application.leave

import com.kmpc.attendance.domain.leave.EffectiveLeave
import com.kmpc.attendance.domain.leave.LeaveApplication
import com.kmpc.attendance.domain.leave.LeaveSourceType
import com.kmpc.attendance.domain.leave.LeaveType
import com.kmpc.attendance.domain.recognition.DayAttendance
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** 请假写入动作：审批/登记创建记录，调整/销假/拆分/作废维护既有记录。 */
enum class LeaveWriteAction { APPROVE, REJECT, REGISTER, ADJUST, END, SPLIT, VOID }

data class LeaveWriteInput(
    val commandId: UUID,
    val tenantId: Long,
    val actorId: Long,
    val campusId: Long,
    val studentId: Long,
    val applicationId: Long? = null,
    val recordId: Long? = null,
    val action: LeaveWriteAction,
    val fromDate: LocalDate,
    val toDate: LocalDate,
    val type: LeaveType,
    val sourceType: LeaveSourceType,
    val expectedVersion: Long?,
    val reason: String?,
    /** 调整后的新区间；仅 ADJUST 使用。 */
    val nextFrom: LocalDate? = null,
    val nextTo: LocalDate? = null,
    /** 销假返校日；仅 END 使用，自该日（含）起清除覆盖。 */
    val returnDate: LocalDate? = null,
    /** 拆点；仅 SPLIT 使用，拆点当日归子记录。 */
    val splitDate: LocalDate? = null,
    val actorName: String? = null,
    val occurredAt: Instant,
) {
    init {
        require(tenantId > 0 && actorId > 0 && campusId > 0 && studentId > 0) { "租户、操作者、校区与学生的标识必须为正" }
        require(fromDate <= toDate) { "请假区间起点不得晚于终点" }
        require(action !in DECIDING || applicationId != null) { "审批动作必须定位申请" }
        require(action != LeaveWriteAction.REGISTER || applicationId == null) { "直接登记不接受申请引用" }
        require(action !in MAINTAINING || recordId != null) { "维护动作必须定位有效记录" }
        require(action != LeaveWriteAction.REJECT || !reason.isNullOrBlank()) { "驳回原因不能为空" }
        require(action !in MAINTAINING || !reason.isNullOrBlank()) { "维护原因不能为空" }
        require(action != LeaveWriteAction.REGISTER || !reason.isNullOrBlank()) { "登记原因不能为空" }
        require(action != LeaveWriteAction.ADJUST || (nextFrom != null && nextTo != null && nextFrom <= nextTo)) { "调整必须带合法新区间" }
        require(action != LeaveWriteAction.END || returnDate != null) { "销假必须带返校日" }
        require(action != LeaveWriteAction.SPLIT || splitDate != null) { "拆分必须带拆点" }
    }

    /** 指纹不含受理时点与新生成记录 ID，重放返回首次回执。 */
    fun fingerprint(): String {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { output ->
            listOf(
                "leave-v1", tenantId.toString(), actorId.toString(), campusId.toString(), studentId.toString(),
                applicationId?.toString(), recordId?.toString(), action.name, fromDate.toString(), toDate.toString(),
                type.name, sourceType.name, expectedVersion?.toString(), reason,
                nextFrom?.toString(), nextTo?.toString(), returnDate?.toString(), splitDate?.toString(),
            ).forEach { value ->
                output.writeBoolean(value != null)
                if (value != null) {
                    val encoded = value.toByteArray(Charsets.UTF_8)
                    output.writeInt(encoded.size)
                    output.write(encoded)
                }
            }
        }
        return MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    companion object {
        private val DECIDING = setOf(LeaveWriteAction.APPROVE, LeaveWriteAction.REJECT)
        private val MAINTAINING = setOf(LeaveWriteAction.ADJUST, LeaveWriteAction.END, LeaveWriteAction.SPLIT, LeaveWriteAction.VOID)
    }
}

data class LeaveWriteReceipt(
    val applicationId: Long?,
    val recordId: Long?,
    val childRecordId: Long? = null,
    val status: String,
    val version: Long,
    val coveredDates: List<LocalDate>,
    val clearedDates: List<LocalDate> = emptyList(),
    /** 销假后仍保留的覆盖日；仅 END 非空。 */
    val keptDates: List<LocalDate> = emptyList(),
)

/** 待落库的记录：覆盖日一律先删后插，保证与聚合状态一致。 */
data class LeaveRecordWrite(val record: EffectiveLeave)

/** 变化块结果：驳回只有申请；其余动作带记录（一条或多条）与逐日日认定。 */
data class LeaveCommitOutcome(
    val application: LeaveApplication?,
    val records: List<LeaveRecordWrite>,
    val days: List<DayAttendance>,
    val clearedDates: List<LocalDate> = emptyList(),
)

/** 请假写入端口；实现必须把申请、记录、覆盖、日认定、审计、回执与 Outbox 放在同一事务。 */
interface LeaveTransactionPort {
    fun replay(input: LeaveWriteInput): LeaveWriteReceipt?
    fun commit(input: LeaveWriteInput, change: () -> LeaveCommitOutcome): LeaveWriteReceipt
}

class LeaveCommandInputConflict : RuntimeException("同一命令 ID 对应不同业务输入")
