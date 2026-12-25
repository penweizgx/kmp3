package com.kmpc.attendance.application.query

import com.kmpc.attendance.application.port.AttendanceStorage
import com.kmpc.attendance.support.AttendanceAccessFixture
import com.kmpc.contracts.port.AttendanceEnrollmentQueryPort
import com.kmpc.contracts.port.CalendarQueryPort
import com.kmpc.contracts.port.ClazzQueryPort
import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.vo.CalendarDay
import com.kmpc.contracts.vo.ClazzStatus
import com.kmpc.contracts.vo.DayType
import java.time.YearMonth
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import org.mockito.Mockito

class AttendanceTodayOverviewTest {
    private val fixture = AttendanceAccessFixture()
    private val enrollment = Mockito.mock(AttendanceEnrollmentQueryPort::class.java)
    private val calendars = Mockito.mock(CalendarQueryPort::class.java)
    private val storage = Mockito.mock(AttendanceStorage::class.java)
    private val queries = AttendanceQueryService(
        fixture.guard, enrollment, calendars, Mockito.mock(ClazzQueryPort::class.java), storage,
    )

    @Test
    fun `休息日仍显示任教未结班人数且不读取其他班级`() {
        fixture.permissions += "attendance:day:read"
        fixture.allClasses = fixture.allClasses.map {
            if (it.clazzId == 402L) it.copy(status = ClazzStatus.CLOSED) else it
        }
        calendar(DayType.CAMPUS_HOLIDAY)
        members(403, fixture.student, 503)
        Mockito.`when`(storage.days(fixture.campus, listOf(fixture.student), fixture.today, fixture.today))
            .thenReturn(emptyList())

        val overview = queries.todayOverview(fixture.principal, null)
        assertEquals(AttendanceAccessScopeType.CLAZZ, overview.scope)
        val clazz = overview.clazzes.single()
        assertEquals(403L, clazz.clazzId)
        assertEquals(1, clazz.studentCount)
        assertEquals(AttendanceRosterSummary(0, 0, 0, 0, 0), clazz.summary)
        Mockito.verify(enrollment).primaryMembershipsForClazz(403, fixture.today, fixture.today)
        Mockito.verifyNoMoreInteractions(enrollment)
    }

    @Test
    fun `跨班重复主班拒绝统计且无需读取考勤事实`() {
        fixture.permissions += setOf("attendance:day:read", AttendancePermissions.CAMPUS_MANAGE)
        calendar(DayType.WORKING)
        members(401, fixture.student, 501)
        members(402, fixture.student, 502)
        assertFailsWith<BizException> { queries.todayOverview(fixture.principal, fixture.campus) }
        Mockito.verifyNoInteractions(storage)
    }

    private fun calendar(type: DayType) {
        val month = YearMonth.from(fixture.today)
        Mockito.`when`(calendars.monthView(fixture.campus, month))
            .thenReturn((1..month.lengthOfMonth()).map { CalendarDay(month.atDay(it), type) })
    }

    private fun members(clazzId: Long, studentId: Long, membershipId: Long) {
        Mockito.`when`(enrollment.primaryMembershipsForClazz(clazzId, fixture.today, fixture.today))
            .thenReturn(listOf(fixture.member(membershipId, clazzId, 1, null).copy(studentId = studentId)))
    }
}
