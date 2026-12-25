package com.kmpc.platform.outbox.jpa

import com.kmpc.platform.outbox.OutboxEventStatus
import com.kmpc.platform.persistence.tenant.TenantTable
import com.kmpc.platform.persistence.tenant.TenantTableScope
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Index
import jakarta.persistence.MappedSuperclass
import jakarta.persistence.Table
import jakarta.persistence.UniqueConstraint
import java.time.Instant

/**
 * 发件箱记录公共列（`@MappedSuperclass`，不参与元模型租户校验，因为它不是 `@Entity`）。
 *
 * 时间列一律映射 `Instant`：Hibernate 6 在 H2 方言下落到 `timestamp with time zone`、
 * MySQL 方言下落到 `datetime(6)`（生产表结构由迁移脚本管理，`ddl-auto=none`）。
 * `payload` 用 `TEXT` 承载事件 JSON，避免 MySQL 行内 varchar 上限。
 */
@MappedSuperclass
abstract class OutboxEventEntity {

    /**
     * 事件 ID，直接作为主键，天然去重且便于按事件追溯。
     *
     * **刻意不叫 `id`**：它是**跨三张表共享的事件标识**（本表、`p_consumed_event.event_id`、
     * `p_outbox_tenant_hint.event_id` 是同一个值），属于 ADR-0005 §14 的"自然键/共享键"例外，
     * 而不是从表名派生的代理主键——改名会让同一个值在不同表里有两个名字。
     */
    @Id
    @Column(name = "event_id", length = 36, nullable = false)
    var eventId: String = ""

    /** 事件类型名，反序列化定位键。 */
    @Column(name = "event_type", length = 200, nullable = false)
    var eventType: String = ""

    /** 事件所属聚合标识；平台事件可为 null。 */
    @Column(name = "aggregate_id", length = 64)
    var aggregateId: String? = null

    /** 事件负载 JSON。 */
    @Column(name = "payload", nullable = false, columnDefinition = "TEXT")
    var payload: String = ""

    /** 事件发生时间（业务时间，用于同聚合保序）。 */
    @Column(name = "occurred_at", nullable = false)
    var occurredAt: Instant = Instant.EPOCH

    /** 投递状态。 */
    @Enumerated(EnumType.STRING)
    @Column(name = "status", length = 16, nullable = false)
    var status: OutboxEventStatus = OutboxEventStatus.PENDING

    /** 已失败次数。 */
    @Column(name = "retry_count", nullable = false)
    var retryCount: Int = 0

    /** 下次可投递时间（退避控制）。 */
    @Column(name = "next_retry_at", nullable = false)
    var nextRetryAt: Instant = Instant.EPOCH

    /** 最近一次失败原因（截断至 [MAX_ERROR_LENGTH]）。 */
    @Column(name = "last_error", length = MAX_ERROR_LENGTH)
    var lastError: String? = null

    /** 抢占者标识（投递器实例 + 批次令牌），用于僵尸抢占回收与排查。 */
    @Column(name = "locked_by", length = 100)
    var lockedBy: String? = null

    /** 抢占时间；超过阈值未结算即为僵尸抢占。 */
    @Column(name = "locked_at")
    var lockedAt: Instant? = null

    /** 记录写入时间。 */
    @Column(name = "created_at", nullable = false)
    var createdAt: Instant = Instant.EPOCH

    /** 投递成功时间。 */
    @Column(name = "sent_at")
    var sentAt: Instant? = null

    companion object {
        /** 与 `last_error` 列长度一致。 */
        const val MAX_ERROR_LENGTH = 500
    }
}

/** 租户发件箱：逻辑表 `t_outbox_event`，运行时改写为 `t_outbox_event_<tenantId>`。 */
@Entity
@Table(name = "t_outbox_event")
@TenantTable(TenantTableScope.TENANT)
class TenantOutboxEventEntity : OutboxEventEntity()

/** 平台发件箱：全局表 `p_outbox_event`，不做租户路由。 */
@Entity
@Table(name = "p_outbox_event")
@TenantTable(TenantTableScope.PLATFORM)
class PlatformOutboxEventEntity : OutboxEventEntity()

/**
 * 已消费事件去重记录公共列。
 *
 * 唯一约束 `(event_id, consumer)` 是幂等的**最终保证**：应用层预检查只是快路径，
 * 并发窗口由数据库唯一约束兜底。
 */
@MappedSuperclass
abstract class ConsumedEventEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "id", nullable = false)
    var id: Long? = null

    /** 事件 ID。 */
    @Column(name = "event_id", length = 36, nullable = false)
    var eventId: String = ""

    /** 消费方名称。 */
    @Column(name = "consumer", length = 100, nullable = false)
    var consumer: String = ""

    /** 消费时间。 */
    @Column(name = "consumed_at", nullable = false)
    var consumedAt: Instant = Instant.EPOCH
}

/** 租户去重表：逻辑表 `t_consumed_event`。 */
@Entity
@Table(
    name = "t_consumed_event",
    uniqueConstraints = [UniqueConstraint(name = "uk_t_consumed_event", columnNames = ["event_id", "consumer"])],
)
@TenantTable(TenantTableScope.TENANT)
class TenantConsumedEventEntity : ConsumedEventEntity()

/** 平台去重表：全局表 `p_consumed_event`。 */
@Entity
@Table(
    name = "p_consumed_event",
    uniqueConstraints = [UniqueConstraint(name = "uk_p_consumed_event", columnNames = ["event_id", "consumer"])],
)
@TenantTable(TenantTableScope.PLATFORM)
class PlatformConsumedEventEntity : ConsumedEventEntity()

/**
 * 租户待投递提示（全局表 `p_outbox_tenant_hint`）。
 *
 * 表级隔离下"待投递事件"分散在各租户物理表里，投递器必须知道去扫哪些租户。
 * 每条**未投递成功**的租户事件在此登记一行，投递成功后删除；投递器按
 * `distinct tenant_id` 枚举本轮要扫的租户。
 *
 * **主键选 event_id（而非 tenant_id）是刻意的**：一个租户的首条事件往往由多个并发事务同时写入，
 * 若以 `tenant_id` 为主键，会在"先查后插"的窗口里产生主键竞态并使业务事务失败；
 * 以全局唯一的事件 ID 为主键则插入永不冲突，代价是行数随未投递事件数增长。
 *
 * **临时机制**：Phase 5 租户入驻实现后引入 `p_tenant` 注册表，改为按注册表枚举租户，
 * 本表可退化为纯活跃度索引或直接移除。
 */
@Entity
@Table(
    name = "p_outbox_tenant_hint",
    indexes = [Index(name = "idx_p_outbox_tenant_hint_tenant", columnList = "tenant_id")],
)
@TenantTable(TenantTableScope.PLATFORM)
class OutboxTenantHintEntity {

    /** 事件 ID，与租户发件箱记录一一对应（共享键，同上：不叫 `id`）。 */
    @Id
    @Column(name = "event_id", length = 36, nullable = false)
    var eventId: String = ""

    /** 事件所属租户。 */
    @Column(name = "tenant_id", length = 64, nullable = false)
    var tenantId: Long = 0L

    /** 登记时间。 */
    @Column(name = "created_at", nullable = false)
    var createdAt: Instant = Instant.EPOCH
}
