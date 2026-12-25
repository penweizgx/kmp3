package com.kmpc.platform.outbox

/** 按租户编号升序分页，包含已建库但仍在入驻中的租户。 */
fun interface OutboxTenantRegistry {
    fun findReadyAfter(afterTenantId: Long, limit: Int): List<Long>
}
