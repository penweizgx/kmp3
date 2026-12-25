package com.kmpc.attendance.domain.report

import com.kmpc.attendance.domain.recognition.DayAttendanceResult
import java.math.BigDecimal
import java.math.MathContext
import java.time.LocalDate

/** 调用方先校验有效归档，并为该班筛出每名学生实际应考勤日期。 */
data class ArchivedStudentAttendance(
    val requiredDates: Set<LocalDate>,
    val archivedResults: Map<LocalDate, DayAttendanceResult>,
)

data class ReportAttendanceTotals(
    val requiredDays: Int,
    val presentDays: Int,
    val leaveDays: Int,
)

data class StudentAttendanceReportStatistics(
    val studentId: Long,
    val totals: ReportAttendanceTotals,
    val attendanceRate: BigDecimal?,
)

sealed interface ClassAttendanceReportStatistics {
    data class Complete(
        val students: List<StudentAttendanceReportStatistics>,
        val totals: ReportAttendanceTotals,
        val attendanceRate: BigDecimal?,
    ) : ClassAttendanceReportStatistics

    data class MissingFacts(
        val datesByStudent: Map<Long, List<LocalDate>>,
    ) : ClassAttendanceReportStatistics
}

/**
 * 按当前校历和历史主班归属确定的日期，只汇总已归档的最终认定。
 * 缺少任一必需认定即返回完整阻塞清单。归档里属于其他班级或退出当前统计口径的日期会被忽略。
 * 出勤率为百分数，应用层展示时统一保留位数。零日学生不参与班级个人率平均。
 */
fun calculateClassAttendanceReport(
    studentsById: Map<Long, ArchivedStudentAttendance>,
): ClassAttendanceReportStatistics {
    val orderedStudents = studentsById.toSortedMap()
    val missing = buildMap {
        orderedStudents.forEach { (studentId, source) ->
            val missingDates = source.requiredDates - source.archivedResults.keys
            if (missingDates.isNotEmpty()) put(studentId, missingDates.sorted())
        }
    }
    if (missing.isNotEmpty()) return ClassAttendanceReportStatistics.MissingFacts(missing)

    val students = orderedStudents.map { (studentId, source) ->
        val presentDays = source.requiredDates.count { source.archivedResults.getValue(it) == DayAttendanceResult.PRESENT }
        val requiredDays = source.requiredDates.size
        val attendanceRate = if (requiredDays == 0) {
            null
        } else {
            presentDays.toBigDecimal().movePointRight(2).divide(requiredDays.toBigDecimal(), MathContext.DECIMAL128)
        }
        StudentAttendanceReportStatistics(
            studentId = studentId,
            totals = ReportAttendanceTotals(requiredDays, presentDays, requiredDays - presentDays),
            attendanceRate = attendanceRate,
        )
    }
    val personalRates = students.mapNotNull { it.attendanceRate }
    val attendanceRate = if (personalRates.isEmpty()) {
        null
    } else {
        personalRates.fold(BigDecimal.ZERO, BigDecimal::add)
            .divide(personalRates.size.toBigDecimal(), MathContext.DECIMAL128)
    }
    return ClassAttendanceReportStatistics.Complete(
        students = students,
        totals = ReportAttendanceTotals(
            requiredDays = students.sumOf { it.totals.requiredDays },
            presentDays = students.sumOf { it.totals.presentDays },
            leaveDays = students.sumOf { it.totals.leaveDays },
        ),
        attendanceRate = attendanceRate,
    )
}
