package com.kmpc.platformtenant.infrastructure.port

import com.kmpc.contracts.port.TenantBrief
import com.kmpc.contracts.port.TenantViewPort
import com.kmpc.contracts.vo.TenantStatus
import com.kmpc.platformtenant.infrastructure.persistence.TenantJpaRepository
import org.springframework.data.domain.Sort
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

/**
 * [TenantViewPort] 实现：直接读平台表 `p_tenant`（无需租户上下文），避免登录路径读投影产生停用窗口。
 * [allTenants] 按 id 升序返回全部租户（不做状态过滤）；[briefsOf] 按指定集合批量查询以消除 N+1。
 * 详见 `docs/backend/design-notes/platform-tenant.md`。
 */
@Service
class TenantViewPortAdapter(
    private val tenantJpaRepository: TenantJpaRepository,
) : TenantViewPort {

    @Transactional(readOnly = true)
    override fun statusOf(tenantId: Long): TenantStatus? =
        tenantJpaRepository.findById(tenantId).orElse(null)?.status

    @Transactional(readOnly = true)
    override fun nameOf(tenantId: Long): String? =
        tenantJpaRepository.findById(tenantId).orElse(null)?.name

    /**
     * 批量取"名字 + 状态"：**一次 `in` 查询**，取代调用方逐关联各调 [statusOf] + [nameOf]。
     *
     * 用 `findAllById` 而不是 [allTenants] + 内存筛选：`findAllById` 与 `findById` 走同一套
     * 读取过滤（`OptAuditedEntity` 的 `@SQLRestriction(OPT_DELETED_FILTER)`，继承性由
     * `OptAuditedColumnsTest` 在真库上钉住），因此"逻辑删除的租户查不到"这条语义两边一致；
     * 同时它的开销只与入参个数同阶，不会把每次登录绑到**平台租户总数**上。
     *
     * 空入参直接返回空映射：`in ()` 是不合法 SQL，且调用方没有要问的东西——
     * 端口契约要求"空入参不发查询"。
     */
    @Transactional(readOnly = true)
    override fun briefsOf(tenantIds: Collection<Long>): Map<Long, TenantBrief> {
        if (tenantIds.isEmpty()) return emptyMap()
        return tenantJpaRepository.findAllById(tenantIds.distinct())
            .associate { it.id to TenantBrief(tenantId = it.id, name = it.name, status = it.status) }
    }

    @Transactional(readOnly = true)
    override fun allTenants(): List<TenantBrief> =
        tenantJpaRepository.findAll(Sort.by(Sort.Direction.ASC, "id"))
            .map { TenantBrief(tenantId = it.id, name = it.name, status = it.status) }
}
