package com.kmpc.identityaccess.infrastructure.jpa

import com.kmpc.contracts.vo.PermissionTier
import com.kmpc.contracts.vo.ResourceNode
import com.kmpc.contracts.vo.ResourceType
import com.kmpc.identityaccess.application.port.ResourceRepository
import jakarta.persistence.EntityManager

/**
 * 资源树的 JPA 读取适配器（`p_resource`，**平台表**：不需要租户上下文）。
 *
 * ## 只读
 *
 * 写入由 `PermissionResourceRegistrar` 走原生 JDBC（它要在 JPA/EntityManager 之前
 * 探测表是否存在，见该类 KDoc）。这里只读，因此没有 `save`。
 *
 * ## 为什么排除已退役的行
 *
 * `retired_at IS NOT NULL` 的行是"代码声明里已经移除、但为了解释历史角色的
 * `t_role_resource` 引用而保留"的行。它们不该出现在任何返回给前端的树里——
 * 过滤写在这一处，而不是让每个调用方记得过滤。
 */
class JpaResourceRepository(
    private val entityManager: EntityManager,
) : ResourceRepository {

    override fun findAll(tenantOnly: Boolean): List<ResourceNode> {
        val jpql = buildString {
            append("select r from PermissionResourceEntity r where r.retiredAt is null")
            if (tenantOnly) append(" and r.tier = :tier")
        }
        val query = entityManager.createQuery(jpql, PermissionResourceEntity::class.java)
        if (tenantOnly) query.setParameter("tier", PermissionTier.TENANT.name)
        return query.resultList.map { it.toResourceNode() }
    }
}

/** 实体 → 值对象（`children` 留空：建树是应用层的事，读侧只给扁平清单）。 */
internal fun PermissionResourceEntity.toResourceNode(): ResourceNode = toResourceNodeSnapshot()
