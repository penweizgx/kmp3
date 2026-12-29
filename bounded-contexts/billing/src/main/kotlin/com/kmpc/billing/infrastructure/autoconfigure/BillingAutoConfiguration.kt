package com.kmpc.billing.infrastructure.autoconfigure

import com.kmpc.billing.application.BillingService
import com.kmpc.billing.domain.BillingOperationRecordedEvt
import com.kmpc.billing.infrastructure.persistence.JdbcBillingStore
import com.kmpc.contracts.port.BillingAdmissionPort
import com.kmpc.contracts.port.BillingSchoolPort
import com.kmpc.contracts.port.ParentBillingSummaryPort
import org.springframework.beans.factory.ObjectProvider
import com.kmpc.platform.domain.id.IdGenerator
import com.kmpc.platform.outbox.OutboxEventTypeRegistrar
import com.kmpc.platform.outbox.OutboxRecorder
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import tools.jackson.databind.json.JsonMapper
import java.time.Clock

@AutoConfiguration
@ConditionalOnProperty(prefix = "kmpc.persistence.database-isolation", name = ["enabled"], havingValue = "true")
class BillingAutoConfiguration {
    @Bean
    internal fun billingService(
        @Qualifier("tenantJdbcTemplate") jdbc: JdbcTemplate,
        @Qualifier("tenantTransactionManager") manager: PlatformTransactionManager,
        ids: IdGenerator,
        json: JsonMapper,
        school: BillingSchoolPort,
        clock: Clock,
        outbox: OutboxRecorder,
        admissions: ObjectProvider<BillingAdmissionPort>,
    ) = BillingService(JdbcBillingStore(jdbc, ids, json), school, clock, manager, outbox, admissions.ifAvailable)

    @Bean
    internal fun parentBillingSummaryPort(service: BillingService): ParentBillingSummaryPort =
        ParentBillingSummaryPort { campusId, studentId, today -> service.parentSummary(campusId, studentId, today) }

    @Bean
    fun billingEventTypes(): OutboxEventTypeRegistrar = OutboxEventTypeRegistrar {
        it.register("BillingOperationRecordedEvt", BillingOperationRecordedEvt::class)
    }
}
