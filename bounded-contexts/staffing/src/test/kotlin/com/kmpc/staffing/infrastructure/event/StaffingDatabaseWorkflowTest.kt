package com.kmpc.staffing.infrastructure.event

import com.kmpc.contracts.event.OnboardingStep
import com.kmpc.contracts.event.TenantRegisteredEvt
import com.kmpc.contracts.port.OnboardingStepReportingPort
import com.kmpc.platform.outbox.EventDeduplicationStore
import com.kmpc.platform.outbox.IdempotentConsumerFactory
import com.kmpc.platform.outbox.TransactionBoundary
import com.kmpc.staffing.application.onboarding.AdminEmployeeInputs
import com.kmpc.staffing.application.onboarding.AdminEmployeeOutcome
import com.kmpc.staffing.application.onboarding.AdminEmployeeProvisioner
import com.kmpc.staffing.domain.employee.EmployeeNumbering
import java.time.Instant
import java.util.UUID
import kotlin.test.assertFailsWith
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`

class StaffingDatabaseWorkflowTest {

    @Test
    fun `平台关联失败后重试仅补做平台事务`() {
        val tenantId = 9000701L
        val accountId = 5L
        val employeeId = EmployeeNumbering.employeeId(tenantId, 1)
        val event = TenantRegisteredEvt(tenantId, "测试机构", creatorAccountId = accountId, registeredAt = Instant.EPOCH)
        val inputs = AdminEmployeeInputs("13999990001", "tenant-admin")
        val provisioner = mock(AdminEmployeeProvisioner::class.java)
        val reports = mock(OnboardingStepReportingPort::class.java)
        `when`(provisioner.prepareAdmin(tenantId, accountId)).thenReturn(inputs)
        `when`(provisioner.createAdmin(tenantId, Instant.EPOCH, inputs)).thenReturn(employeeId)
        `when`(provisioner.establishAdminLink(tenantId, accountId, employeeId, true))
            .thenThrow(IllegalStateException("关联库暂不可用"))
            .thenReturn(AdminEmployeeOutcome(employeeId, 7L, created = true))

        val platform = TestConsumption()
        val tenant = TestConsumption()
        val factory = IdempotentConsumerFactory(
            deduplication = platform.store,
            transactions = platform,
            tenantDeduplication = tenant.store,
            tenantTransactions = tenant,
            explicitScopeRequired = true,
        )
        val listener = StaffingTenantEventListener(provisioner, reports, factory, platform, isolatedDatabase = true)

        assertFailsWith<IllegalStateException> { listener.on(event) }
        listener.on(event)
        listener.on(event)

        verify(provisioner).createAdmin(tenantId, Instant.EPOCH, inputs)
        verify(provisioner, times(2)).establishAdminLink(tenantId, accountId, employeeId, true)
        verify(reports).reportSuccess(tenantId, OnboardingStep.IDENTITY_LINK, "管理员员工 $employeeId，关联 7")
    }

    private class TestConsumption : TransactionBoundary {
        private val completed = mutableSetOf<Pair<UUID, String>>()
        val store = EventDeduplicationStore { event, consumer -> completed.add(event.eventId to consumer) }

        override fun inTransaction(block: () -> Unit) {
            val previous = completed.toSet()
            try {
                block()
            } catch (failure: Exception) {
                completed.retainAll(previous)
                throw failure
            }
        }
    }
}
