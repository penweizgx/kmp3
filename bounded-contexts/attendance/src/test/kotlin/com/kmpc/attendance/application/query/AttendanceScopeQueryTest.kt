package com.kmpc.attendance.application.query

import com.kmpc.contracts.port.AttendanceEnrollmentQueryPort
import com.kmpc.contracts.port.AttendancePrimaryMembership
import com.kmpc.contracts.port.CalendarQueryPort
import com.kmpc.contracts.port.ClazzQueryPort
import com.kmpc.contracts.vo.CalendarDay
import com.kmpc.contracts.vo.DayType
import java.time.LocalDate
import java.time.YearMonth
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.mockito.Mockito

class AttendanceScopeQueryTest {

    private val month = YearMonth.of(2028, 2)
    private val calendars = Mockito.mock(CalendarQueryPort::class.java)
    private val enrollment = Mockito.mock(AttendanceEnrollmentQueryPort::class.java)
    private val clazzes = Mockito.mock(ClazzQueryPort::class.java)
    private val service = AttendanceScopeQuery(AttendanceBusinessDate { day(20) }, calendars, enrollment, clazzes)

    @Test
    fun `月表按学生合并真实区间 即使整月无应考勤日也保留学生行`() {
        Mockito.`when`(clazzes.campusOf(11)).thenReturn(1)
        Mockito.`when`(calendars.monthView(1, month)).thenReturn(monthCalendar())
        Mockito.`when`(enrollment.primaryMembershipsForClazz(11, day(1), day(29))).thenReturn(
            listOf(membership(41, 11, day(1), day(14)), membership(42, 11, day(20), day(29))),
        )

        val result = service.forClassMonth(1, 11, month)

        assertTrue(result.calendar.workingDays.isEmpty())
        val member = result.members.single()
        assertEquals(101L, member.studentId)
        assertEquals(listOf(day(1), day(20)), member.memberships.map { it.membership.effectiveFrom })
        assertTrue(member.memberships.all { it.requiredDays.isEmpty() })
    }

    @Test
    fun `学生实时月范围按校区和主班区间取交集 转班生效日归新班`() {
        Mockito.`when`(enrollment.studentExists(101)).thenReturn(true)
        Mockito.`when`(calendars.monthView(1, month)).thenReturn(monthCalendar(14, 15, 18, 29))
        Mockito.`when`(enrollment.primaryMembershipsForStudent(101, day(1), day(29))).thenReturn(
            listOf(
                membership(41, 11, day(1), day(14)),
                membership(42, 12, day(15), day(20)),
                membership(43, 21, day(21), day(29), campusId = 2),
            ),
        )

        val result = service.forStudentMonth(1, 101, month)

        assertEquals(day(20), result.calendar.today)
        assertEquals(listOf(day(14)), result.memberships[0].requiredDays)
        assertEquals(listOf(day(15), day(18)), result.memberships[1].requiredDays)
        assertEquals(listOf(11L, 12L), result.memberships.map { it.membership.clazzId })
    }

    @Test
    fun `日查询窗口只含目标日 非考勤仍保留主班事实`() {
        Mockito.`when`(clazzes.campusOf(11)).thenReturn(1)
        Mockito.`when`(calendars.monthView(1, month)).thenReturn(monthCalendar(14, 16))
        Mockito.`when`(enrollment.primaryMembershipsForClazz(11, day(15), day(15))).thenReturn(
            listOf(membership(41, 11, day(15), day(15))),
        )

        val result = service.forClassDay(1, 11, day(15))

        assertEquals(day(15), result.members.single().memberships.single().membership.effectiveFrom)
        assertTrue(result.members.single().memberships.single().requiredDays.isEmpty())
        Mockito.verify(enrollment).primaryMembershipsForClazz(11, day(15), day(15))
    }

    @Test
    fun `校历缺日期不会被视为零考勤月`() {
        Mockito.`when`(clazzes.campusOf(11)).thenReturn(1)
        Mockito.`when`(calendars.monthView(1, month)).thenReturn(monthCalendar().dropLast(1))

        assertFailsWith<IllegalStateException> { service.forClassMonth(1, 11, month) }
        Mockito.verifyNoInteractions(enrollment)
    }

    @Test
    fun `班级校区不匹配时无需读取日历及归属`() {
        Mockito.`when`(clazzes.campusOf(11)).thenReturn(2)

        assertFailsWith<IllegalArgumentException> { service.forClassMonth(1, 11, month) }
        Mockito.verifyNoInteractions(calendars, enrollment)
    }

    private fun membership(
        id: Long,
        clazzId: Long,
        from: LocalDate,
        to: LocalDate,
        campusId: Long = 1,
    ): AttendancePrimaryMembership = AttendancePrimaryMembership(
        membershipId = id,
        studentId = 101,
        studentName = "学生甲",
        clazzId = clazzId,
        campusId = campusId,
        membershipFrom = from,
        membershipTo = to,
        effectiveFrom = from,
        effectiveTo = to,
    )

    private fun monthCalendar(vararg workingDays: Int): List<CalendarDay> = (1..29).map { day ->
        val type = if (day in workingDays) DayType.CAMPUS_WORKDAY else DayType.CAMPUS_HOLIDAY
        CalendarDay(month.atDay(day), type)
    }

    private fun day(day: Int): LocalDate = month.atDay(day)
}
