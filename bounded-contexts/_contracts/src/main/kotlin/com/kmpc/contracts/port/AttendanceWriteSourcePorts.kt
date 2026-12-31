package com.kmpc.contracts.port

import com.kmpc.contracts.vo.CalendarDay
import java.time.LocalDate
import java.time.YearMonth

/** 在调用者事务内持有年度共享锁，并显式读取最新校历。 */
interface AttendanceCalendarWritePort {
    fun prepareYears(years: Collection<Int>) = Unit
    fun lockYears(years: Collection<Int>)
    fun currentMonth(campusId: Long, month: YearMonth): List<CalendarDay>
}

/** 学生锁必须持有到调用者事务提交，主班当前读不能复用普通历史快照。 */
interface AttendanceEnrollmentWritePort {
    fun lockStudent(studentId: Long): Boolean
    fun currentPrimaryMemberships(studentId: Long, from: LocalDate, to: LocalDate): List<AttendancePrimaryMembership>

    /** 报表发布前确保班级来源修订锚点存在（避免首次竞争 gap 锁）。 */
    fun prepareClazzSource(clazzId: Long) = Unit

    /** 在调用者事务内对班级来源修订锚点加共享锁并返回当前 revision。 */
    fun lockClazzSource(clazzId: Long): Long = 0L

    /** 持班级来源共享锁后的当前读：返回班级窗口内全部主班归属。 */
    fun currentPrimaryMembershipsForClazz(clazzId: Long, from: LocalDate, to: LocalDate): List<AttendancePrimaryMembership> = emptyList()
}

/** enrollment 强制依赖；首次主班调班在实际写入前检查真实日事实完整性。 */
interface TransferAttendanceGuardPort {
    fun prepareCalendar(year: Int) = Unit
    fun lockCalendar(year: Int)
    fun requireComplete(studentId: Long, campusId: Long, sourceClazzId: Long, effectiveFrom: LocalDate)
}

class AttendanceSourceUnavailableException(val reasonCode: String, cause: Throwable? = null) :
    RuntimeException(reasonCode, cause)
