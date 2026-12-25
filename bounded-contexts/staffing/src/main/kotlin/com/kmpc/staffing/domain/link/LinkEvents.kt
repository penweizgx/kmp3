package com.kmpc.staffing.domain.link

import com.kmpc.platform.domain.DomainEvent
import java.time.Instant
import java.util.UUID

// 分库模式下，关联变更与对应事件一同写入平台库。

/** E6 `EmployeeAccountLinkedEvt`：员工与账号建立关联（有效关联唯一性由唯一索引兜底）。 */
data class EmployeeAccountLinkedEvt(
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String? = null,
    override val occurredAt: Instant = Instant.now(),
    val tenantId: Long = 0,
    val accountId: Long = 0,
    val employeeId: Long = 0,
    val linkedAt: Instant = Instant.now(),
) : DomainEvent

/** E7 `EmployeeAccountLinkRevokedEvt`：关联注销。 */
data class EmployeeAccountLinkRevokedEvt(
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String? = null,
    override val occurredAt: Instant = Instant.now(),
    val tenantId: Long = 0,
    val accountId: Long = 0,
    val employeeId: Long = 0,
    val reason: String? = null,
    val revokedAt: Instant = Instant.now(),
) : DomainEvent
