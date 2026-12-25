package com.kmpc.platform.outbox

import com.kmpc.platform.domain.DomainEvent

/**
 * 发件箱写入端口。
 *
 * **语义约束（AD-3 的核心）**：必须在**业务事务内**调用，使事件记录与聚合状态同事务提交。
 * 实现方在无活动事务时快速失败，绝不允许"事务提交后才写事件"（V1 的 `afterCommit` 丢发缺陷根因）。
 */
interface OutboxRecorder {

    /**
     * 记录一批领域事件，按事件归属分别写入租户/平台发件箱。
     *
     * @throws com.kmpc.platform.persistence.tenant.TenantContextMissingException
     *         租户事件缺少租户上下文时（防止租户事件落到平台表）
     */
    fun record(events: List<DomainEvent>)

    /** 记录平台库内的变更，事件载荷可以包含租户身份。 */
    fun recordPlatform(events: List<DomainEvent>) = record(events)
}
