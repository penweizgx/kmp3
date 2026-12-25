package com.kmpc.platform.outbox.jpa

import jakarta.persistence.EntityManager
import java.time.Instant

/**
 * 租户待投递提示表维护（全局表 `p_outbox_tenant_hint`）。
 *
 * 全局表不参与租户路由，因此在租户事务内读写本表是安全的（拦截器只改写 `t_` 表）。
 *
 * **核心不变量**：提示行是投递器**发现某个租户有待投递事件的唯一依据**。
 * - 写入租户事件时登记（与事件同事务）；
 * - 投递成功（`SENT`）后删除，避免枚举规模随历史事件无限增长；
 * - 投递失败（`PENDING` / `SENDING`）与死信（`FAILED`）**保留**，因此退避重试、僵尸抢占回收、
 *   死信重放都能继续被扫到；
 * - 因此"把已 `SENT` 的记录手工改回 `PENDING`"这种绕过领域 API 的操作**不受支持**：
 *   它不会恢复提示行，投递器枚举不到该租户。需要重放时走 `requeue`（针对死信）路径。
 */
class OutboxTenantHintIndex(
    private val entityManager: EntityManager,
) {

    /**
     * 登记一条待投递提示。
     *
     * 主键为事件 ID，插入不会与并发事务冲突；必须与租户发件箱写入**同一事务**，
     * 否则崩溃窗口会留下"事件已落库但无人扫到"的漏投。
     */
    fun recordPending(eventId: String, tenantId: Long, now: Instant) {
        val entity = OutboxTenantHintEntity()
        entity.eventId = eventId
        entity.tenantId = tenantId
        entity.createdAt = now
        entityManager.persist(entity)
    }

    /** 删除提示（投递成功后调用）。 */
    fun removeHint(eventId: String) {
        val entity = entityManager.find(OutboxTenantHintEntity::class.java, eventId) ?: return
        entityManager.remove(entity)
    }

    /**
     * 枚举本轮需要扫描的租户。
     *
     * `distinct` + 索引 `idx_p_outbox_tenant_hint_tenant`，扫描成本与"有未投递事件的租户数"成正比，
     * 与租户总数无关。
     */
    fun findActiveTenants(limit: Int): List<Long> = entityManager.createQuery(
        "select distinct h.tenantId from OutboxTenantHintEntity h order by h.tenantId asc",
        Long::class.java,
    )
        .setMaxResults(limit)
        .resultList

    /** 清理某租户的全部提示（运维/测试用；正常路径由投递成功逐条删除）。 */
    fun removeHintsOf(tenantId: Long): Int = entityManager.createQuery(
        "delete from OutboxTenantHintEntity h where h.tenantId = :tenantId",
    )
        .setParameter("tenantId", tenantId)
        .executeUpdate()

    /** 剩余提示数（诊断/测试用）。 */
    fun countHints(): Long = entityManager.createQuery(
        "select count(h) from OutboxTenantHintEntity h",
        Long::class.java,
    ).singleResult
}
