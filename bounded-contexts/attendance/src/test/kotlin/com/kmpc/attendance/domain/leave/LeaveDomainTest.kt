package com.kmpc.attendance.domain.leave

import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class LeaveApplicationTest {
    private val today = LocalDate.of(2026, 11, 27)
    private val id1: (java.util.UUID) = java.util.UUID.randomUUID()

    private fun pending() = LeaveApplication.pending(
        501, 9000901, 201, 301, today, today.plusDays(2), LeaveType.SICK_LEAVE, "发烧",
    )

    @Test
    fun `待受理通过后状态与决定信息写入且只发一个事件`() {
        val app = pending()
        val event = app.approve(101, java.time.Instant.parse("2026-11-27T02:00:00Z"), id1)
        assertEquals(LeaveApplicationStatus.APPROVED, app.status)
        assertEquals(101L, app.decidedBy)
        assertEquals(LeaveDecision.APPROVE, event.decision)
        assertEquals(1, app.pendingEvents.size)
        assertEquals(501L, event.applicationId)
    }

    @Test
    fun `驳回必须带原因且不改日认定`() {
        val app = pending()
        assertFailsWith<LeaveRuleViolation> { app.reject(101, java.time.Instant.now(), "  ", id1) }
        val event = app.reject(101, java.time.Instant.now(), "证明不全", id1)
        assertEquals(LeaveApplicationStatus.REJECTED, app.status)
        assertEquals("证明不全", app.decisionReason)
        assertEquals(LeaveDecision.REJECT, event.decision)
    }

    @Test
    fun `已决定的申请不能再通过或驳回`() {
        val app = pending()
        app.approve(101, java.time.Instant.now(), id1)
        assertFailsWith<LeaveRuleViolation> { app.approve(101, java.time.Instant.now(), id1) }
        assertFailsWith<LeaveRuleViolation> { app.reject(101, java.time.Instant.now(), "重复", id1) }
    }

    @Test
    fun `区间倒置或原因为空在构造时拒绝`() {
        assertFailsWith<IllegalArgumentException> {
            LeaveApplication.pending(1, 9000901, 201, 301, today, today.minusDays(1), LeaveType.SICK_LEAVE, "原因")
        }
        assertFailsWith<IllegalArgumentException> {
            LeaveApplication.pending(1, 9000901, 201, 301, today, today, LeaveType.SICK_LEAVE, " ")
        }
    }
}

class EffectiveLeaveTest {
    private val day = LocalDate.of(2026, 11, 27)
    private val command = java.util.UUID.randomUUID()

    private fun active() = EffectiveLeave.record(
        601, 9000901, 201, 301, LeaveType.SICK_LEAVE, LeaveSourceType.APPLICATION, 501,
        day, day.plusDays(4),
        listOf(EffectiveLeaveCoverage(day), EffectiveLeaveCoverage(day.plusDays(1)), EffectiveLeaveCoverage(day.plusDays(4))),
    )

    @Test
    fun `销假自返校日含当天起清除覆盖且保留返校前覆盖`() {
        val record = active()
        val event = record.end(101, java.time.Instant.now(), "提前复课", day.plusDays(2), command)
        assertEquals(EffectiveLeaveStatus.ENDED, record.status)
        assertEquals(listOf(day, day.plusDays(1)), record.coverages.map { it.date })
        assertEquals(day.plusDays(2), record.endedOn, "销假记录返校日（含当天已清除）")
        assertEquals(listOf(day.plusDays(4)), event.changedDates)
    }

    @Test
    fun `拆分保留拆点前区间并产出同源子记录`() {
        val record = active()
        record.split(101, java.time.Instant.now(), "跨月拆分", day.plusDays(2), command)
        assertEquals(EffectiveLeaveStatus.SPLIT, record.status)
        assertEquals(day.plusDays(1), record.toDate)
        val child = EffectiveLeave.childOf(record, 602, day.plusDays(2), day.plusDays(4), listOf(EffectiveLeaveCoverage(day.plusDays(4))))
        assertEquals(record.id, child.parentRecordId)
        assertEquals(record.sourceApplicationId, child.sourceApplicationId)
    }

    @Test
    fun `作废清除全部覆盖并保留状态`() {
        val record = active()
        val event = record.void(101, java.time.Instant.now(), "录错", command)
        assertTrue(record.coverages.isEmpty())
        assertEquals(EffectiveLeaveStatus.VOIDED, record.status)
        assertEquals(3, event.changedDates.size)
        assertFailsWith<LeaveRuleViolation> { record.adjust(101, java.time.Instant.now(), "再改", day, day, emptyList(), command) }
    }

    @Test
    fun `申请来源必须带申请引用且覆盖日不得重复`() {
        assertFailsWith<IllegalArgumentException> {
            EffectiveLeave.record(1, 9000901, 201, 301, LeaveType.SICK_LEAVE, LeaveSourceType.APPLICATION, null, day, day, listOf(EffectiveLeaveCoverage(day)))
        }
        assertFailsWith<IllegalArgumentException> {
            EffectiveLeave.record(1, 9000901, 201, 301, LeaveType.SICK_LEAVE, LeaveSourceType.DIRECT, null, day, day,
                listOf(EffectiveLeaveCoverage(day), EffectiveLeaveCoverage(day)))
        }
    }
}
