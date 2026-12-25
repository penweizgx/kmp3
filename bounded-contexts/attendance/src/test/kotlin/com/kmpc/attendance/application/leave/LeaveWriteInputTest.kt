package com.kmpc.attendance.application.leave

import com.kmpc.attendance.domain.leave.LeaveSourceType
import com.kmpc.attendance.domain.leave.LeaveType
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals

/** 维护类写入的入参校验与命令指纹：同参同指纹、任一维护参数变化即视为异输入。 */
class LeaveWriteInputTest {
    private val day = LocalDate.of(2026, 12, 1)

    private fun input(
        action: LeaveWriteAction = LeaveWriteAction.END,
        returnDate: LocalDate? = day.plusDays(3),
        reason: String? = "提前复课",
    ) = LeaveWriteInput(
        commandId = UUID.fromString("2f0c1e2a-1111-4222-8333-444455556666"),
        tenantId = 9000901, actorId = 101, campusId = 201, studentId = 301, recordId = 601,
        action = action, fromDate = day, toDate = day.plusDays(5), type = LeaveType.SICK_LEAVE,
        sourceType = LeaveSourceType.DIRECT, expectedVersion = 2, reason = reason, returnDate = returnDate,
        occurredAt = Instant.parse("2026-11-27T02:00:00Z"),
    )

    @Test
    fun `同参产生相同指纹且受理时点不参与`() {
        assertEquals(input().fingerprint(), input().copy(occurredAt = Instant.EPOCH).fingerprint())
    }

    @Test
    fun `返校日或原因变化都视为异输入`() {
        assertNotEquals(input().fingerprint(), input(returnDate = day.plusDays(4)).fingerprint())
        assertNotEquals(input().fingerprint(), input(reason = "其他原因").fingerprint())
    }

    @Test
    fun `维护动作必须带原因且销假必须带返校日`() {
        assertFailsWith<IllegalArgumentException> { input(reason = " ") }
        assertFailsWith<IllegalArgumentException> { input(returnDate = null) }
    }

    @Test
    fun `调整动作必须带合法新区间`() {
        assertFailsWith<IllegalArgumentException> {
            LeaveWriteInput(
                commandId = UUID.randomUUID(), tenantId = 9000901, actorId = 101, campusId = 201, studentId = 301,
                recordId = 601, action = LeaveWriteAction.ADJUST, fromDate = day, toDate = day.plusDays(5),
                type = LeaveType.SICK_LEAVE, sourceType = LeaveSourceType.DIRECT, expectedVersion = 2,
                reason = "调整", occurredAt = Instant.EPOCH,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            LeaveWriteInput(
                commandId = UUID.randomUUID(), tenantId = 9000901, actorId = 101, campusId = 201, studentId = 301,
                recordId = 601, action = LeaveWriteAction.ADJUST, fromDate = day, toDate = day.plusDays(5),
                type = LeaveType.SICK_LEAVE, sourceType = LeaveSourceType.DIRECT, expectedVersion = 2,
                reason = "调整", nextFrom = day.plusDays(3), nextTo = day, occurredAt = Instant.EPOCH,
            )
        }
        val valid = LeaveWriteInput(
            commandId = UUID.randomUUID(), tenantId = 9000901, actorId = 101, campusId = 201, studentId = 301,
            recordId = 601, action = LeaveWriteAction.ADJUST, fromDate = day, toDate = day.plusDays(5),
            type = LeaveType.SICK_LEAVE, sourceType = LeaveSourceType.DIRECT, expectedVersion = 2,
            reason = "调整", nextFrom = day, nextTo = day.plusDays(1), occurredAt = Instant.EPOCH,
        )
        assertEquals(64, valid.fingerprint().length)
    }

    @Test
    fun `拆分动作必须带拆点`() {
        assertFailsWith<IllegalArgumentException> { input(action = LeaveWriteAction.SPLIT) }
    }
}
