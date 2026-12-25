package com.kmpc.enrollment.it

import com.kmpc.contracts.port.TransferAttendanceGuardPort
import java.time.LocalDate
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean

/** 模块测试显式假定外部考勤已齐备，真实缺失/并发检查由组合根验证。 */
@TestConfiguration(proxyBeanMethods = false)
class AttendanceTransferTestConfiguration {
    @Bean
    fun completeAttendanceForModuleTests(): TransferAttendanceGuardPort = object : TransferAttendanceGuardPort {
        override fun lockCalendar(year: Int) = Unit
        override fun requireComplete(studentId: Long, campusId: Long, sourceClazzId: Long, effectiveFrom: LocalDate) = Unit
    }
}
