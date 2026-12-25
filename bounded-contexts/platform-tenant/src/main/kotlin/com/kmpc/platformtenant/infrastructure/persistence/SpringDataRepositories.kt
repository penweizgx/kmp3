package com.kmpc.platformtenant.infrastructure.persistence

import org.springframework.data.jpa.repository.JpaRepository

/** `p_tenant` 的 Spring Data 仓储。 */
interface TenantJpaRepository : JpaRepository<TenantEntity, Long>

/** `p_onboarding_case` 的 Spring Data 仓储。 */
interface OnboardingCaseJpaRepository : JpaRepository<OnboardingCaseEntity, Long> {

    /**
     * 取某租户**进行中**的入驻案。
     *
     * 「进行中」= `finalized_at IS NULL`。不加 `@Query` 而用派生查询名，
     * 是为了让方法名与语义一一对应（读代码就知道判定条件）。
     */
    fun findFirstByTenantIdAndFinalizedAtIsNullOrderByIdDesc(tenantId: Long): OnboardingCaseEntity?
}
