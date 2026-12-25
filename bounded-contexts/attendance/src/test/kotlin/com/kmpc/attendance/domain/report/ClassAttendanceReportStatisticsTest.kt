package com.kmpc.attendance.domain.report

import com.kmpc.attendance.domain.recognition.DayAttendanceResult.ON_LEAVE
import com.kmpc.attendance.domain.recognition.DayAttendanceResult.PRESENT
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class ClassAttendanceReportStatisticsTest {

    @Test
    fun `班级出勤率按个人等权计算并排除零分母学生`() {
        val days = (1..10).map(::day)
        val report = assertIs<ClassAttendanceReportStatistics.Complete>(
            calculateClassAttendanceReport(
                mapOf(
                    3L to ArchivedStudentAttendance(emptySet(), emptyMap()),
                    1L to ArchivedStudentAttendance(setOf(day(1)), mapOf(day(1) to PRESENT)),
                    2L to ArchivedStudentAttendance(
                        days.toSet(),
                        days.associateWith { if (it.dayOfMonth <= 5) PRESENT else ON_LEAVE },
                    ),
                ),
            ),
        )

        assertEquals(listOf(1L, 2L, 3L), report.students.map { it.studentId })
        assertEquals(listOf(100.toBigDecimal(), 50.toBigDecimal(), null), report.students.map { it.attendanceRate })
        assertEquals(ReportAttendanceTotals(11, 6, 5), report.totals)
        assertEquals(75.toBigDecimal(), report.attendanceRate)
    }

    @Test
    fun `转班学生共用归档但只统计各班应考勤日期`() {
        val daysInA = setOf(day(12), day(13))
        val daysInB = setOf(day(16), day(17))
        val sharedArchive = mapOf(day(12) to ON_LEAVE, day(13) to PRESENT, day(16) to PRESENT, day(17) to PRESENT)
        val a = assertIs<ClassAttendanceReportStatistics.Complete>(
            calculateClassAttendanceReport(
                mapOf(
                    1L to ArchivedStudentAttendance(daysInA, sharedArchive),
                    2L to ArchivedStudentAttendance(daysInA + daysInB, (daysInA + daysInB).associateWith { PRESENT }),
                ),
            ),
        )
        val b = assertIs<ClassAttendanceReportStatistics.Complete>(
            calculateClassAttendanceReport(mapOf(1L to ArchivedStudentAttendance(daysInB, sharedArchive))),
        )

        assertEquals(ReportAttendanceTotals(2, 1, 1), a.students.first().totals)
        assertEquals(ReportAttendanceTotals(6, 5, 1), a.totals)
        assertEquals(75.toBigDecimal(), a.attendanceRate)
        assertEquals(ReportAttendanceTotals(2, 2, 0), b.totals)
        assertEquals(100.toBigDecimal(), b.attendanceRate)
    }

    @Test
    fun `整月无应考勤仍保留学生及为零的统计`() {
        val report = assertIs<ClassAttendanceReportStatistics.Complete>(
            calculateClassAttendanceReport(
                mapOf(
                    1L to ArchivedStudentAttendance(emptySet(), mapOf(day(12) to PRESENT)),
                    2L to ArchivedStudentAttendance(emptySet(), emptyMap()),
                ),
            ),
        )

        assertEquals(listOf(1L, 2L), report.students.map { it.studentId })
        assertEquals(List(2) { ReportAttendanceTotals(0, 0, 0) }, report.students.map { it.totals })
        assertEquals(listOf(null, null), report.students.map { it.attendanceRate })
        assertEquals(ReportAttendanceTotals(0, 0, 0), report.totals)
        assertNull(report.attendanceRate)
    }

    @Test
    fun `缺少必要归档事实时返回各学生阻塞日期`() {
        val missing = assertIs<ClassAttendanceReportStatistics.MissingFacts>(
            calculateClassAttendanceReport(
                mapOf(
                    1L to ArchivedStudentAttendance(setOf(day(18), day(12), day(16)), mapOf(day(16) to PRESENT)),
                    2L to ArchivedStudentAttendance(setOf(day(18)), mapOf(day(18) to ON_LEAVE)),
                    3L to ArchivedStudentAttendance(setOf(day(18)), emptyMap()),
                ),
            ),
        )

        assertEquals(mapOf(1L to listOf(day(12), day(18)), 3L to listOf(day(18))), missing.datesByStudent)
    }

    @Test
    fun `有应考勤而全请假的零出勤率参与平均且统计前不舍入展示精度`() {
        val report = assertIs<ClassAttendanceReportStatistics.Complete>(
            calculateClassAttendanceReport(
                mapOf(
                    1L to ArchivedStudentAttendance(
                        setOf(day(1), day(2), day(3)),
                        mapOf(day(1) to PRESENT, day(2) to PRESENT, day(3) to ON_LEAVE),
                    ),
                    2L to ArchivedStudentAttendance(setOf(day(1)), mapOf(day(1) to ON_LEAVE)),
                ),
            ),
        )

        assertEquals(BigDecimal.ZERO, report.students.last().attendanceRate)
        assertEquals(BigDecimal("33.33"), report.attendanceRate?.setScale(2, RoundingMode.HALF_UP))
    }

    private fun day(dayOfMonth: Int): LocalDate = LocalDate.of(2026, 11, dayOfMonth)
}
