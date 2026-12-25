package com.kmpc.attendance.application.command

import com.kmpc.attendance.application.query.AttendanceAccessGuard
import com.kmpc.attendance.domain.recognition.DayAttendance
import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.security.AccountPrincipal

/** 未自动装配；业务锁未完成前只验证内部授权与重放边界。 */
class GuardedDayAttendanceCommit(
    private val access: AttendanceAccessGuard,
    private val transactions: DayAttendanceTransactionPort,
) {
    fun commit(principal: AccountPrincipal, input: DayAttendanceWriteInput, change: () -> DayAttendance): DayAttendanceWriteReceipt {
        if (principal.accountId != input.actorId || principal.tenantId != input.tenantId) {
            throw BizException(ErrorCode.ACCESS_DENIED)
        }
        access.requireStudentObject(principal, input.key.campusId, input.key.studentId, "attendance:day:manage", java.time.YearMonth.from(input.key.date))
        transactions.replay(input)?.let { return it }
        access.requireStudentDay(
            principal, input.key.campusId, input.key.studentId, input.clazzId, input.key.date, "attendance:day:manage",
        )
        return transactions.commit(input, change)
    }
}
