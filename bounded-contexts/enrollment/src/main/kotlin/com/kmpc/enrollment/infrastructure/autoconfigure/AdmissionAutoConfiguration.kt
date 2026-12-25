package com.kmpc.enrollment.infrastructure.autoconfigure

import com.kmpc.contracts.port.AttendanceClazzQueryPort
import com.kmpc.contracts.port.AttendanceRolePermissionsPort
import com.kmpc.contracts.port.CampusTimeZoneQueryPort
import com.kmpc.contracts.port.StaffDirectoryPort
import com.kmpc.contracts.port.StructureQueryPort
import com.kmpc.enrollment.application.admission.Admissions
import com.kmpc.enrollment.application.command.StudentCommandHandler
import com.kmpc.enrollment.domain.admission.AdmissionEnrolledEvt
import com.kmpc.enrollment.domain.admission.AdmissionNoteAddedEvt
import com.kmpc.enrollment.domain.admission.AdmissionNoteRevisedEvt
import com.kmpc.enrollment.domain.admission.AdmissionRegisteredEvt
import com.kmpc.enrollment.domain.admission.AdmissionRevisedEvt
import com.kmpc.enrollment.domain.admission.AdmissionStageChangedEvt
import com.kmpc.enrollment.domain.port.StudentRepository
import com.kmpc.enrollment.infrastructure.persistence.AdmissionAccess
import com.kmpc.enrollment.infrastructure.persistence.AdmissionQueries
import com.kmpc.enrollment.infrastructure.persistence.AdmissionService
import com.kmpc.platform.outbox.OutboxEventTypeRegistrar
import com.kmpc.platform.outbox.OutboxRecorder
import jakarta.persistence.EntityManager
import java.time.Clock
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.jdbc.core.JdbcTemplate
import tools.jackson.databind.json.JsonMapper

@AutoConfiguration
@ConditionalOnProperty(prefix = "kmpc.persistence.database-isolation", name = ["enabled"], havingValue = "true")
class AdmissionAutoConfiguration {
    @Bean
    fun admissionQueries(@Qualifier("tenantEntityManager") em: EntityManager) = AdmissionQueries(em)

    @Bean
    fun admissions(
        @Qualifier("tenantEntityManager") em: EntityManager,
        @Qualifier("tenantJdbcTemplate") jdbc: JdbcTemplate,
        json: JsonMapper,
        reads: AdmissionQueries,
        staff: StaffDirectoryPort,
        roles: AttendanceRolePermissionsPort,
        campuses: AttendanceClazzQueryPort,
        structure: StructureQueryPort,
        zones: CampusTimeZoneQueryPort,
        students: StudentRepository,
        studentCommands: StudentCommandHandler,
        outbox: OutboxRecorder,
        clock: Clock,
    ): Admissions = AdmissionService(em, jdbc, json, reads, AdmissionAccess(staff, roles, campuses, structure, zones),
        students, studentCommands, outbox, clock)

    @Bean
    fun admissionEventRegistrar() = OutboxEventTypeRegistrar { codec ->
        codec.register("AdmissionRegisteredEvt", AdmissionRegisteredEvt::class)
        codec.register("AdmissionRevisedEvt", AdmissionRevisedEvt::class)
        codec.register("AdmissionStageChangedEvt", AdmissionStageChangedEvt::class)
        codec.register("AdmissionNoteAddedEvt", AdmissionNoteAddedEvt::class)
        codec.register("AdmissionNoteRevisedEvt", AdmissionNoteRevisedEvt::class)
        codec.register("AdmissionEnrolledEvt", AdmissionEnrolledEvt::class)
    }
}
