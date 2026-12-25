package com.kmpc.attendance.application.command

import com.kmpc.attendance.domain.recognition.DayAttendanceAction
import com.kmpc.attendance.domain.recognition.DayAttendanceKey
import java.time.LocalDate
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals

class DayAttendanceWriteInputTest {
    private val input = DayAttendanceWriteInput(
        UUID.randomUUID(), 9000901, 101, DayAttendanceKey(201, 301, LocalDate.of(2026, 11, 25)),
        401, DayAttendanceAction.SIGN_IN,
    )

    @Test
    fun `指纹区分所有业务输入和空值但不依赖命令标识`() {
        assertEquals(input.fingerprint(), input.copy(commandId = UUID.randomUUID()).fingerprint())
        listOf(
            input.copy(tenantId = 9000902), input.copy(actorId = 102), input.copy(clazzId = 402),
            input.copy(key = input.key.copy(studentId = 302)), input.copy(key = input.key.copy(campusId = 202)),
            input.copy(key = input.key.copy(date = input.key.date.plusDays(1))),
            input.copy(action = DayAttendanceAction.SUPPLEMENT), input.copy(expectedVersion = 0),
            input.copy(remark = ""), input.copy(reason = ""), input.copy(relatedLeaveApplicationId = 5),
        ).forEach { assertNotEquals(input.fingerprint(), it.fingerprint()) }
        assertNotEquals(input.copy(remark = "a|b", reason = "c").fingerprint(), input.copy(remark = "a", reason = "b|c").fingerprint())
    }

    @Test
    fun `内部请求拒绝请假型写入和取消的新备注`() {
        assertFailsWith<IllegalArgumentException> { input.copy(action = DayAttendanceAction.APPLY_LEAVE) }
        assertFailsWith<IllegalArgumentException> { input.copy(action = DayAttendanceAction.CANCEL) }
        assertFailsWith<IllegalArgumentException> {
            input.copy(action = DayAttendanceAction.CANCEL, expectedVersion = 0, remark = "取消")
        }
    }
}
