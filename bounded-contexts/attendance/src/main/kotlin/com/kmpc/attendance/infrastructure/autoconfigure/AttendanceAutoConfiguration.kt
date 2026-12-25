package com.kmpc.attendance.infrastructure.autoconfigure

import org.springframework.beans.factory.annotation.Qualifier
import com.kmpc.attendance.application.query.AttendanceBusinessDate
import com.kmpc.attendance.infrastructure.time.CampusBusinessClock
import com.kmpc.attendance.infrastructure.outbox.AttendanceEventTypeRegistrar
import com.kmpc.attendance.infrastructure.persistence.JpaDayAttendanceRepository
import com.kmpc.contracts.port.CampusTimeZoneQueryPort
import com.kmpc.platform.outbox.OutboxEventTypeRegistrar
import jakarta.persistence.EntityManager
import java.time.Clock
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.context.annotation.Bean

@AutoConfiguration
class AttendanceAutoConfiguration {

    @Bean
    fun attendanceStorage(@Qualifier("tenantEntityManager") entityManager: EntityManager, ids: com.kmpc.platform.domain.id.IdGenerator): com.kmpc.attendance.application.port.AttendanceStorage =
        com.kmpc.attendance.infrastructure.persistence.JpaAttendanceStorage(entityManager, ids)

    @Bean
    fun attendanceTransactions(@Qualifier("tenantTransactionManager") manager: org.springframework.transaction.PlatformTransactionManager): com.kmpc.attendance.application.port.AttendanceTransactions =
        com.kmpc.attendance.infrastructure.persistence.SpringAttendanceTransactions(manager)

    @Bean
    fun attendanceDayCommits(
        @Qualifier("tenantEntityManager") entityManager: EntityManager,
        outbox: com.kmpc.platform.outbox.OutboxRecorder,
        @Qualifier("tenantTransactionManager") manager: org.springframework.transaction.PlatformTransactionManager,
    ): com.kmpc.attendance.application.command.DayAttendanceTransactionPort =
        com.kmpc.attendance.infrastructure.persistence.JpaDayAttendanceUnitOfWork(entityManager, outbox, manager)

    @Bean
    fun attendanceResources(): com.kmpc.contracts.port.ResourceCatalogPort =
        com.kmpc.attendance.infrastructure.resource.AttendanceResourceCatalog()

    @Bean
    fun attendanceTenantIds(): com.kmpc.attendance.application.query.AttendanceTenantIdProvider =
        com.kmpc.attendance.application.query.AttendanceTenantIdProvider { com.kmpc.platform.persistence.tenant.TenantContext.require() }

    @Bean
    fun attendanceDayRepository(@Qualifier("tenantEntityManager") entityManager: EntityManager): JpaDayAttendanceRepository =
        JpaDayAttendanceRepository(entityManager)

    @Bean
    fun attendanceEventTypes(): OutboxEventTypeRegistrar = AttendanceEventTypeRegistrar()

    @Bean
    fun attendanceBusinessDate(clock: Clock, timeZones: CampusTimeZoneQueryPort): AttendanceBusinessDate =
        CampusBusinessClock(clock, timeZones)

    @Bean
    fun leaveQueryPort(@Qualifier("tenantEntityManager") entityManager: EntityManager): com.kmpc.attendance.application.leave.LeaveQueryPort =
        com.kmpc.attendance.infrastructure.persistence.JpaLeaveQueryAdapter(entityManager)

    @Bean
    fun leaveTransactions(
        @Qualifier("tenantEntityManager") entityManager: EntityManager,
        outbox: com.kmpc.platform.outbox.OutboxRecorder,
        ids: com.kmpc.platform.domain.id.IdGenerator,
        @Qualifier("tenantTransactionManager") manager: org.springframework.transaction.PlatformTransactionManager,
    ): com.kmpc.attendance.application.leave.LeaveTransactionPort =
        com.kmpc.attendance.infrastructure.persistence.JpaLeaveUnitOfWork(entityManager, outbox, ids, manager)
}
