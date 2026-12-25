package com.kmpc.attendance.application.command

import com.kmpc.attendance.domain.recognition.DayAttendanceAction
import com.kmpc.attendance.domain.recognition.DayAttendanceKey
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.MessageDigest
import java.util.UUID

/** 内部请求原值；实际主班归属由受保护的调用者在首次执行时提供。 */
data class DayAttendanceWriteInput(
    val commandId: UUID,
    val tenantId: Long,
    val actorId: Long,
    val key: DayAttendanceKey,
    val clazzId: Long,
    val action: DayAttendanceAction,
    val expectedVersion: Long? = null,
    val remark: String? = null,
    val reason: String? = null,
    val relatedLeaveApplicationId: Long? = null,
) {
    init {
        require(tenantId > 0 && actorId > 0 && key.campusId > 0 && key.studentId > 0 && clazzId > 0)
        require(expectedVersion == null || expectedVersion >= 0)
        require(action in SUPPORTED_ACTIONS) { "请假认定必须由有效请假流程提交" }
        require(remark == null || remark.length <= 1000)
        require(action != DayAttendanceAction.CANCEL || remark == null) { "取消认定不接收新备注" }
        require(action !in setOf(DayAttendanceAction.CANCEL, DayAttendanceAction.CORRECT) || expectedVersion != null)
    }

    fun fingerprint(): String {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { output ->
            listOf(
                "day-attendance-v1", tenantId.toString(), actorId.toString(), key.campusId.toString(),
                key.studentId.toString(), key.date.toString(), clazzId.toString(), action.name,
                expectedVersion?.toString(), remark, reason, relatedLeaveApplicationId?.toString(),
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
        private val SUPPORTED_ACTIONS = setOf(
            DayAttendanceAction.SIGN_IN, DayAttendanceAction.SUPPLEMENT,
            DayAttendanceAction.CANCEL, DayAttendanceAction.CORRECT,
        )
    }
}

data class DayAttendanceWriteReceipt(val attendanceId: Long, val version: Long, val eventId: UUID)

interface DayAttendanceTransactionPort {
    fun replay(input: DayAttendanceWriteInput): DayAttendanceWriteReceipt?
    fun commit(input: DayAttendanceWriteInput, change: () -> com.kmpc.attendance.domain.recognition.DayAttendance): DayAttendanceWriteReceipt
}

class AttendanceCommandInputConflict : RuntimeException("同一命令 ID 对应不同业务输入")
class AttendancePersistenceConflict(cause: Throwable? = null) : RuntimeException("日认定已变化，请重新读取后重试", cause)
