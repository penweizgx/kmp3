package com.kmpc.platformtenant.domain.port

import com.kmpc.platformtenant.domain.model.OnboardingCase
import com.kmpc.platformtenant.domain.model.Tenant

/** 租户聚合仓储。 */
interface TenantRepository {

    fun findById(tenantId: Long): Tenant?

    /** 全部租户（UC-Q2 运营清单；本阶段直读聚合表，Phase 5.1 改为 RM1 投影分页）。 */
    fun findAll(): List<Tenant>

    /** 保存并返回写入后的聚合（乐观锁冲突抛 JPA 标准 `OptimisticLockException`）。 */
    fun save(tenant: Tenant): Tenant

    fun register(tenant: Tenant, instanceKey: String): Tenant = save(tenant)
}

/** 入驻案聚合仓储。 */
interface OnboardingCaseRepository {

    fun findById(caseId: Long): OnboardingCase?

    /** 取某租户当前进行中的入驻案（一个租户同时只有一个）。 */
    fun findActiveByTenantId(tenantId: Long): OnboardingCase?

    fun save(onboardingCase: OnboardingCase): OnboardingCase
}
