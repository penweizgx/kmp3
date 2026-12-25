package com.kmpc.identityaccess.infrastructure.jpa

import com.kmpc.identityaccess.application.port.PlatformOperatorRepository
import com.kmpc.identityaccess.domain.platform.PlatformOperator
import jakarta.persistence.EntityManager

/**
 * 平台授权仓储的 JPA 适配器（`p_platform_operator`，平台表：**不需要**租户上下文）。
 *
 * ## 为什么用 JPQL 而不是 `entityManager.find`
 *
 * 查询条件是**账号 id**，而主键是代理 `id`——`find` 只能按主键查。
 * 走 `account_id` 上的唯一键索引是主键级点查，代价与 `find` 相同。
 *
 * ## 逻辑删除与"生效"的过滤分工
 *
 * `opt_deleted = 0` 由 `OptAuditedEntity` 的 `@SQLRestriction` 统一过滤（JPA 路径自动生效）；
 * `enabled = 1` 是本查询**自己**加的——两者的区别是语义而不是重复：
 * `opt_deleted` 表示"这一行不存在了"（运维物理撤销的替身），`enabled = 0` 表示
 * "这一行还在，但授权已失效"。今天两者都由运维 SQL 产生，但读侧必须都认。
 */
class JpaPlatformOperatorRepository(
    private val entityManager: EntityManager,
) : PlatformOperatorRepository {

    override fun findEnabledByAccountId(accountId: Long): List<PlatformOperator> =
        entityManager
            .createQuery(
                "select o from PlatformOperatorEntity o " +
                    "where o.accountId = :accountId and o.enabled = true " +
                    "order by o.roleCode",
                PlatformOperatorEntity::class.java,
            )
            .setParameter("accountId", accountId)
            .resultList
            .map { it.toDomain() }
}
