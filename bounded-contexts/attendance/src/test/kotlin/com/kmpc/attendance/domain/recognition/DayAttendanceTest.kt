package com.kmpc.attendance.domain.recognition

import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DayAttendanceTest {
    private val key = DayAttendanceKey(campusId = 1, studentId = 2, date = LocalDate.of(2026, 11, 12))
    private val owner = DayAttendanceAttribution(clazzId = 3, membershipId = 4)
    private val context = DayAttendanceChangeContext(
        attribution = owner,
        actorId = 5,
        commandId = UUID.fromString("b6fa89aa-1d31-4dff-b4a2-ceaa78635615"),
        occurredAt = Instant.parse("2026-11-12T01:00:00Z"),
    )

    @Test
    fun `签到取消后保持稳定身份与版本并可补录`() {
        val day = newDay()
        assertTrue(day.pendingEvents.isEmpty())

        val signed = day.signIn(context, "到校")
        assertNull(signed.before)
        assertNull(signed.baseVersion)
        assertEquals(DayAttendanceFact(DayAttendanceResult.PRESENT, "到校"), signed.after)
        assertRule(DayAttendanceViolation.PRESENT_ALREADY_RECORDED) { day.signIn(context) }
        day.markStored(0)

        val cancelled = day.cancel(context)
        assertEquals(0L, cancelled.baseVersion)
        assertEquals(signed.after, cancelled.before)
        assertNull(day.current)
        day.markStored(1)

        val supplemented = day.supplement(context, "与家长核实到校")
        assertEquals(DayAttendanceAction.SUPPLEMENT, supplemented.action)
        assertEquals(1L, supplemented.baseVersion)
        assertEquals("6", supplemented.aggregateId)
        assertEquals(listOf(signed, cancelled, supplemented), day.pendingEvents)
    }

    @Test
    fun `请假受理不覆盖已有到校 独立取消可保留原备注和申请关联`() {
        val original = DayAttendanceFact(DayAttendanceResult.PRESENT, "先前签到备注")
        val day = DayAttendance.restore(6, 7, key, owner, original, version = 12)
        val leave = DayAttendanceLeaveRef(recordId = 8, applicationId = 9)
        val historicalContext = context.copy(
            attribution = DayAttendanceAttribution(clazzId = 10, membershipId = 11),
            relatedLeaveApplicationId = 9,
        )

        assertRule(DayAttendanceViolation.PRESENT_CONFLICTS_WITH_LEAVE) {
            day.applyLeave(historicalContext, leave, "与家长和教师核实后纠正签到")
        }
        assertEquals(original, day.current)
        assertTrue(day.pendingEvents.isEmpty())

        val correction = day.cancel(historicalContext, "与家长和教师核实后纠正签到")
        assertEquals(original, correction.before)
        assertNull(correction.after)
        assertEquals(9L, correction.relatedLeaveApplicationId)
        assertEquals(owner, correction.previousAttribution)
        assertEquals(historicalContext.attribution, correction.attribution)
        assertEquals(12L, correction.baseVersion)
        assertEquals(context.actorId, correction.actorId)
        assertEquals(context.occurredAt, correction.occurredAt)
        assertEquals(context.commandId, correction.commandId)
        day.markStored(13)

        val applied = day.applyLeave(historicalContext.copy(commandId = UUID.randomUUID()), leave)
        assertNull(applied.before)
        assertEquals(DayAttendanceFact(DayAttendanceResult.ON_LEAVE, leave = leave), applied.after)
        assertEquals(13L, applied.baseVersion)
    }

    @Test
    fun `日命令不能改由有效请假记录管理的认定`() {
        val day = newDay()
        val leave = DayAttendanceLeaveRef(recordId = 8)
        val recorded = day.applyLeave(context, leave)
        assertRule(DayAttendanceViolation.LEAVE_ALREADY_EFFECTIVE) { day.signIn(context) }
        assertRule(DayAttendanceViolation.LEAVE_ALREADY_EFFECTIVE) { day.supplement(context) }
        assertRule(DayAttendanceViolation.LEAVE_ALREADY_EFFECTIVE) { day.cancel(context) }
        assertRule(DayAttendanceViolation.LEAVE_ALREADY_EFFECTIVE) { day.correct(context, null, "修正") }
        assertRule(DayAttendanceViolation.LEAVE_ALREADY_EFFECTIVE) { day.applyLeave(context, leave) }
        assertRule(DayAttendanceViolation.LEAVE_SOURCE_MISMATCH) { day.clearLeave(context, 9, "销假") }
        assertEquals(leave, day.current?.leave)
        assertEquals(listOf(recorded), day.pendingEvents)

        day.replaceLeave(context, expectedLeaveRecordId = 8, replacement = DayAttendanceLeaveRef(recordId = 9), reason = "拆分")
        assertRule(DayAttendanceViolation.LEAVE_SOURCE_MISMATCH) { day.clearLeave(context, 8, "旧记录") }
        val cleared = day.clearLeave(context, 9, "整条作废")
        assertEquals(9L, cleared.before?.leave?.recordId)
        assertNull(day.current)
    }

    @Test
    fun `修正只接受已有到校认定和明确原因`() {
        val day = newDay()
        assertRule(DayAttendanceViolation.PRESENT_NOT_RECORDED) { day.correct(context, "备注", "纠正") }

        day.signIn(context, "原备注")
        assertRule(DayAttendanceViolation.REASON_REQUIRED) { day.correct(context, "更正后备注", "") }
        val corrected = day.correct(context, "更正后备注", "确认原备注误填")
        assertEquals("原备注", corrected.before?.remark)
        assertEquals("更正后备注", corrected.after?.remark)
        assertEquals("确认原备注误填", corrected.reason)
    }

    private fun newDay(): DayAttendance = DayAttendance.start(6, 7, key, owner)

    private fun assertRule(violation: DayAttendanceViolation, block: () -> Unit) {
        assertEquals(violation, assertFailsWith<DayAttendanceRuleViolation>(block = block).violation)
    }
}
