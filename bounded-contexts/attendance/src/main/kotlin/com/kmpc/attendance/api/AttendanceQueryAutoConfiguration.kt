package com.kmpc.attendance.api

import com.kmpc.attendance.application.query.AttendanceBusinessDate
import com.kmpc.attendance.application.query.AttendanceScopeQuery
import com.kmpc.contracts.port.AttendanceEnrollmentQueryPort
import com.kmpc.contracts.port.CalendarQueryPort
import com.kmpc.contracts.port.ClazzQueryPort
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.context.annotation.Bean

/** 装配考勤读用例，供后续通过对象授权的入站接口调用。 */
@AutoConfiguration
class AttendanceQueryAutoConfiguration {

    @Bean
    fun attendanceQueries(
        access: com.kmpc.attendance.application.query.AttendanceAccessGuard,
        enrollment: AttendanceEnrollmentQueryPort,
        calendars: CalendarQueryPort,
        clazzes: ClazzQueryPort,
        storage: com.kmpc.attendance.application.port.AttendanceStorage,
        archives: com.kmpc.attendance.application.archive.AttendanceArchivePort,
    ): com.kmpc.attendance.application.query.AttendanceQueryService =
        com.kmpc.attendance.application.query.AttendanceQueryService(access, enrollment, calendars, clazzes, storage, archives)

    @Bean
    fun attendanceDayController(
        queries: com.kmpc.attendance.application.query.AttendanceQueryService,
        commands: com.kmpc.attendance.application.command.DayAttendanceCommandService,
    ): AttendanceDayController = AttendanceDayController(queries, commands)

    @Bean
    fun attendanceTransferGuard(
        calendars: com.kmpc.contracts.port.AttendanceCalendarWritePort,
        enrollment: com.kmpc.contracts.port.AttendanceEnrollmentWritePort,
        storage: com.kmpc.attendance.application.port.AttendanceStorage,
    ): com.kmpc.contracts.port.TransferAttendanceGuardPort =
        com.kmpc.attendance.application.command.AttendanceTransferGuard(calendars, enrollment, storage)

    @Bean
    fun attendanceDayCommands(
        access: com.kmpc.attendance.application.query.AttendanceAccessGuard,
        calendars: com.kmpc.contracts.port.AttendanceCalendarWritePort,
        enrollment: com.kmpc.contracts.port.AttendanceEnrollmentWritePort,
        storage: com.kmpc.attendance.application.port.AttendanceStorage,
        commits: com.kmpc.attendance.application.command.DayAttendanceTransactionPort,
        transactions: com.kmpc.attendance.application.port.AttendanceTransactions,
        ids: com.kmpc.platform.domain.id.IdGenerator,
        clock: java.time.Clock,
        zones: com.kmpc.contracts.port.CampusTimeZoneQueryPort,
    ): com.kmpc.attendance.application.command.DayAttendanceCommandService =
        com.kmpc.attendance.application.command.DayAttendanceCommandService(access, calendars, enrollment, storage, commits, transactions, ids, clock, zones)

    @Bean
    fun attendanceAccessGuard(
        tenantIds: com.kmpc.attendance.application.query.AttendanceTenantIdProvider,
        staff: com.kmpc.contracts.port.StaffDirectoryPort,
        rolePermissions: com.kmpc.contracts.port.AttendanceRolePermissionsPort,
        teachings: com.kmpc.contracts.port.AttendanceStaffingQueryPort,
        campusClazzes: com.kmpc.contracts.port.AttendanceClazzQueryPort,
        clazzes: ClazzQueryPort,
        enrollment: AttendanceEnrollmentQueryPort,
        transfers: com.kmpc.contracts.port.AttendanceTransferQueryPort,
        businessDate: AttendanceBusinessDate,
    ): com.kmpc.attendance.application.query.AttendanceAccessGuard =
        com.kmpc.attendance.application.query.AttendanceAccessGuard(tenantIds, staff, rolePermissions, teachings, campusClazzes, clazzes, enrollment, transfers, businessDate)

    @Bean
    fun attendanceAccessScopeController(access: com.kmpc.attendance.application.query.AttendanceAccessGuard): AttendanceAccessScopeController =
        AttendanceAccessScopeController(access)

    @Bean
    fun attendanceScopeQuery(
        businessDate: AttendanceBusinessDate,
        calendars: CalendarQueryPort,
        enrollment: AttendanceEnrollmentQueryPort,
        clazzes: ClazzQueryPort,
    ): AttendanceScopeQuery = AttendanceScopeQuery(businessDate, calendars, enrollment, clazzes)

    @Bean
    fun leaveQueries(
        access: com.kmpc.attendance.application.query.AttendanceAccessGuard,
        port: com.kmpc.attendance.application.leave.LeaveQueryPort,
    ): com.kmpc.attendance.application.leave.LeaveQueryService =
        com.kmpc.attendance.application.leave.LeaveQueryService(access, port)

    @Bean
    fun leaveCommands(
        access: com.kmpc.attendance.application.query.AttendanceAccessGuard,
        calendars: com.kmpc.contracts.port.AttendanceCalendarWritePort,
        enrollment: com.kmpc.contracts.port.AttendanceEnrollmentWritePort,
        storage: com.kmpc.attendance.application.port.AttendanceStorage,
        leaveTransactions: com.kmpc.attendance.application.leave.LeaveTransactionPort,
        transactions: com.kmpc.attendance.application.port.AttendanceTransactions,
        applicationQueries: com.kmpc.attendance.application.leave.LeaveQueryPort,
        ids: com.kmpc.platform.domain.id.IdGenerator,
        clock: java.time.Clock,
    ): com.kmpc.attendance.application.leave.LeaveCommandService =
        com.kmpc.attendance.application.leave.LeaveCommandService(
            access, calendars, enrollment, storage, leaveTransactions, transactions, applicationQueries, ids, clock,
        )

    @Bean
    fun leaveController(
        queries: com.kmpc.attendance.application.leave.LeaveQueryService,
        commands: com.kmpc.attendance.application.leave.LeaveCommandService,
    ): LeaveController = LeaveController(queries, commands)

    @Bean
    fun attendanceMonthQueries(
        access: com.kmpc.attendance.application.query.AttendanceAccessGuard,
        enrollment: AttendanceEnrollmentQueryPort,
        calendars: CalendarQueryPort,
        storage: com.kmpc.attendance.application.port.AttendanceStorage,
        archives: com.kmpc.attendance.application.archive.AttendanceArchivePort,
    ): com.kmpc.attendance.application.archive.AttendanceMonthQueryService =
        com.kmpc.attendance.application.archive.AttendanceMonthQueryService(access, enrollment, calendars, storage, archives)

    @Bean
    fun attendanceArchiveCommands(
        access: com.kmpc.attendance.application.query.AttendanceAccessGuard,
        calendars: com.kmpc.contracts.port.AttendanceCalendarWritePort,
        enrollment: com.kmpc.contracts.port.AttendanceEnrollmentWritePort,
        clazzes: ClazzQueryPort,
        storage: com.kmpc.attendance.application.port.AttendanceStorage,
        archives: com.kmpc.attendance.application.archive.AttendanceArchivePort,
        transactions: com.kmpc.attendance.application.port.AttendanceTransactions,
        clock: java.time.Clock,
    ): com.kmpc.attendance.application.archive.AttendanceArchiveCommandService =
        com.kmpc.attendance.application.archive.AttendanceArchiveCommandService(
            access, calendars, enrollment, clazzes, storage, archives, transactions, clock,
        )

    @Bean
    fun attendanceMonthController(
        queries: com.kmpc.attendance.application.archive.AttendanceMonthQueryService,
        commands: com.kmpc.attendance.application.archive.AttendanceArchiveCommandService,
    ): AttendanceMonthController = AttendanceMonthController(queries, commands)

    @Bean
    fun classAttendanceReportService(
        access: com.kmpc.attendance.application.query.AttendanceAccessGuard,
        calendars: CalendarQueryPort,
        calendarWrites: com.kmpc.contracts.port.AttendanceCalendarWritePort,
        enrollment: AttendanceEnrollmentQueryPort,
        enrollmentWrites: com.kmpc.contracts.port.AttendanceEnrollmentWritePort,
        clazzes: ClazzQueryPort,
        campusClazzes: com.kmpc.contracts.port.AttendanceClazzQueryPort,
        archives: com.kmpc.attendance.application.archive.AttendanceArchivePort,
        reports: com.kmpc.attendance.application.report.ClassReportStoragePort,
        transactions: com.kmpc.attendance.application.port.AttendanceTransactions,
        clock: java.time.Clock,
        businessDate: AttendanceBusinessDate,
    ): com.kmpc.attendance.application.report.ClassAttendanceReportService =
        com.kmpc.attendance.application.report.ClassAttendanceReportService(
            access, calendars, calendarWrites, enrollment, enrollmentWrites, clazzes,
            campusClazzes, archives, reports, transactions, clock, businessDate,
        )

    @Bean
    fun classReportController(
        reports: com.kmpc.attendance.application.report.ClassAttendanceReportService,
    ): ClassReportController = ClassReportController(reports)
}
