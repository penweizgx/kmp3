package com.kmpc.platform.outbox

import com.kmpc.platform.domain.DomainEvent
import com.kmpc.platform.domain.PlatformEvent
import java.time.Instant

/**
 * 发件箱记录状态机。
 *
 * `PENDING` →（抢占）`SENDING` →（投递成功）`SENT`
 *                          └→（投递失败）`PENDING`（退避重试）或 `FAILED`（超过重试上限，进死信）
 *
 * `SENDING` 只表示"已被某个投递器实例抢占"，不代表投递成功；抢占者崩溃时记录会停留在
 * `SENDING`，由下一次投递的**僵尸抢占回收**（`locked_at` 超过阈值）重新拾起，这是"投递必达"的兜底。
 */
enum class OutboxEventStatus {
    /** 待投递。 */
    PENDING,

    /** 已被某个投递器实例抢占，正在投递。 */
    SENDING,

    /** 已成功投递到下游（不代表下游业务已处理，下游幂等由去重表保证）。 */
    SENT,

    /** 超过重试上限，进入死信，需人工介入或重放。 */
    FAILED,
}

/**
 * 发件箱通道：与租户隔离范围一一对应。
 *
 * 通道由**事件自身的归属**决定（见 [OutboxRouting]），不由调用方按上下文猜测。
 */
enum class OutboxChannel {
    /** 租户业务事件 → `t_outbox_event_<tenantId>`（经租户 SQL 路由）。 */
    TENANT,

    /** 平台级事件 → `p_outbox_event`（无租户后缀）。 */
    PLATFORM,
}

/** 事件归属路由规则。 */
object OutboxRouting {

    /**
     * 判定事件应写入哪条发件箱通道。
     *
     * 仅 [PlatformEvent] 标记的事件走平台通道；其余一律走租户通道，并在写入时强制要求租户上下文
     * （缺失即抛 `TenantContextMissingException`）。这样可保证"平台事件误写租户表"与
     * "租户事件误写平台表"两种错误都在写入点暴露，而不是留到查询期。
     */
    fun channelOf(event: DomainEvent): OutboxChannel =
        if (event is PlatformEvent) OutboxChannel.PLATFORM else OutboxChannel.TENANT
}

/**
 * 待投递事件的只读视图。
 *
 * 投递器只依赖本视图，不依赖 JPA 实体类型，便于替换存储实现与编写无数据库的单元测试。
 */
data class PendingOutboxEvent(
    /** 事件 ID（同时也是发件箱主键）。 */
    val eventId: String,
    /** 事件所属通道。 */
    val channel: OutboxChannel,
    /** 事件类型名（用于反序列化定位）。 */
    val eventType: String,
    /** 事件所属聚合标识；平台事件可为 null。 */
    val aggregateId: String?,
    /** 事件负载（JSON 文本）。 */
    val payload: String,
    /** 事件发生时间。 */
    val occurredAt: Instant,
    /** 已失败次数。 */
    val retryCount: Int,
)
