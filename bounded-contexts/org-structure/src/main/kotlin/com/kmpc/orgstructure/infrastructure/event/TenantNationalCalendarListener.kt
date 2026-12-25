package com.kmpc.orgstructure.infrastructure.event

import com.kmpc.orgstructure.domain.event.NationalCalendarYearPublishedEvt
import com.kmpc.orgstructure.infrastructure.persistence.TenantNationalCalendarProjection
import com.kmpc.platform.outbox.OutboxTenantRegistry
import com.kmpc.platform.persistence.tenant.TenantContext
import org.springframework.context.event.EventListener

class TenantNationalCalendarListener(
    private val registry: OutboxTenantRegistry,
    private val projection: TenantNationalCalendarProjection,
) {
    @EventListener
    fun on(event: NationalCalendarYearPublishedEvt) {
        var after = 0L
        var firstFailure: Exception? = null
        while (true) {
            val batch = registry.findReadyAfter(after, 100)
            if (batch.isEmpty()) break
            for (tenantId in batch) {
                try {
                    TenantContext.runWith(tenantId) { projection.install(event) }
                } catch (failure: Exception) {
                    val original = firstFailure
                    if (original == null) firstFailure = failure
                    else if (original !== failure) original.addSuppressed(failure)
                }
            }
            after = batch.last()
        }
        firstFailure?.let { throw it }
    }
}
