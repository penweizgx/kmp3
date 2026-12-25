package com.kmpc.platform.outbox

import com.kmpc.platform.domain.DomainEvent
import com.kmpc.platform.domain.PlatformEvent
import java.time.Instant
import java.util.UUID

/**
 * 测试事件的默认发生时间（固定常量，**刻意不读真实时钟**）。
 *
 * 本套件的时间语义全部由 [MutableClock] 驱动：`next_retry_at` / `locked_at` / `sent_at` 都来自测试时钟。
 * 若 `occurred_at` 单独取 `Instant.now()`，同一条记录上就会混进两个时间源——
 * 而 `occurred_at` 恰好参与 `order by occurredAt asc` 与 `hasUnsettledPredecessor` 的排序判据，
 * 于是"事件顺序"会随运行时刻漂移（相邻事件只差几微秒，还可能被 `datetime(6)` 截断成相等）。
 * 需要真实顺序语义的用例（同聚合保序）都显式传入相对测试时钟的 `occurredAt`。
 */
val TEST_EVENT_OCCURRED_AT: Instant = Instant.parse("2026-01-01T00:00:00Z")

/**
 * 租户业务事件（未实现 [PlatformEvent] → 必须走租户通道 `t_outbox_event_<tenantId>`）。
 *
 * 模拟真实业务事件：金额类字段 + 稳定聚合标识，用于验证同聚合保序。
 */
data class OrderPlacedEvt(
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String? = "order-1",
    override val occurredAt: Instant = TEST_EVENT_OCCURRED_AT,
    val amount: Long = 100,
) : DomainEvent

/** 平台级事件（实现 [PlatformEvent] → 必须走平台通道 `p_outbox_event`，无需租户上下文）。 */
data class TenantRegisteredEvt(
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String? = "tenant-101",
    override val occurredAt: Instant = TEST_EVENT_OCCURRED_AT,
    val tenantName: String = "示例学校",
) : PlatformEvent
